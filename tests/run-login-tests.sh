#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/rigel-login-tests.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
"$ROOT/jdk/Contents/Home/bin/javac" -encoding UTF-8 \
  -cp "$ROOT/build/classes:$ROOT/lib/*" -d "$OUT" \
  "$ROOT/tests/java/ui/wk/CookiePersistenceTest.java" \
  "$ROOT/tests/java/ui/TikTokLoginSmoke.java"
for test in ui.wk.CookiePersistenceTest ui.TikTokLoginSmoke; do
  RIGEL_WK_LIFECYCLE_TEST=1 "$ROOT/jdk/Contents/Home/bin/java" -XstartOnFirstThread --enable-native-access=ALL-UNNAMED \
    -cp "$OUT:$ROOT/build/classes:$ROOT/lib/*" "$test"
done
