"""
End-to-end tests of the desktop engine against ffmpeg.

Expected photos are computed here with a plain loop from ffmpeg's own decoded frames, then compared
byte for byte with what the program writes (using the lossless FFV1 codec so the encoder cannot
change a single value).
"""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

import numpy as np

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from slitscan import core  # noqa: E402

FFMPEG = core.find_tool("ffmpeg")
FFPROBE = core.find_tool("ffprobe")
ASSETS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "app", "src", "androidTest", "assets")
NW = {"creationflags": 0x08000000} if os.name == "nt" else {}


def run(*cmd):
    r = subprocess.run(list(cmd), capture_output=True, **NW)
    if r.returncode != 0:
        raise RuntimeError("command failed: %s\n%s" % (" ".join(cmd), r.stderr.decode(errors="replace")[-800:]))
    return r.stdout


def even(n):
    return (n + 1) & ~1


def decode_raw(path, w, h, pix="yuv420p"):
    data = run(FFMPEG, "-v", "error", "-nostdin", "-i", path, "-map", "0:v:0", "-fps_mode", "passthrough",
               "-f", "rawvideo", "-pix_fmt", pix, "-")
    fs = w * h + 2 * ((w + 1) // 2) * ((h + 1) // 2)
    assert len(data) % fs == 0, (len(data), fs)
    n = len(data) // fs
    a = np.frombuffer(data, dtype=np.uint8).reshape(n, fs)
    cw, ch = (w + 1) // 2, (h + 1) // 2
    return (a[:, : w * h].reshape(n, h, w),
            a[:, w * h: w * h + cw * ch].reshape(n, ch, cw),
            a[:, w * h + cw * ch:].reshape(n, ch, cw))


def expected_frames(path, w, h, interval, col_step, full=False):
    """Independent re-implementation: list of expected I420 canvases, one per photo."""
    Y, U, V = decode_raw(path, w, h, "yuvj420p" if full else "yuv420p")
    sel = np.arange(0, len(Y), interval)
    ns = len(sel)
    wp, hp = even(ns), even(h)
    hc = (h + 1) // 2
    black = 0 if full else 16
    out = []
    for x in range(0, w, col_step):
        fy = np.full((hp, wp), black, dtype=np.uint8)
        fu = np.full((hp // 2, wp // 2), 128, dtype=np.uint8)
        fv = np.full((hp // 2, wp // 2), 128, dtype=np.uint8)
        for ti, t in enumerate(sel):
            fy[:h, ti] = Y[t, :, x]
        for ct in range((ns + 1) // 2):
            for dst, src in ((fu, U), (fv, V)):
                a = src[sel[2 * ct], :, x >> 1].astype(np.int32)
                if 2 * ct + 1 < ns:
                    b = src[sel[2 * ct + 1], :, x >> 1].astype(np.int32)
                    a = (a + b + 1) >> 1
                dst[:hc, ct] = a
        out.append(np.concatenate([fy.ravel(), fu.ravel(), fv.ravel()]))
    return out, wp, hp


def probe_out(path):
    out = run(FFPROBE, "-v", "error", "-select_streams", "v:0", "-count_packets", "-show_entries",
              "stream=width,height,nb_read_packets,color_range", "-of", "default=nw=1", path).decode()
    d = dict(line.split("=") for line in out.split())
    return int(d["width"]), int(d["height"]), int(d["nb_read_packets"]), d.get("color_range")


class Base(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp(prefix="slitscan_test_")
        cls.clip = os.path.join(cls.tmp, "clip.mp4")
        run(FFMPEG, "-v", "error", "-y", "-f", "lavfi", "-i",
            "color=c=black:s=96x64:r=30,format=gbrp,geq=r='X*255/W':g='mod(N*13,256)':b='Y*255/H',"
            "scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int,format=yuv420p",
            "-frames:v", "30", "-c:v", "libx264", "-crf", "8", "-colorspace", "bt709", "-color_primaries", "bt709",
            "-color_trc", "bt709", "-color_range", "tv", cls.clip)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def check_exact(self, src, interval, col_step, name, max_pp=0, full=False):
        info = core.probe(src)
        out = os.path.join(self.tmp, name + ".mkv")
        res = core.make_video(info, out, core.Options(fps=24, interval=interval, col_step=col_step, codec="ffv1",
                                                      max_photos_per_pass=max_pp, work_dir=self.tmp))
        exp, wp, hp = expected_frames(src, info.width, info.height, interval, col_step, full)
        self.assertEqual(res.problems, [])
        self.assertEqual((res.width, res.height), (wp, hp))
        self.assertEqual(res.photos, len(exp))
        w, h, pk, _ = probe_out(out)
        self.assertEqual((w, h, pk), (wp, hp, len(exp)))
        fs = wp * hp * 3 // 2
        data = run(FFMPEG, "-v", "error", "-nostdin", "-i", out, "-f", "rawvideo", "-pix_fmt", "yuvj420p" if full else "yuv420p", "-")
        self.assertEqual(len(data), fs * len(exp))
        got = np.frombuffer(data, dtype=np.uint8).reshape(len(exp), fs)
        bad = [i for i in range(len(exp)) if not np.array_equal(got[i], exp[i])]
        diag = ""
        if bad:
            i = bad[0]
            ysz = wp * hp
            dl = np.abs(got[i, :ysz].astype(int) - exp[i][:ysz].astype(int))
            dc = np.abs(got[i, ysz:].astype(int) - exp[i][ysz:].astype(int))
            diag = "%s: first bad photo %d canvas %dx%d luma maxdiff %d (%d px) chroma maxdiff %d (%d px) full=%s" % (
                name, i, wp, hp, dl.max(), int((dl > 0).sum()), dc.max(), int((dc > 0).sum()), full)
        self.assertEqual(bad, [], "photos that differ: %s %s" % (bad[:10], diag))
        return res


class ExactTests(Base):
    def test_every_column_every_frame(self):
        res = self.check_exact(self.clip, 1, 1, "t1")
        self.assertEqual((res.photos, res.width, res.height, res.kept_frames), (96, 30, 64, 30))

    def test_even_interval_and_column_step(self):
        self.check_exact(self.clip, 4, 3, "t2")

    def test_odd_frame_count_gets_black_padding(self):
        res = self.check_exact(self.clip, 7, 5, "t3")   # 5 frames -> canvas 6 wide
        self.assertEqual(res.width, 6)
        self.assertTrue(any("black" in n for n in res.notes))

    def test_several_passes_give_identical_result(self):
        res = self.check_exact(self.clip, 1, 1, "t4", max_pp=7)
        self.assertEqual(res.passes, 14)

    def test_rotated_source(self):
        rot = os.path.join(ASSETS, "test_pattern_rot.mp4")
        info = core.probe(rot)
        self.assertEqual((info.width, info.height), (96, 128))
        self.assertIn(abs(info.rotation), (90, 270))
        self.check_exact(rot, 3, 4, "t5")

    def test_variable_frame_rate_keeps_every_frame(self):
        vfr = os.path.join(self.tmp, "vfr.mp4")
        run(FFMPEG, "-v", "error", "-y", "-i", self.clip, "-vf", "select='not(eq(mod(n,7),3))'", "-fps_mode", "passthrough",
            "-c:v", "libx264", "-crf", "8", vfr)
        info = core.probe(vfr)
        self.assertEqual(info.packets, 26)
        res = self.check_exact(vfr, 1, 1, "t6")
        self.assertEqual((res.decoded, res.kept_frames, res.width), (26, 26, 26))

    def test_full_range_source_is_not_rescaled(self):
        full = os.path.join(self.tmp, "full.mp4")
        run(FFMPEG, "-v", "error", "-y", "-i", self.clip, "-pix_fmt", "yuvj420p", "-color_range", "pc", "-c:v", "libx264", "-crf", "8", full)
        info = core.probe(full)
        self.assertTrue(info.full_range)
        self.check_exact(full, 1, 2, "t7", full=True)
        w, h, pk, rng = probe_out(os.path.join(self.tmp, "t7.mkv"))
        self.assertEqual(rng, "pc")


class OtherTests(Base):
    def test_x264_output_matches_closely(self):
        info = core.probe(self.clip)
        out = os.path.join(self.tmp, "x264.mp4")
        res = core.make_video(info, out, core.Options(fps=30, interval=1, col_step=4, codec="x264", crf=10, work_dir=self.tmp))
        exp, wp, hp = expected_frames(self.clip, 96, 64, 1, 4)
        w, h, pk, rng = probe_out(out)
        self.assertEqual((w, h, pk), (30, 64, 24))
        fs = wp * hp * 3 // 2
        data = run(FFMPEG, "-v", "error", "-nostdin", "-i", out, "-f", "rawvideo", "-pix_fmt", "yuv420p", "-")
        got = np.frombuffer(data, dtype=np.uint8).reshape(24, fs).astype(np.int32)
        diff = np.abs(got - np.stack(exp).astype(np.int32)).mean()
        self.assertLess(diff, 2.5)
        self.assertEqual(rng, "tv")

    def test_video_wider_than_phone_encoders_allow(self):
        wide = os.path.join(self.tmp, "wide_src.mp4")
        run(FFMPEG, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=32x32:r=30", "-frames:v", "4620",
            "-c:v", "libx264", "-crf", "20", wide)
        info = core.probe(wide)
        self.assertEqual(info.packets, 4620)
        out = os.path.join(self.tmp, "wide.mp4")
        res = core.make_video(info, out, core.Options(fps=30, col_step=8, codec="x264", crf=20, work_dir=self.tmp))
        w, h, pk, _ = probe_out(out)
        self.assertEqual((w, h, pk), (4620, 32, 4))
        self.assertEqual(res.problems, [])

    def test_progress_and_cancel(self):
        import threading
        info = core.probe(self.clip)
        ev = threading.Event()
        seen = []

        def prog(label, frac):
            seen.append(frac)
            if frac > 0.3:
                ev.set()
        with self.assertRaises(core.Cancelled):
            core.make_video(info, os.path.join(self.tmp, "c.mkv"), core.Options(codec="ffv1", work_dir=self.tmp), prog, ev)
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "c.mkv")))
        self.assertTrue(seen)
        leftovers = [d for d in os.listdir(self.tmp) if d.startswith("slitscan_")]
        self.assertEqual(leftovers, [])

    def test_not_enough_disk_space_is_reported(self):
        info = core.probe(self.clip)
        plan = core.make_plan(info, core.Options(work_dir=self.tmp))
        self.assertGreaterEqual(plan.passes, 1)
        big = core.VideoInfo(**{**info.__dict__, "packets": 10 ** 9, "width": 100000})
        plan2 = core.make_plan(big, core.Options(work_dir=self.tmp))
        self.assertEqual(plan2.passes, 0)
        with self.assertRaises(core.SlitScanError):
            core.make_video(big, os.path.join(self.tmp, "x.mp4"), core.Options(work_dir=self.tmp))

    def test_plan_numbers(self):
        info = core.probe(self.clip)
        p = core.make_plan(info, core.Options(fps=30, interval=2, col_step=3, work_dir=self.tmp))
        self.assertEqual((p.kept, p.photos, p.canvas_w, p.canvas_h), (15, 32, 16, 64))
        self.assertAlmostEqual(p.duration, 32 / 30)


if __name__ == "__main__":
    unittest.main(verbosity=2)
