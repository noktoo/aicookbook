#!/usr/bin/env bash
# google-java-format (AOSP style, 4 spaces) for all Java sources. Usage: scripts/format.sh [--check]
set -euo pipefail
VERSION=1.28.0
JAR="${TMPDIR:-/tmp}/google-java-format-$VERSION.jar"
[ -f "$JAR" ] || curl -sSLo "$JAR" "https://github.com/google/google-java-format/releases/download/v$VERSION/google-java-format-$VERSION-all-deps.jar"
cd "$(dirname "$0")/.."
MODE=(--replace)
[ "${1:-}" = "--check" ] && MODE=(--dry-run --set-exit-if-changed)
EXPORTS=()
for pkg in api code file parser tree util; do EXPORTS+=("--add-exports=jdk.compiler/com.sun.tools.javac.$pkg=ALL-UNNAMED"); done
format() { find src -name '*.java' -print0 | xargs -0 java "${EXPORTS[@]}" -jar "$JAR" --aosp "$@"; }
if [ "${1:-}" = "--check" ]; then
  format "${MODE[@]}"
else
  format "${MODE[@]}"
  format "${MODE[@]}" # a second pass: long string literals can need it to reach a stable result
fi
