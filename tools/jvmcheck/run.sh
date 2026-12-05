#!/bin/bash
# RawLab JVM check (v0.18): compiles every non-UI source file
# against small Android stubs and runs the numeric tests.
#
# Needs: a JDK and kotlinc 1.9.24 on PATH (the npm package
# "kotlin-compiler@1.9.24" ships the full compiler: npm pack it,
# untar, use package/bin/kotlinc).
#
# Usage (from the repository root):
#   tools/jvmcheck/run.sh             # compile + 16-bit checks
#   tools/jvmcheck/run.sh regression  # also print 8-bit stage hashes
#
# For an 8-bit regression check, run "regression" on the old and
# the new commit and diff the printed hashes.
set -e
export JAVA_TOOL_OPTIONS= _JAVA_OPTIONS=
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
SRC="$ROOT/app/src/main/java/com/amano/rawlab"
B="$HERE/build"
mkdir -p "$B/stubs"
KC="$(dirname "$(readlink -f "$(command -v kotlinc)")")/../lib/kotlin-stdlib.jar"
javac -nowarn -d "$B/stubs" "$HERE"/stubs/android/graphics/*.java "$HERE"/stubs/org/json/*.java
FILES=""
for f in "$SRC"/*.kt; do
  case "$(basename "$f")" in MainActivity.kt|Presets.kt) ;; *) FILES="$FILES $f";; esac
done
echo "== compiling app sources (all but MainActivity.kt / Presets.kt)"
kotlinc -nowarn -cp "$B/stubs" -d "$B/app.jar" $FILES "$HERE/stubs/kotlinx/coroutines/Stubs.kt"
kotlinc -nowarn -cp "$B/stubs:$B/app.jar" -d "$B/tests.jar" "$HERE/tests/Scene.kt" "$HERE/tests/Check16.kt" "$HERE/tests/Regression8.kt" "$HERE/tests/AutoCheck.kt"
CP="$B/stubs:$B/app.jar:$B/tests.jar:$KC"
cd "$HERE"
if [ "$1" = "regression" ]; then
  echo "== 8-bit stage hashes"
  java -cp "$CP" com.amano.rawlab.check.Regression8Kt
fi
echo "== 16-bit checks"
java -Xmx2g -cp "$CP" com.amano.rawlab.check.Check16Kt
echo "== auto corrections"
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CP" com.amano.rawlab.check.AutoCheckKt
