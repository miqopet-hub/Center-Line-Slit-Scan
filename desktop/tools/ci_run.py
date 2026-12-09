"""Runs a command; on failure prints the tail of its output as a GitHub annotation so it is readable via the API."""
import subprocess
import sys

label = sys.argv[1]
cmd = sys.argv[2:]
r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
sys.stdout.write(r.stdout)
sys.stdout.flush()
if r.returncode != 0:
    tail = " | ".join(l.strip() for l in r.stdout.strip().splitlines()[-14:] if l.strip())
    print("::error title=%s::%s" % (label, tail[-1500:].replace("%", "%25")))
    sys.exit(r.returncode)
print("::notice title=%s::ok" % label)
