"""Runs a command; on failure prints the tail of its output as a GitHub annotation so it is readable via the API."""
import subprocess
import sys

label = sys.argv[1]
cmd = sys.argv[2:]
r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
sys.stdout.write(r.stdout)
sys.stdout.flush()
if r.returncode != 0:
    names = [l.strip() for l in r.stdout.splitlines() if l.startswith(("FAIL:", "ERROR:"))]
    if names:
        print("::error title=%s failing tests::%s" % (label, " ; ".join(names)[:1400]))
    msgs = [l.strip() for l in r.stdout.splitlines() if "Error" in l and not l.startswith(("FAIL", "ERROR"))]
    for m in msgs[:6]:
        print("::error title=%s detail::%s" % (label, m[:1400].replace("%", "%25")))
    tail = " | ".join(l.strip() for l in r.stdout.strip().splitlines()[-14:] if l.strip())
    print("::error title=%s::%s" % (label, tail[-1500:].replace("%", "%25")))
    sys.exit(r.returncode)
print("::notice title=%s::ok" % label)
