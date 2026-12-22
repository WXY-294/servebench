#!/usr/bin/env bash
# ============================================================
#  ServeBench build script (macOS / Linux / WSL)
#  Requires only a JDK (17+).
#
#  Usage:
#    ./build.sh        compile + run self-tests + package jar
#    ./build.sh test   compile only
# ============================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
OUT="$ROOT/build"
CLASSES="$OUT/classes"
TEST_CLASSES="$OUT/test-classes"
JAR="$OUT/servebench.jar"

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
  JAVAC="$JAVA_HOME/bin/javac"
  JAR_TOOL="$JAVA_HOME/bin/jar"
  JAVA="$JAVA_HOME/bin/java"
else
  JAVAC="javac"
  JAR_TOOL="jar"
  JAVA="java"
fi

CP_SEP=":"

mkdir -p "$OUT"

cd "$ROOT"

echo "==> Compiling main sources"
mkdir -p "$CLASSES"
find src/main/java -name '*.java' > build/sources.txt
"$JAVAC" -encoding UTF-8 -d build/classes @build/sources.txt
echo "    $(wc -l < build/sources.txt) source files"

echo "==> Packaging jar"
"$JAR_TOOL" --create --file build/servebench.jar --main-class io.github.servebench.cli.Cli -C build/classes .
echo "    build/servebench.jar"

if [[ "${1:-}" == "test" ]]; then
  exit 0
fi

echo "==> Compiling and running self-tests"
mkdir -p "$TEST_CLASSES"
find src/test/java -name '*.java' > build/test-sources.txt
"$JAVAC" -encoding UTF-8 -cp build/classes -d build/test-classes @build/test-sources.txt
"$JAVA" "-Dfile.encoding=UTF-8" -cp "build/classes$CP_SEP$TEST_CLASSES" io.github.servebench.test.SelfTest

echo "==> Running harness self-check"
"$JAVA" "-Dfile.encoding=UTF-8" -jar build/servebench.jar harness

echo "==> Done"
echo "    Run: java -jar build/servebench.jar --help"
