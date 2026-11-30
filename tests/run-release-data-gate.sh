#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/rigel-release-data-gate.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/Rigel/Support" "$TMP/Rigel/build/classes"
cp "$ROOT/run-rigel.sh" "$TMP/Rigel/"
printf 'class-placeholder' > "$TMP/Rigel/build/classes/RigelApp.class"
printf 'icon-placeholder' > "$TMP/Rigel/build/classes/weather-icon.png"
printf 'script-placeholder' > "$TMP/Rigel/build/classes/anchor-polyfill.js"
printf 'test\n2026-01-01\n' > "$TMP/Rigel/version.txt"
ZIP="$TMP/Rigel-portable-test.zip"
ditto -c -k --norsrc --noextattr --noqtn --noacl --keepParent "$TMP/Rigel" "$ZIP"
"$ROOT/release-validate.sh" "$ZIP" test rigel >/tmp/rigel-release-gate-positive.log 2>&1
mkdir -p "$TMP/Rigel/portable-data/profile"
printf 'must-not-ship' > "$TMP/Rigel/portable-data/profile/cookies.store"
rm -f "$ZIP"
ditto -c -k --norsrc --noextattr --noqtn --noacl --keepParent "$TMP/Rigel" "$ZIP"
if "$ROOT/release-validate.sh" "$ZIP" test rigel >/tmp/rigel-release-gate-negative.log 2>&1; then
  print -u2 "FAIL: release validator accepted portable user data"
  exit 1
fi
print "Release data gate passed: empty state accepted, portable user data rejected"
