#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/rigel-cursor-test.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
"$ROOT/jdk/Contents/Home/bin/javac" -encoding UTF-8 \
  -cp "$ROOT/build/classes:$ROOT/lib/*" -d "$OUT" \
  "$ROOT/tests/java/ui/CursorInteractionTest.java"
RIGEL_WK_LIFECYCLE_TEST=1 "$ROOT/jdk/Contents/Home/bin/java" -XstartOnFirstThread --enable-native-access=ALL-UNNAMED \
  -cp "$OUT:$ROOT/build/classes:$ROOT/lib/*" ui.CursorInteractionTest
