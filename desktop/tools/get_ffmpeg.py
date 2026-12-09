"""Downloads static Windows ffmpeg.exe and ffprobe.exe into desktop/bin (used by the CI build)."""
import io
import os
import sys
import urllib.request
import zipfile

URLS = [
    "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip",
    "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
]
dest = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "bin")
os.makedirs(dest, exist_ok=True)
last = None
for url in URLS:
    try:
        print("downloading", url, flush=True)
        data = urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "slitscan-ci"}), timeout=600).read()
        z = zipfile.ZipFile(io.BytesIO(data))
        found = 0
        for name in z.namelist():
            base = name.rsplit("/", 1)[-1]
            if base in ("ffmpeg.exe", "ffprobe.exe") and "/bin/" in name:
                with open(os.path.join(dest, base), "wb") as f:
                    f.write(z.read(name))
                found += 1
        if found == 2:
            print("ok:", os.listdir(dest))
            sys.exit(0)
    except Exception as e:  # noqa: BLE001
        last = e
        print("failed:", e, flush=True)
print("could not obtain ffmpeg:", last)
sys.exit(1)
