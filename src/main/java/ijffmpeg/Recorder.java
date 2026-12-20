// SPDX-License-Identifier: EPL-2.0
package ijffmpeg;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.plugin.AVI_Reader;

/**
 * The window of the camera recorder. FFmpeg reads the camera and writes the video file itself: the fastest way for
 * large sizes at high frame rates. Detect lists the cameras and the modes of the selected one, a recording takes the
 * requested size and frame rate or the nearest mode below them. Stop sends "q" to FFmpeg, which closes the file.
 */
public class Recorder {

	/** The settings of a recording. */
	public record Settings(String camera, int width, int height, int fps, boolean preferRate, int seconds, String container, int quality, String bitrate,
			String folder, boolean open) {
	}

	private static final String PREF_FFMPEG = "ffmpeg.path", PREF_FOLDER = "ffmpeg.folder";
	/* Display data is shared by all class loaders: after "Refresh Menus" this class is loaded again */
	private static final String SHELL_KEY = "ijffmpeg.recorder.shell";

	/* Without an image in this time the camera is given up (macOS may ask for the permission in the meantime) */
	private static final int WAIT_SECONDS = 30;

	private final Display display;
	private RecorderPanel panel;
	private volatile String ffmpeg, ffmpegOf;
	/* running: the camera delivered images; silent: it was ended because it didn't */
	private volatile boolean recording, stopped, running, silent;
	private volatile Process process;
	private volatile List<Ffmpeg.Mode> lastModes = List.of();
	private volatile String lastModesCamera;

	private Recorder(Display display) {
		this.display = display;
	}

	/** Opens the window, or shows the one that is open. */
	public static void open() {
		Display display = Display.getDefault();
		display.syncExec(() -> {
			if (display.getData(SHELL_KEY) instanceof Shell other && !other.isDisposed()) {
				other.setMinimized(false);
				other.forceActive();
				return;
			}
			Recorder recorder = new Recorder(display);
			Shell shell = new Shell(display, SWT.SHELL_TRIM);
			shell.setText("FFmpeg Camera Recorder");
			if (!IJ.isMacOSX() && IJ.getInstance() != null) {
				shell.setImage(IJ.getInstance().getShell().getImage());
			}
			shell.setLayout(new FillLayout());
			recorder.panel = new RecorderPanel(shell, recorder);
			Thread quit = new Thread(recorder::stop, "End the recording");
			Runtime.getRuntime().addShutdownHook(quit);
			/* Closing the window ends a recording: the camera is released */
			shell.addDisposeListener(e -> {
				recorder.stop();
				if (!recorder.recording) {
					try {
						Runtime.getRuntime().removeShutdownHook(quit);
					} catch (IllegalStateException exiting) {
						/* the application ends */
					}
				}
			});
			display.setData(SHELL_KEY, shell);
			shell.setSize(shell.computeSize(720, SWT.DEFAULT));
			shell.open();
		});
	}

	/* ---------------- Settings ---------------- */

	/** "auto" or the path of the ffmpeg selected by the user. */
	public static String ffmpegChoice() {
		String path = Prefs.get(PREF_FFMPEG, "auto");
		return path.equals("auto") || new File(path).isFile() ? path : "auto";
	}

	/** The folder of the last recording, at first the folder of the system for videos. */
	public static String folder() {
		String saved = Prefs.get(PREF_FOLDER, "");
		if (!saved.isEmpty() && new File(saved).isDirectory()) {
			return saved;
		}
		File home = new File(System.getProperty("user.home"));
		File videos = new File(home, Ffmpeg.SYSTEM.equals("Darwin") ? "Movies" : "Videos");
		return (videos.isDirectory() ? videos : home).getPath();
	}

	private String ffmpeg(String choice, List<String> skipped) {
		if (ffmpeg == null || !choice.equals(ffmpegOf)) {
			ffmpeg = Ffmpeg.findFfmpeg(choice, skipped);
			ffmpegOf = choice;
			lastModesCamera = null;
			Prefs.set(PREF_FFMPEG, choice.isBlank() ? "auto" : choice.trim());
		}
		return ffmpeg;
	}

	/* ---------------- Work in the background ---------------- */

	static String message(Throwable e) {
		return e.getMessage() == null ? e.toString() : e.getMessage();
	}

	/* Runs the work in a thread, its result or its error is the status; then "after" in the UI thread */
	private void background(String name, Callable<String> work, Runnable after) {
		Thread t = new Thread(() -> {
			String status;
			try {
				status = work.call();
			} catch (Exception | OutOfMemoryError e) {
				status = "Error: " + message(e);
			}
			String text = status;
			ui(() -> {
				after.run();
				panel.setStatus(text);
			});
		}, name);
		t.setDaemon(true);
		t.start();
	}

