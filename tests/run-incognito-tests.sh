#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/rigel-incognito-tests.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
"$ROOT/jdk/Contents/Home/bin/javac" -encoding UTF-8 \
  -cp "$ROOT/build/classes:$ROOT/lib/*" -d "$OUT" \
  "$ROOT/tests/java/ui/IncognitoDataStoreTest.java"
"$ROOT/jdk/Contents/Home/bin/java" -XstartOnFirstThread --enable-native-access=ALL-UNNAMED \
  -cp "$OUT:$ROOT/build/classes:$ROOT/lib/*" ui.IncognitoDataStoreTest
