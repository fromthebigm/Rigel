#!/usr/bin/env zsh
# Build a runtime-only Rigel release zip without source, tests, docs, portable
# state, duplicate resources, or dev-only JDK content. The dev JDK is untouched;
# pruning happens only in the temporary payload.
set -euo pipefail
ROOT="${0:A:h}"
TAG="${1:?usage: ./package.sh portable-YYYY.MM.DD.N}"
cd "$ROOT"
./build.sh >/tmp/rigel-package-build.log 2>&1
tail -3 /tmp/rigel-package-build.log
WORK="$(mktemp -d "${TMPDIR:-/tmp}/rigel-package.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
PAYLOAD="$WORK/Rigel"
mkdir -p "$PAYLOAD/Support" dist
for p in run.sh run-rigel.sh jdk lib build; do
  cp -R "$ROOT/$p" "$PAYLOAD/"
done
cp "$ROOT/Weather.icns" "$PAYLOAD/"
# Runtime reads lib/modules, bin/java, jspawnhelper and classpath resources;
# compiler modules, source archives, demos/docs and CDS archives are unused.
rm -rf "$PAYLOAD/jdk/Contents/Home/jmods" \
       "$PAYLOAD/jdk/Contents/Home/demo" \
       "$PAYLOAD/jdk/Contents/Home/sample" \
       "$PAYLOAD/jdk/Contents/Home/man" \
       "$PAYLOAD/jdk/Contents/Home/include" 2>/dev/null || true
rm -f "$PAYLOAD/jdk/Contents/Home/src.zip" \
      "$PAYLOAD/jdk/Contents/Home/lib/ct.sym" \
      "$PAYLOAD/jdk/Contents/Home/lib/server/classes"*.jsa(N) 2>/dev/null || true
# No stale jar, duplicate top-level resources, or unreferenced icon variants.
rm -f "$PAYLOAD/build/classes/chrome-icon.png" "$PAYLOAD/build/classes/rigel-icon.png"
printf '%s\n%s\n' "$TAG" "$(date +%F)" >"$PAYLOAD/version.txt"
find "$PAYLOAD" -name '.DS_Store' -delete
ZIP="$ROOT/dist/Rigel-portable-${TAG}.zip"
rm -f "$ZIP"
ditto -c -k --norsrc --noextattr --noqtn --noacl --keepParent "$PAYLOAD" "$ZIP"
./release-validate.sh "$ZIP" "$TAG" rigel
ls -lh "$ZIP"