	/* In the UI thread, if the window is still open */
	private void ui(Runnable r) {
		if (!display.isDisposed()) {
			display.asyncExec(() -> {
				if (!panel.isDisposed()) {
					r.run();
				}
			});
		}
	}

	/* ---------------- Detect: ffmpeg, the cameras and their modes ---------------- */

	public void detect(String choice) {
		panel.setBusy(true);
		panel.setStatus("Looking for ffmpeg and the cameras ...");
		background("FFmpeg cameras", () -> {
			ffmpeg = null;
			List<String> skipped = new ArrayList<>();
			String path = ffmpeg(choice, skipped);
			List<Ffmpeg.Camera> cameras = Ffmpeg.cameras(path);
			ui(() -> {
				panel.setFfmpeg(path, skipped);
				panel.setCameras(cameras);
			});
			if (cameras.isEmpty()) {
				return "No camera found" + (Ffmpeg.SYSTEM.equals("Darwin") ? ". " + Ffmpeg.PERMISSION : "");
			}
			return modesOf(cameras.get(0), cameras.size() + " camera(s); ");
		}, () -> panel.setBusy(false));
	}

	/** Reads the modes of a camera (after a new selection). */
	public void modes(Ffmpeg.Camera camera) {
		panel.setBusy(true);
		panel.setStatus("Reading the modes of " + camera.name() + " ...");
		background("FFmpeg modes", () -> modesOf(camera, ""), () -> panel.setBusy(false));
	}

	private String modesOf(Ffmpeg.Camera camera, String prefix) throws Exception {
		List<Ffmpeg.Mode> modes = readModes(camera.id());
		ui(() -> panel.setModes(modes));
		return prefix + camera.name() + ": " + modes.size() + " modes";
	}

	private List<Ffmpeg.Mode> readModes(String camera) throws Exception {
		List<Ffmpeg.Mode> modes = Ffmpeg.modes(ffmpeg, camera);
		lastModes = modes;
		lastModesCamera = camera;
		return modes;
	}

	/* ---------------- Open a video ---------------- */

	public void openVideo(String choice, String path) {
		panel.setStatus("Opening " + new File(path).getName() + " ...");
		background("FFmpeg video", () -> {
			ImagePlus imp = VideoStack.open(Ffmpeg.findAny(choice), path);
			imp.show();
			return VideoStack.describe(imp);
		}, () -> {
		});
	}

	/* ---------------- The recording ---------------- */

	public void start(String choice, Settings s) {
		if (recording) {
			return;
		}
		recording = true;
		stopped = running = silent = false;
		panel.setRecording(true);
		background("FFmpeg recording", () -> {
			try {
				return record(choice, s);
			} finally {
				process = null;
				recording = false;
			}
		}, () -> panel.setRecording(false));
	}

	/**
	 * Ends the recording: ffmpeg gets "q" and closes the file correctly. While it waits for the first image of the camera
	 * it doesn't read the "q" (and ignores the normal signal to end): then nothing is lost and it is killed.
	 */
	public void stop() {
		stopped = true;
		Process p = process;
		if (p == null || !p.isAlive()) {
			return;
		}
		if (!running) {
			p.destroyForcibly();
			return;
		}
		try {
			OutputStream in = p.getOutputStream();
			in.write('q');
			in.flush();
		} catch (IOException e) {
			p.destroy();
		}
		/* If the camera hangs during the recording */
		p.onExit().orTimeout(15, TimeUnit.SECONDS).exceptionally(e -> p.destroyForcibly());
	}

	/* Tells that the camera delivers no images, and ends ffmpeg after a while */
	private void watch(Process p) {
		Thread t = new Thread(() -> {
			try {
				for (int s = 1; s <= WAIT_SECONDS; s++) {
					if (p.waitFor(1, TimeUnit.SECONDS) || running) {
						return;
					}
					if (s >= 4) {
						String text = "Waiting for the first image of the camera (" + s + " of " + WAIT_SECONDS + " s) ...";
						ui(() -> {
							if (process == p && !running) {
								panel.setStatus(text);
							}
						});
					}
				}
				if (!running) {
					silent = true;
					p.destroyForcibly();
				}
			} catch (InterruptedException e) {
				/* not interrupted by anyone */
			}
		}, "FFmpeg first image");
		t.setDaemon(true);
		t.start();
	}

