"""Speed test: makes a synthetic 1080p clip and runs the full job. usage: benchmark.py [frames] [col_step]"""
import os, subprocess, sys, tempfile, time
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from slitscan import core

frames = int(sys.argv[1]) if len(sys.argv) > 1 else 300
step = int(sys.argv[2]) if len(sys.argv) > 2 else 1
tmp = tempfile.mkdtemp(prefix="slitbench_")
clip = os.path.join(tmp, "clip.mp4")
subprocess.run([core.find_tool("ffmpeg"), "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=1920x1080:r=30",
                "-frames:v", str(frames), "-c:v", "libx264", "-crf", "18", clip], check=True)
info = core.probe(clip)
print(info.describe())
opts = core.Options(fps=30, col_step=step, work_dir=tmp)
print(core.make_plan(info, opts).describe())
t0 = time.time()
last = [0]
def prog(label, frac):
    if time.time() - last[0] > 5:
        last[0] = time.time(); print(f"  {time.time()-t0:6.1f}s  {frac*100:5.1f}%  {label}")
res = core.make_video(info, os.path.join(tmp, "out.mp4"), opts, prog)
print(f"DONE in {res.seconds:.1f} s: {res.photos} photos, {res.width}x{res.height}, size {os.path.getsize(res.out_path)/1e6:.0f} MB, passes {res.passes}")
print("problems:", res.problems)
import shutil; shutil.rmtree(tmp, ignore_errors=True)
