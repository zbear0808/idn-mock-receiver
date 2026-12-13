# Step 6: video

`clj -M:<platform>:sim render --scene SCENE --recording FILE --out OUT.mp4`
renders a recording to a video.

## Options

```
--scene FILE         the scene (step 4)
--recording FILE     the recording (step 3)
--out FILE           .mp4 or .mov through ffmpeg; a directory for PNGs
--from S --to S      seconds from the recording's start (default: all of it)
--fps N              overrides the scene's camera
--resolution WxH     overrides the scene's camera
--audio FILE         muxed in; --audio-offset S shifts it (positive: later)
--crf N              x264 quality (default 16)
--ffmpeg PATH        default: ffmpeg on the PATH
```

## `idn-mock.sim.video`

- Starts `ffmpeg -y -f rawvideo -pix_fmt rgba -s WxH -r FPS -i -
  [-itsoffset S -i AUDIO] -map 0:v [-map 1:a -c:a aac -shortest]
  -c:v libx264 -preset slow -crf N -pix_fmt yuv420p OUT`
  with `ProcessBuilder`; frames go to its stdin; its stderr is kept (the
  last 50 lines) and shown if it exits non-zero.
- No ffmpeg (not on the PATH, or `--out` is a directory): PNG frames,
  `frame-000001.png` ..., through `ImageIO`, and the ffmpeg command to
  make them a video is printed.
- Frame k covers `[start + k/fps, start + k/fps + shutter)` on the
  recording's clock (its header's `:started-ns` plus the offset).
- The pipeline overlaps: the GPU renders frame k+1 while frame k is written
  (two read-back buffers, step 5), and a bounded queue (4 frames) between
  the renderer thread and the writer thread keeps memory flat.
- Progress on one line: frame, time in the show, frames per second, an
  estimate of the time left.
- Ctrl-C closes ffmpeg's stdin, so the file written so far is playable.

## Tests (`gpu-test/`)

- A recording of 1 s, made in the test (a sender streaming a square to one
  unit with `--record`'s recorder), rendered at 64x36 and 10 fps: ffmpeg's
  output has 10 frames (`ffprobe -count_frames`), and frame 5 isn't black.
  Skipped, with a message, when ffmpeg isn't installed.
- The same to a directory: 10 PNGs, of the size asked for.
- `--from`/`--to` give the frame count they say.
- ffmpeg failing (a bad `--crf`) is an error with ffmpeg's message.

## Status

Done: `idn-mock.sim.film` (frames from a recording, the CPU half),
`idn-mock.sim.video` (ffmpeg, or PNGs), `idn-mock.sim.main` (`sim render`,
the CPU computing frame k+1 while the GPU draws k),
`gpu-test/idn_mock/sim/video_test.clj`, and `dev/demo_show.clj`
(`clj -M:demo`), a show to record without laser-show. Ctrl-C leaves an
unfinished file; a stream cursor for long recordings is still to do
(`replay/events` reads it whole).

On the M1: the demo's 12 s, four projectors, 1080p 30 fps, renders at
about 40 frames a second (720p: about 60).

## Done when

A minute of a laser-show recording on two units renders to an MP4 that
plays in QuickTime, and the tests pass.
