"""Runs the PyInstaller-built program from the command line on a generated clip and checks the result."""
import os
import subprocess
import sys

exe, workdir = sys.argv[1], sys.argv[2]
os.makedirs(workdir, exist_ok=True)
here = os.path.dirname(os.path.abspath(__file__))
ffmpeg = os.path.join(here, "..", "bin", "ffmpeg.exe")
ffprobe = os.path.join(here, "..", "bin", "ffprobe.exe")
clip = os.path.join(workdir, "in clip.mp4")           # a space in the path on purpose
out = os.path.join(workdir, "out clip.mp4")
log = os.path.join(workdir, "smoke.log")
subprocess.run([ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=192x108:r=30", "-frames:v", "90",
                "-c:v", "libx264", clip], check=True)

p = subprocess.run([exe, "--selftest-gui"], timeout=120)
print("gui selftest exit code", p.returncode)
if p.returncode != 0:
    sys.exit("GUI self-test failed")

p = subprocess.run([exe, "--cli", clip, "-o", out, "--col-step", "4", "--log", log], timeout=600)
print(open(log, encoding="utf-8").read() if os.path.exists(log) else "(no log)")
if p.returncode != 0 or not os.path.exists(out):
    sys.exit("frozen CLI run failed, exit code %s" % p.returncode)
r = subprocess.run([ffprobe, "-v", "error", "-select_streams", "v:0", "-count_packets", "-show_entries",
                    "stream=width,height,nb_read_packets", "-of", "csv=p=0", out], capture_output=True, text=True)
print("output:", r.stdout.strip())
if r.stdout.strip() != "90,108,48":
    sys.exit("unexpected output size/frame count: %r (expected 90,108,48)" % r.stdout.strip())
print("frozen program OK")
