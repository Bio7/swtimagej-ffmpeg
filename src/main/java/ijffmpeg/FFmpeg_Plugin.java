// SPDX-License-Identifier: EPL-2.0
package ijffmpeg;

import ij.IJ;
import ij.ImagePlus;
import ij.io.OpenDialog;
import ij.plugin.PlugIn;

/**
 * Plugins &gt; FFmpeg: the camera recorder and the opening of videos as virtual stacks.
 * Macro: run("Open Video...", "open=/path/video.mp4");
 */
public class FFmpeg_Plugin implements PlugIn {

	@Override
	public void run(String arg) {
		if (arg.equals("recorder")) {
			Recorder.open();
			return;
		}
		OpenDialog od = new OpenDialog("Open Video...", null);
		String path = od.getPath();
		if (path == null) {
			return;
		}
		try {
			IJ.showStatus("FFmpeg: reading " + od.getFileName() + " ...");
			ImagePlus imp = VideoStack.open(Ffmpeg.findAny(Recorder.ffmpegChoice()), path);
			imp.show();
			IJ.showStatus(VideoStack.describe(imp));
		} catch (Exception e) {
			IJ.showStatus("");
			IJ.error("Open Video", Recorder.message(e));
		}
	}
}
