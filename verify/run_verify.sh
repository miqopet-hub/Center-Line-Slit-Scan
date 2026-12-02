#!/usr/bin/env bash
# Compiles the pure-Kotlin core (app/src/main/java/.../core) together with CoreVerify.kt
# using any Kotlin compiler and runs the checks. Needs: java, ffmpeg.
#
#   KOTLIN_CP   classpath containing kotlin-compiler-embeddable + stdlib (defaults to Gradle's lib dir)
#   WORK        scratch directory
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
WORK="${WORK:-$(mktemp -d)}"
OUT="$WORK/classes"
mkdir -p "$OUT"

if command -v kotlinc >/dev/null 2>&1; then
  kotlinc "$ROOT"/app/src/main/java/com/centerline/slitscan/core/*.kt "$HERE/CoreVerify.kt" -d "$OUT"
  RUNCP="$OUT:$(dirname "$(dirname "$(readlink -f "$(command -v kotlinc)")")")/lib/kotlin-stdlib.jar"
else
  GL="${GRADLE_LIB:-$(ls -d /opt/gradle*/lib | head -1)}"
  java -cp "$GL/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -cp "$GL/kotlin-stdlib-2.0.21.jar" \
    "$ROOT"/app/src/main/java/com/centerline/slitscan/core/*.kt "$HERE/CoreVerify.kt" -d "$OUT"
  RUNCP="$OUT:$GL/kotlin-stdlib-2.0.21.jar"
fi

java -Dwork="$WORK" -cp "$RUNCP" CoreVerifyKt
echo
echo "--- streaming test with a 64 MB heap ---"
java -Xmx64m -Dwork="$WORK" -cp "$RUNCP" CoreVerifyKt big
