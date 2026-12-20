// SPDX-License-Identifier: EPL-2.0
package ijffmpeg;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ij.IJ;
import ij.ImagePlus;
import ij.VirtualStack;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;

/**
 * A video (any format of FFmpeg) as virtual stack: only the frames shown are decoded, a few are kept. The times of all
 * frames are read at first without decoding, so videos with a changing frame rate (phones, webcams) are right, too.
 * One ffmpeg keeps running and delivers the next frames (playback). A jump starts it again at the new frame, it decodes
 * from the key frame before: in a compressed video that takes a moment. Backwards a block of frames is read at once.
 */
public class VideoStack extends VirtualStack {

	/* Up to this number of frames a step forward is faster with the running ffmpeg than with a new one */
	private static final int SKIP = 16;
	/* A running ffmpeg that isn't used is ended: it needs memory and keeps the file open */
	private static final int IDLE_SECONDS = 10;
	private static final ScheduledExecutorService IDLE = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "FFmpeg idle");
		t.setDaemon(true);
		return t;
	});

	private record Frame(int width, int height, int[] pixels) {
	}

	/* A running ffmpeg: its next frame */
	private final class Reader {
		private final Process process;
		private final InputStream in;
		private int next;
		private long used;

		Reader(int n) throws IOException {
			process = from(n, false, "-f", "rawvideo", "-pix_fmt", "bgra", "-");
			in = process.getInputStream();
			next = n;
		}

		/* Reads the next frame into the buffer */
		void read() throws IOException {
			if (in.readNBytes(buffer, 0, buffer.length) < buffer.length) {
				throw new EOFException("ffmpeg returned no image");
			}
			next++;
			used = System.nanoTime();
		}

		void close() {
			process.destroy();
			try {
				in.close();
			} catch (IOException e) {
				/* ended */
			}
		}
	}

	private final String ffmpeg, path;
	/* FFmpeg 5.1 and newer: another name of an option */
	private final boolean modern;
	private final int width, height;
	/* The times of the frames in seconds, ascending */
	private final double[] times;
	private final double fps;
	/* MPEG streams: ffmpeg can't seek exactly in them, their times begin at "start" */
	private final boolean stream;
	private final double start;
	/* AVI with B-frames: the packets have no times, the frames are counted from the start */
	private boolean counted;
	private final int cacheSize;
	private final Map<Integer, int[]> cache = new LinkedHashMap<>(16, 0.75f, true) {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<Integer, int[]> eldest) {
			return size() > cacheSize;
		}
	};
	private final byte[] buffer;
	private Reader reader;
	private int last;

	/** The video as image with frames, the frame rate is in the calibration. */
	public static ImagePlus open(String ffmpeg, String path) throws IOException, InterruptedException {
		VideoStack stack = new VideoStack(ffmpeg, path);
		ImagePlus imp = new ImagePlus(new File(path).getName(), stack);
		imp.setDimensions(1, 1, stack.getSize());
		imp.getCalibration().fps = stack.fps;
		imp.getCalibration().frameInterval = 1 / stack.fps;
		imp.getCalibration().setTimeUnit("s");
		return imp;
	}

	static String describe(ImagePlus imp) {
		return String.format(Locale.ROOT, "Opened %s: %d frames, %d x %d at %.2f frames/s (virtual stack)", imp.getTitle(), imp.getStackSize(), imp.getWidth(),
				imp.getHeight(), imp.getCalibration().fps);
	}

	public VideoStack(String ffmpeg, String path) throws IOException, InterruptedException {
		super();
		this.ffmpeg = ffmpeg;
		this.path = path;
		Matcher version = Pattern.compile("ffmpeg version n?(\\d+)\\.(\\d+)").matcher(Ffmpeg.run(ffmpeg, "-version"));
		modern = !version.find() || Integer.parseInt(version.group(1)) * 100 + Integer.parseInt(version.group(2)) >= 501;
		/* "Stream #0:0...: Video: hevc ..., 3840x2160 ..., 30 fps, ..." */
		String info = Ffmpeg.run(ffmpeg, "-i", path);
		Matcher m = Pattern.compile("Stream #\\S+.*?Video: .*").matcher(info);
		if (!m.find()) {
			throw new IOException("ffmpeg found no video in " + path + ":\n" + info);
		}
		Matcher f = Pattern.compile("([\\d.]+) (?:fps|tbr)").matcher(m.group());
		stream = Pattern.compile("Input #0, mpeg(ts)?,").matcher(info).find();
		Matcher st = Pattern.compile("Duration: .*?start: (-?[\\d.]+)").matcher(info);
		start = st.find() ? Double.parseDouble(st.group(1)) : 0;
		double nominal = f.find() ? exactRate(Double.parseDouble(f.group(1))) : 25;
		times = times(nominal > 0 ? nominal : 25);
		double span = times[times.length - 1] - times[0];
		fps = times.length > 1 && span > 0 ? (times.length - 1) / span : nominal;
		/* The size of a decoded frame: a video of a phone can be rotated */
		Frame first = first();
		width = first.width();
		height = first.height();
		buffer = new byte[Math.multiplyExact(Math.multiplyExact(width, height), 4)];
		/* 8 - 64 frames, if possible not more than a tenth of the memory */
		cacheSize = (int) Math.max(8, Math.min(64, Runtime.getRuntime().maxMemory() / 10 / buffer.length));
		cache.put(1, first.pixels());
		last = 1;
	}

	/* ffmpeg prints 23.976..., 29.97... rounded */
	private static double exactRate(double printed) {
		double ntsc = Math.ceil(printed) * 1000 / 1001;
		return Math.abs(printed - ntsc) < 0.006 ? ntsc : printed;
	}

	/* The packets of the video are listed ("stream, dts, pts, duration, size, checksum"), not decoded: as fast as the disk */
	private double[] times(double nominal) throws IOException, InterruptedException {
		Process p = start("-i", path, "-map", "0:v:0", "-c", "copy", "-f", "framecrc", "-");
		double[] t = new double[1024];
		int n = 0;
		double unit = 1 / nominal;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII))) {
			for (String line; (line = r.readLine()) != null;) {
				if (line.startsWith("#tb 0:")) {
					String[] tb = line.substring(6).trim().split("/");
					unit = Double.parseDouble(tb[0]) / Double.parseDouble(tb[1]);
				} else if (!line.startsWith("#")) {
					String[] v = line.split(",");
					if (v.length < 5) {
						continue;
					}
					if (n == t.length) {
						t = Arrays.copyOf(t, 2 * n);
					}
					long pts = Long.parseLong(v[2].trim());
					if (pts == Long.MIN_VALUE) {
						counted = true;
						t[n] = n / nominal;
						n++;
					} else if (pts >= 0) {
						/* Before 0: cut away, only needed to decode the others */
						t[n++] = pts * unit;
					}
				}
			}
		}
		p.waitFor();
		if (n == 0) {
			throw new IOException("ffmpeg found no frames in " + path);
		}
		t = Arrays.copyOf(t, n);
		Arrays.sort(t);
		return t;
	}

	private Process start(String... args) throws IOException {
		List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin"));
		cmd.addAll(Arrays.asList(args));
		Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
		p.getOutputStream().close();
		return p;
	}

	/* The frames from frame n (1 - size) on: ffmpeg seeks to the time between the frame before and this one.
	   MPEG streams: it starts 10 s earlier and the frame is selected by its time; without times it is counted. */
	private Process from(int n, boolean single, String... output) throws IOException {
		double t = n == 1 ? 0 : Math.max(0, (times[n - 2] + times[n - 1]) / 2);
		List<String> args = new ArrayList<>();
		String filter = null;
		if (counted) {
			filter = "select=gte(n\\," + (n - 1) + ")";
		} else if (stream) {
			if (t > 10) {
				args.addAll(List.of("-ss", time(t - 10)));
			}
			args.add("-copyts");
			filter = "select=gte(t\\," + time(n == 1 ? start - 1 : start + t) + ")";
		} else {
			args.addAll(List.of("-ss", time(t)));
		}
		args.addAll(List.of("-i", path, "-map", "0:v:0"));
		if (single) {
			args.addAll(List.of("-frames:v", "1"));
		} else {
			/* The same size for all frames, also if it changes in the video */
			String scale = "scale=" + width + ":" + height;
			filter = filter == null ? scale : filter + "," + scale;
		}
		if (filter != null) {
			args.addAll(List.of("-vf", filter));
		}
		/* No frame is repeated or left out for a constant frame rate */
		args.addAll(modern ? List.of("-fps_mode", "passthrough") : List.of("-vsync", "passthrough"));
		args.addAll(Arrays.asList(output));
		return start(args.toArray(String[]::new));
	}

	private Frame first() throws IOException {
		Process p = from(1, true, "-f", "image2pipe", "-c:v", "ppm", "-pix_fmt", "rgb24", "-");
		try (InputStream in = new BufferedInputStream(p.getInputStream(), 1 << 16)) {
			/* PPM: "P6 width height 255" and the bytes r, g, b */
			if (in.read() != 'P' || in.read() != '6') {
				throw new EOFException("ffmpeg returned no image");
			}
			int w = number(in), h = number(in);
			number(in);
			byte[] rgb = in.readNBytes(Math.multiplyExact(Math.multiplyExact(w, h), 3));
			if (rgb.length < w * h * 3) {
				throw new EOFException("the image is not complete");
			}
			int[] pixels = new int[w * h];
			for (int i = 0, j = 0; i < pixels.length; i++, j += 3) {
				pixels[i] = 0xff000000 | (rgb[j] & 0xff) << 16 | (rgb[j + 1] & 0xff) << 8 | (rgb[j + 2] & 0xff);
			}
			return new Frame(w, h, pixels);
		} finally {
			p.destroy();
		}
	}

	private static String time(double seconds) {
		return String.format(Locale.ROOT, "%.6f", seconds);
	}

	/* Frame n, with the running ffmpeg if it comes soon */
	private int[] read(int n) throws IOException {
		if (reader != null && n >= reader.next && n - reader.next <= SKIP) {
			try {
				while (reader.next < n) {
					reader.read();
				}
				return keep(n);
			} catch (IOException ended) {
				/* a new one, see below */
			}
		}
		close();
		/* One step back, probably more follow: the frames before are read, too */
		int first = n < last && last - n <= SKIP ? Math.max(1, n - cacheSize / 2 + 1) : n;
		reader = new Reader(first);
		IDLE.schedule(this::closeIdle, IDLE_SECONDS, TimeUnit.SECONDS);
		for (int i = first; i < n; i++) {
			keep(i);
		}
		return keep(n);
	}

	/* Reads the next frame, its number is n, into the cache */
	private int[] keep(int n) throws IOException {
		reader.read();
		int[] pixels = new int[width * height];
		/* b, g, r, a = 0xaarrggbb */
		ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels);
		cache.put(n, pixels);
		return pixels;
	}

	private synchronized void closeIdle() {
		if (reader == null) {
			return;
		}
		long left = IDLE_SECONDS * 1_000_000_000L - (System.nanoTime() - reader.used);
		if (left <= 0) {
			close();
		} else {
			IDLE.schedule(this::closeIdle, left, TimeUnit.NANOSECONDS);
		}
	}

	private synchronized void close() {
		if (reader != null) {
			reader.close();
			reader = null;
		}
	}

	private static int number(InputStream in) throws IOException {
		int c = in.read(), v = 0;
		while (Character.isWhitespace(c)) {
			c = in.read();
		}
		for (; c >= '0' && c <= '9'; c = in.read()) {
			v = v * 10 + c - '0';
		}
		return v;
	}

	@Override
	public int getSize() {
		return times.length;
	}

	@Override
	public int getWidth() {
		return width;
	}

	@Override
	public int getHeight() {
		return height;
	}

	@Override
	public int getBitDepth() {
		return 24;
	}

	@Override
	public String getSliceLabel(int n) {
		return String.format(Locale.ROOT, "%.3f s", times[n - 1]);
	}

	@Override
	public synchronized ImageProcessor getProcessor(int n) {
		if (n < 1 || n > times.length) {
			throw new IllegalArgumentException("Frame out of range: " + n);
		}
		int[] pixels = cache.get(n);
		if (pixels == null) {
			try {
				pixels = read(n);
			} catch (IOException e) {
				close();
				IJ.log("FFmpeg: frame " + n + " of " + path + ": " + e.getMessage());
				pixels = new int[width * height];
			}
		}
		last = n;
		return new ColorProcessor(width, height, pixels.clone());
	}

	@Override
	public Object getPixels(int n) {
		return getProcessor(n).getPixels();
	}

	@Override
	public void setPixels(Object pixels, int n) {
		/* read only: the frames come from the video */
	}
}
