# FFmpeg camera recorder and video reader for SWTImageJ

Records cameras (webcams, USB microscopes) with an installed [FFmpeg](https://ffmpeg.org) and opens videos as virtual
stacks in [SWTImageJ](https://github.com/eclipse-swtimagej/SWTImageJ). FFmpeg reads the camera and writes the file
itself, the images don't pass through Java: this makes large sizes at high frame rates possible, as far as the camera
and the disk allow it. The plugin is pure Java and needs no further jars.

![The camera recorder](images/recorder.png)

## Installation

1. Install FFmpeg:
   * macOS: `brew install ffmpeg`
   * Windows: `winget install ffmpeg`
   * Linux: with the package manager, e.g. `sudo apt install ffmpeg`
2. Copy `FFmpeg_Recorder.jar` of the [latest release](https://github.com/Bio7/swtimagej-ffmpeg/releases/latest) into the
   `plugins` folder of SWTImageJ and restart it.

**macOS and the camera:** the application that starts FFmpeg needs the permission for the camera (System Settings >
Privacy & Security > Camera). macOS only asks for it if the application is prepared for the camera:

* `NSCameraUsageDescription` in its `Info.plist`, and
* the entitlement `com.apple.security.device.camera` in its signature, if it is signed with the hardened runtime.

If one is missing, macOS refuses the camera without a message: the symbol of the camera can appear in the menu bar, but no
image arrives. The recorder ends FFmpeg after 30 s then, **Stop** ends it at once. Without such an application start
SWTImageJ from the Terminal: then the permission of the Terminal counts.

## Plugins > FFmpeg > Camera Recorder...

1. **Detect** finds FFmpeg, the cameras and the modes of the first camera (format, size, frame rates). Another FFmpeg can
   be selected with **Browse...**, the choice is remembered.
2. A click on a mode takes its size and frame rate. If the camera doesn't support the values, the nearest mode below them
   is used; **Prefer** decides whether the size or the frame rate comes first.
3. **Start recording** records the given number of seconds, **Stop** ends it earlier. The file is complete in both cases.

| File | Content | Opened |
|---|---|---|
| avi | Motion JPEG. Windows, Linux: the JPEG images of the camera as they are | decoded by FFmpeg |
| mp4 | small: HEVC with the hardware encoder (macOS), H.264 (Windows, Linux) | decoded by FFmpeg |
| raw RGB | uncompressed, 4K at 30 frames/s: about 750 MB/s | by ImageJ |
| raw 8-bit gray | uncompressed, 4K at 30 frames/s: about 250 MB/s | by ImageJ |

For measurements of intensities use a raw file: avi and mp4 are compressed with losses. If the camera only delivers JPEG
images, raw files don't improve them. The status line tells if the frame rate wasn't reached or frames were dropped.

## Plugins > FFmpeg > Open Video...

Opens the videos that FFmpeg can read (mp4, mov, mkv, avi, webm, MPEG, gif, ...) as virtual stack. Only the frames shown are
decoded, so long videos need little memory. The frames are found by their own times: videos with a changing frame rate,
as of phones, have the right frames, too. The label of a slice is its time, the calibration has the (mean) frame rate.

While frames are shown one after the other, one FFmpeg keeps running and delivers them: about 12 ms for a 4K frame
(H.264, Apple silicon, without the drawing). A jump to another place starts it again, there a compressed video is
decoded from the key frame before: this can take some tenths of a second. The frames are RGB images, the sound
isn't read. Macro:

```
run("Open Video...", "open=/path/video.mp4");
```

To work with all frames in memory: **Image > Duplicate...**, or a part of them with a range.

## Build

JDK 21 or newer and Maven. Copy the jar of SWTImageJ to `lib/org.eclipse.swt.imagej.jar` (see [lib/README.txt](lib/README.txt)):

```
mvn package
```

The result is `target/FFmpeg_Recorder.jar`.

## License

[EPL-2.0](LICENSE). FFmpeg is not part of this plugin: it is started as a separate program that you install yourself, with
its own license (LGPL or GPL, depending on the build). This project isn't affiliated with the FFmpeg project; FFmpeg is a
trademark of Fabrice Bellard.
