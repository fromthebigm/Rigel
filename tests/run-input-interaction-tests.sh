#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/rigel-input-tests.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
"$ROOT/jdk/Contents/Home/bin/javac" -encoding UTF-8 \
  -cp "$ROOT/build/classes:$ROOT/lib/*" -d "$OUT" \
  "$ROOT/tests/java/ui/TabReorderModelTest.java" \
  "$ROOT/tests/java/ui/AddressInputTest.java" \
  "$ROOT/tests/java/ui/SessionRestoreTest.java" \
  "$ROOT/tests/java/ui/NativeEditingInteractionTest.java" \
  "$ROOT/tests/java/ui/WindowChromeInteractionTest.java"
"$ROOT/jdk/Contents/Home/bin/javac" -encoding UTF-8 -cp "$ROOT/build/classes" -d "$OUT" \
  "$ROOT/tests/java/ui/wk/DownloadSafetyTest.java"
"$ROOT/jdk/Contents/Home/bin/java" -cp "$OUT:$ROOT/build/classes" ui.wk.DownloadSafetyTest
"$ROOT/jdk/Contents/Home/bin/java" -cp "$OUT:$ROOT/build/classes" ui.SessionRestoreTest
for test in ui.TabReorderModelTest ui.AddressInputTest ui.WindowChromeInteractionTest ui.NativeEditingInteractionTest; do
  RIGEL_WK_LIFECYCLE_TEST=1 "$ROOT/jdk/Contents/Home/bin/java" -XstartOnFirstThread --enable-native-access=ALL-UNNAMED \
    -cp "$OUT:$ROOT/build/classes:$ROOT/lib/*" "$test"
done
