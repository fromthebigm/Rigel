#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/rigel-permissions-test.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/root"
"$ROOT/jdk/Contents/Home/bin/javac" -encoding UTF-8 \
  -cp "$ROOT/build/classes:$ROOT/lib/*" -d "$OUT" \
  "$ROOT/tests/java/config/SitePermissionsTest.java" \
  "$ROOT/tests/java/ui/wk/PermissionDecisionTest.java"
"$ROOT/jdk/Contents/Home/bin/java" -Drigel.root="$OUT/root" \
  -cp "$OUT:$ROOT/build/classes:$ROOT/lib/*" config.SitePermissionsTest
"$ROOT/jdk/Contents/Home/bin/java" -XstartOnFirstThread --enable-native-access=ALL-UNNAMED \
  -Drigel.root="$OUT/root" -cp "$OUT:$ROOT/build/classes:$ROOT/lib/*" ui.wk.PermissionDecisionTest
