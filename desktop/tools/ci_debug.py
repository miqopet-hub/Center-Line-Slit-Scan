"""Diagnostics: prints versions and checks each stage separately. Output goes out as annotations."""
import os, subprocess, sys, tempfile, threading
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "tests"))
import numpy as np
from slitscan import core
import test_core as T

msgs = []
def note(m):
    print(m, flush=True); msgs.append(m)

note("python %s | numpy %s" % (sys.version.split()[0], np.__version__))
note(subprocess.run([T.FFMPEG, "-version"], capture_output=True, text=True).stdout.splitlines()[0])
tmp = tempfile.mkdtemp()
clip = os.path.join(tmp, "clip.mp4")
T.run(T.FFMPEG, "-v", "error", "-y", "-f", "lavfi", "-i",
      "color=c=black:s=96x64:r=30,format=gbrp,geq=r='X*255/W':g='mod(N*13,256)':b='Y*255/H',"
      "scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int,format=yuv420p",
      "-frames:v", "30", "-c:v", "libx264", "-crf", "8", "-colorspace", "bt709", "-color_primaries", "bt709",
      "-color_trc", "bt709", "-color_range", "tv", clip)
info = core.probe(clip)
note("probe: %dx%d packets=%d full=%s pix=%s" % (info.width, info.height, info.packets, info.full_range, info.pix_fmt))

# 1) does the pipeline's decode equal the test's decode?
Y, U, V = T.decode_raw(clip, 96, 64)
frames = []
core._decode_pass(info, 1, lambda y, u, v: frames.append((y.copy(), u.copy(), v.copy())), threading.Event(), lambda n: None)
same = len(frames) == len(Y) and all(np.array_equal(frames[i][0], Y[i]) and np.array_equal(frames[i][1], U[i]) and np.array_equal(frames[i][2], V[i]) for i in range(len(Y)))
note("decode stage identical to test decode: %s (%d vs %d frames)" % (same, len(frames), len(Y)))

# 2) spool + assembler vs expected, no encoder involved
exp, wp, hp = T.expected_frames(clip, 96, 64, 1, 1)
sp = core.CubeSpool(os.path.join(tmp, "sp"), 96, 64, 1, 0, 96, 40)
for y, u, v in frames:
    sp.add_frame(y, u, v)
sp.close()
asm = core.Assembler(64, len(frames), False)
bad = 0
k = 0
for g in sp.groups:
    lum, uu, vv = sp.read_group(g)
    xs = g.x0 + g.step * np.arange(g.n)
    cidx = np.searchsorted(g.cs, xs >> 1)
    for j in range(g.n):
        f = asm.build(lum, uu, vv, j, int(cidx[j]))
        if not np.array_equal(f, exp[k]):
            bad += 1
        k += 1
note("spool+assembler stage: %d of %d photos differ from expected" % (bad, k))

# 3) full pipeline with ffv1, and where it differs
out = os.path.join(tmp, "o.mkv")
core.make_video(info, out, core.Options(codec="ffv1", work_dir=tmp))
fs = wp * hp * 3 // 2
for pix in ("yuv420p",):
    d = T.run(T.FFMPEG, "-v", "error", "-nostdin", "-i", out, "-f", "rawvideo", "-pix_fmt", pix, "-")
    got = np.frombuffer(d, dtype=np.uint8).reshape(-1, fs)
    nb = sum(not np.array_equal(got[i], exp[i]) for i in range(len(exp)))
    note("encoder stage (%s readback): %d of %d photos differ" % (pix, nb, len(exp)))
    d0 = np.abs(got[0].astype(int) - exp[0].astype(int))
    note("  photo0 maxdiff %d, differing values %d" % (d0.max(), int((d0 > 0).sum())))
    # does the encoded file match when read back without any pixel-format request?
    d2 = T.run(T.FFMPEG, "-v", "error", "-nostdin", "-i", out, "-f", "rawvideo", "-")
    note("  readback without -pix_fmt: %d bytes (expected %d)" % (len(d2), fs * len(exp)))
note(subprocess.run([T.FFPROBE, "-v", "error", "-show_entries", "stream=pix_fmt,color_range,color_space", "-of", "csv=p=0", out], capture_output=True, text=True).stdout.strip())
print("::notice title=ci_debug::" + " || ".join(msgs)[:1800])
