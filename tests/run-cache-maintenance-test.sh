#!/usr/bin/env zsh
set -euo pipefail
ROOT="${0:A:h:h}"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/rigel-cache-maintenance.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/app/Support" "$TMP/home"
cp "$ROOT/run.sh" "$ROOT/run-rigel.sh" "$TMP/app/"
for p in jdk lib build resources; do ln -s "$ROOT/$p" "$TMP/app/$p"; done
cp "$ROOT/Weather.icns" "$TMP/app/"
CACHE="$TMP/app/portable-data/Library/Caches/com.azul.zulu.java/WebKit"
mkdir -p "$CACHE/NetworkCache" "$CACHE/AlternativeServices" "$CACHE/HSTS" \
  "$TMP/app/portable-data/Library/WebKit/com.azul.zulu.java/WebsiteData/IndexedDB" \
  "$TMP/app/portable-data/Library/HTTPStorages"
printf old > "$CACHE/NetworkCache/old.cache"
printf recent > "$CACHE/NetworkCache/recent.cache"
touch -t 202001010000 "$CACHE/NetworkCache/old.cache"
dd if=/dev/urandom of="$CACHE/AlternativeServices/large.cache" bs=1048576 count=260 2>/dev/null
printf login > "$TMP/app/portable-data/Library/HTTPStorages/cookies.store"
printf site > "$TMP/app/portable-data/Library/WebKit/com.azul.zulu.java/WebsiteData/IndexedDB/user.data"
printf hsts > "$CACHE/HSTS/security.data"
set +e
HOME="$TMP/home" RIGEL_QUIT_AFTER_MS=100 timeout 35 /bin/zsh "$TMP/app/run.sh" >"$TMP/run.log" 2>&1
RC=$?
set -e
tail -20 "$TMP/run.log"
[[ $RC -eq 0 ]] || { print -u2 "FAIL: app exited $RC during cache maintenance"; exit 1; }
[[ ! -e "$CACHE/NetworkCache/old.cache" ]] || { print -u2 "FAIL: aged cache survived"; exit 1; }
[[ -f "$CACHE/NetworkCache/recent.cache" ]] || { print -u2 "FAIL: recent cache deleted"; exit 1; }
[[ ! -e "$CACHE/AlternativeServices/large.cache" ]] || { print -u2 "FAIL: over-cap cache survived"; exit 1; }
[[ -f "$TMP/app/portable-data/Library/HTTPStorages/cookies.store" ]] || { print -u2 "FAIL: cookies deleted"; exit 1; }
[[ -f "$TMP/app/portable-data/Library/WebKit/com.azul.zulu.java/WebsiteData/IndexedDB/user.data" ]] || { print -u2 "FAIL: WebsiteData deleted"; exit 1; }
[[ -f "$CACHE/HSTS/security.data" ]] || { print -u2 "FAIL: HSTS state deleted"; exit 1; }
print "Cache maintenance passed: aged/oversize caches pruned, login/WebsiteData/HSTS/recent cache preserved"
