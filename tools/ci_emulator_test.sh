#!/usr/bin/env bash
# Runs the instrumentation tests on the emulator. On failure, prints test failures and relevant
# logcat lines as GitHub annotations.
set +e
./gradlew connectedDebugAndroidTest --no-daemon 2>&1 | tee emu.log
rc=${PIPESTATUS[0]}
if [ $rc -ne 0 ]; then
  grep -E "^e: |What went wrong|Execution failed|FAILED|AssertionError|Exception" emu.log | head -10 | while IFS= read -r l; do
    echo "::error::${l:0:480}"
  done
  adb logcat -d -t 800 2>/dev/null | grep -E "slitscan|AndroidRuntime|FATAL|CCodec|MediaCodec" | tail -12 | while IFS= read -r l; do
    echo "::error::logcat: ${l:0:440}"
  done
fi
if [ $rc -ne 0 ]; then
  w=$(grep -A10 "What went wrong" emu.log | tr '\n' ' ' | tr -s ' ')
  echo "::error::${w:0:900}"
fi
# Always report how many tests really ran, so "green" cannot mean "nothing ran".
python3 - <<'PY'
import glob,re
tot=fail=0
names=[]
for f in glob.glob('app/build/outputs/androidTest-results/connected/**/*.xml', recursive=True):
    t=open(f,errors='ignore').read()
    m=re.search(r'<testsuite [^>]*tests="(\d+)"[^>]*failures="(\d+)"[^>]*errors="(\d+)"',t)
    if m: tot+=int(m.group(1)); fail+=int(m.group(2))+int(m.group(3))
    names+=re.findall(r'<testcase name="([^"]+)"',t)
print("::notice title=Emulator tests::ran %d tests, %d failed: %s" % (tot,fail,", ".join(names)))
PY
exit $rc
