#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/rigel-multi-window.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/app/Support" "$TMP/home"
cp "$ROOT/run.sh" "$ROOT/run-rigel.sh" "$TMP/app/"
for p in jdk lib build resources; do ln -s "$ROOT/$p" "$TMP/app/$p"; done
cp "$ROOT"/{Rigel.icns,Weather.icns,weather-light.png,weather-dark.png} "$TMP/app/"
HOME="$TMP/home" RIGEL_MULTI_WINDOW_SMOKE=1 timeout 35 /bin/zsh "$TMP/app/run.sh" >"$TMP/run.log" 2>&1
RC=$?
tail -14 "$TMP/run.log"
[[ $RC -eq 0 ]] || { print -u2 "FAIL: multi-window app exited $RC"; exit 1; }
SESSION="$TMP/app/portable-data/profile/settings.properties"
[[ -f "$SESSION" ]] || { print -u2 "FAIL: no session settings written"; exit 1; }
python3 - "$SESSION" <<'PY'
import sys
text=open(sys.argv[1]).read()
if 'about' not in text or 'rigel://home' in text:
    raise SystemExit('FAIL: saved session did not belong to the remaining second window')
if 'session.pinned.indexes=0' not in text:
    raise SystemExit('FAIL: pinned tab metadata was not saved at quit')
print('Multi-window session smoke passed: remaining window + pinned metadata saved at quit')
PY
