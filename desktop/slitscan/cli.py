"""Command line front end: python slitscan_app.py --cli input.mp4 -o out.mp4 [options]"""
import argparse
import os
import sys
import threading

from . import core

QUALITY = {"standard": 20, "high": 16, "max": 12}


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(
        prog="slitscan_app --cli",
        description="One slit-scan photo per scan line, assembled into a video.",
    )
    ap.add_argument("input", help="source video")
    ap.add_argument("-o", "--output", help="output file (default: <input>_scanvideo.mp4, or .mkv for lossless)")
    ap.add_argument("--fps", type=int, default=30, help="frame rate of the result (default 30)")
    ap.add_argument("--col-step", type=int, default=1, help="a photo for every n-th column (default 1 = every column)")
    ap.add_argument("--interval", type=int, default=1, help="use every n-th source frame (default 1 = every frame)")
    ap.add_argument("--codec", choices=["x264", "x265", "ffv1"], default="x264",
                    help="x264 = H.264 MP4 (default), x265 = HEVC MP4, ffv1 = lossless MKV (huge, exact pixels)")
    ap.add_argument("--quality", choices=list(QUALITY), default="high")
    ap.add_argument("--crf", type=int, help="override the quality number (lower = better, x264 scale)")
    ap.add_argument("--work-dir", help="folder for temporary files (needs several GB free)")
    ap.add_argument("--max-photos-per-pass", type=int, default=0, help=argparse.SUPPRESS)
    ap.add_argument("--log", help="also write messages to this file")
    a = ap.parse_args(argv)

    if sys.stdout is None:  # windowed (no console) build
        sys.stdout = open(os.devnull, "w")
    logf = open(a.log, "w", encoding="utf-8") if a.log else None

    def say(msg):
        print(msg, flush=True)
        if logf:
            logf.write(msg + "\n")
            logf.flush()

    try:
        info = core.probe(a.input)
        say(info.describe())
        out = a.output
        if not out:
            base = os.path.splitext(a.input)[0]
            out = base + "_scanvideo" + (".mkv" if a.codec == "ffv1" else ".mp4")
        opts = core.Options(fps=a.fps, interval=a.interval, col_step=a.col_step, codec=a.codec,
                            crf=a.crf if a.crf is not None else QUALITY[a.quality], work_dir=a.work_dir,
                            max_photos_per_pass=a.max_photos_per_pass)
        say(core.make_plan(info, opts).describe())
        last = [-1]

        def prog(label, frac):
            pct = int(frac * 100)
            if pct != last[0]:
                last[0] = pct
                say(f"[{pct:3d}%] {label}")

        res = core.make_video(info, out, opts, prog, threading.Event())
        say(f"Saved {res.out_path}")
        say(f"{res.photos} photos, video {res.width} x {res.height}, {res.seconds:.1f} s")
        for n in res.notes:
            say("note: " + n)
        for p in res.problems:
            say("PROBLEM: " + p)
        return 1 if res.problems else 0
    except core.SlitScanError as e:
        say(f"ERROR: {e}")
        return 2
    except KeyboardInterrupt:
        say("Cancelled.")
        return 130
    finally:
        if logf:
            logf.close()


if __name__ == "__main__":
    sys.exit(main())
