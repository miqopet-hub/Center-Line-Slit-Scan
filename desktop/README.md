# Center-Line Slit Scan — desktop version

Makes the "one slit-scan photo per scan line, then a video of all photos" from a clip, with no encoder width limit
(the video can be far wider than 4096 px; very wide videos play badly on phones/TVs, so use a PC player).

## Windows
Download the `SlitScanVideo-windows` artifact from the latest *Desktop* run on GitHub Actions, unzip, run `SlitScanVideo.exe`.
ffmpeg is bundled. Pick the video, choose settings, press Make video.

## Mac / Linux
    pip install numpy
    # ffmpeg and ffprobe must be on PATH
    python desktop/slitscan_app.py            # GUI
    python desktop/slitscan_app.py --cli in.mp4 -o out.mp4 --fps 30 --interval 1 --col-step 1

Options: `--interval N` (use every Nth frame), `--col-step N` (every Nth scan line), `--codec x264|x265|ffv1`,
`--quality standard|high|max`, `--work-dir DIR` (temp space; needs room for the spooled frames).

## Accuracy
Every decoded frame is used (variable frame rate is not assumed); luma is copied bit-exactly, no resizing or blending.
Tests compare output against an independent computation using lossless FFV1.
