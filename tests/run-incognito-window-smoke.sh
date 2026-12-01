#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/rigel-incognito-window.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/app/Support" "$TMP/home"
cp "$ROOT/run.sh" "$ROOT/run-rigel.sh" "$TMP/app/"
for p in jdk lib build resources; do ln -s "$ROOT/$p" "$TMP/app/$p"; done
cp "$ROOT/Weather.icns" "$TMP/app/"
HOME="$TMP/home" RIGEL_INCOGNITO_SMOKE=1 timeout 35 /bin/zsh "$TMP/app/run.sh" >"$TMP/run.log" 2>&1
RC=$?
tail -12 "$TMP/run.log"
[[ $RC -eq 0 ]] || { print -u2 "FAIL: incognito window smoke exited $RC"; exit 1; }
[[ ! -e "$TMP/app/portable-data/profile/history.tsv" ]] || ! grep -q 'private.example' "$TMP/app/portable-data/profile/history.tsv" || {
  print -u2 "FAIL: incognito URL entered history"; exit 1; }
[[ ! -e "$TMP/app/portable-data/profile/settings.properties" ]] || ! grep -q 'private.example' "$TMP/app/portable-data/profile/settings.properties" || {
  print -u2 "FAIL: incognito URL entered session restore"; exit 1; }
print "Incognito window smoke passed: no history or session-restore entry"