	private String record(String choice, Settings s) throws Exception {
		String exe = ffmpeg(choice, new ArrayList<>());
		File folder = new File(s.folder());
		if (s.folder().isBlank() || !folder.isDirectory() && !folder.mkdirs()) {
			throw new IOException("The folder can't be created: " + s.folder());
		}
		Prefs.set(PREF_FOLDER, folder.getPath());
		String name = "camera_" + new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()) + "." + Ffmpeg.extension(s.container());
		File file = new File(folder, name);
		/* The modes read by Detect, else read now */
		List<Ffmpeg.Mode> modes = s.camera().equals(lastModesCamera) ? lastModes : readModes(s.camera());
		Ffmpeg.Chosen mode = Ffmpeg.choose(modes, s.width(), s.height(), s.fps(), s.preferRate());
		List<String> command = Ffmpeg.command(exe, s.camera(), mode, s.seconds(), s.container(), file.getPath(), s.quality(), s.bitrate());
		if (IJ.debugMode) {
			IJ.log(String.join(" ", command));
		}
		if (stopped) {
			return "Stopped before the recording began";
		}

		/* The progress comes on stdout (key=value lines), the messages on stderr (the last ones are kept) */
		Process p = new ProcessBuilder(command).start();
		process = p;
		if (stopped) {
			stop();
		}
		watch(p);
		Deque<String> messages = new ArrayDeque<>();
		Thread reader = new Thread(() -> {
			try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
				for (String line; (line = r.readLine()) != null;) {
					synchronized (messages) {
						messages.addLast(line);
						if (messages.size() > 200) {
							messages.removeFirst();
						}
					}
				}
			} catch (IOException e) {
				/* ffmpeg ended */
			}
		}, "FFmpeg messages");
		reader.setDaemon(true);
		reader.start();
		int frames = 0, dropped = 0;
		double rate = 0, seconds = 0;
		long shown = 0;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
			for (String line; (line = r.readLine()) != null;) {
				int eq = line.indexOf('=');
				if (eq < 0) {
					continue;
				}
				String value = line.substring(eq + 1).trim();
				try {
					switch (line.substring(0, eq).trim()) {
					case "frame" -> {
						frames = Integer.parseInt(value);
						running |= frames > 0;
					}
					case "fps" -> rate = Double.parseDouble(value);
					case "drop_frames" -> dropped = Integer.parseInt(value);
					case "out_time_us" -> seconds = Long.parseLong(value) / 1e6;
					default -> {
					}
					}
				} catch (NumberFormatException e) {
					/* "N/A" at the start */
				}
				if (frames > 0 && System.currentTimeMillis() - shown > 200) {
					shown = System.currentTimeMillis();
					String text = String.format(Locale.ROOT, "Recording %s: %d frames, %.1f of %d s", mode.text(), frames, seconds, s.seconds())
							+ (rate > 0 ? String.format(Locale.ROOT, ", %.1f frames/s", rate) : "");
					ui(() -> panel.setStatus(text));
				}
			}
		}
		if (!p.waitFor(15, TimeUnit.SECONDS)) {
			p.destroyForcibly().waitFor();
		}
		reader.join(5000);
		String log;
		synchronized (messages) {
			log = String.join("\n", messages);
		}
		if (frames == 0 && (stopped || silent)) {
			file.delete();
			if (silent) {
				throw new IOException("The camera delivers no images. "
						+ (Ffmpeg.SYSTEM.equals("Darwin") ? Ffmpeg.PERMISSION : "Is it used by another application?"));
			}
			return "Stopped before the first image of the camera";
		}
		if (p.exitValue() != 0 && !stopped || file.length() == 0 || frames == 0) {
			Ffmpeg.checkPermission(log);
			IJ.log("FFmpeg: " + String.join(" ", command) + "\n" + log);
			throw new IOException("ffmpeg could not record, its messages are in the Log window");
		}
		String result = String.format(Locale.ROOT, "Recorded %d frames (%s), %.1f MB%s: %s", frames, mode.text(), file.length() / 1048576.0, stopped ? ", stopped" : "", file);
		if (dropped > 0) {
			result += " - " + dropped + " frames dropped";
		}
		if (rate > 0 && rate < 0.9 * Double.parseDouble(mode.fps())) {
			result += String.format(Locale.ROOT, " - only %.1f frames/s: low light (longer exposure) or a slow disk or processor", rate);
		}
		if (s.open() && !display.isDisposed()) {
			open(exe, file, s.container().startsWith("raw"), Double.parseDouble(mode.fps())).show();
		}
		return result;
	}

	/* As virtual stack: an uncompressed AVI with ImageJ itself (8-bit stays 8-bit), the others decoded by ffmpeg (Motion JPEG: much faster) */
	private static ImagePlus open(String exe, File file, boolean raw, double fps) throws Exception {
		if (raw) {
			ImagePlus imp = AVI_Reader.openVirtual(file.getPath());
			if (imp != null) {
				imp.setTitle(file.getName());
				imp.setDimensions(1, 1, imp.getStackSize());
				imp.getCalibration().fps = fps;
				imp.getCalibration().frameInterval = 1 / fps;
				imp.getCalibration().setTimeUnit("s");
				return imp;
			}
		}
		return VideoStack.open(exe, file.getPath());
	}
}
