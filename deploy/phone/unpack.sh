#!/bin/sh
# Unpacks a release's jar, with an archive of its loaded classes, so the phone's cell starts faster
# (docs/perf-notes.md). release.sh runs it on the phone, before the release is switched in: the archive only fits
# the JVM that wrote it, and only where it was written, so each jar gets a directory of its own that never moves.
#
#   sh unpack.sh cardrail-host.jar.new      makes app-<the jar's hash>/ next to this script, and prints its name
#
# Without the archive the unpacked jar still runs; without either, start.sh runs the jar itself.
set -eu
HERE="$(cd "$(dirname "$0")" && pwd)"      # absolute: the JVM archives no classes from a relative path
NAME="app-$(sha256sum "$1" | cut -c1-16)"
OUT="$HERE/$NAME"
echo "$NAME"
[ -f "$OUT/ready" ] && exit 0
rm -rf "$OUT" "$OUT.src"
trap 'rm -rf "$OUT.src"' EXIT
mkdir "$OUT.src"
cp "$1" "$OUT.src/cardrail-host.jar"       # the unpacker only takes a name ending in .jar
timeout 120 nice -n 10 java -Djarmode=tools -jar "$OUT.src/cardrail-host.jar" extract --destination "$OUT" >&2
timeout 120 nice -n 10 java -XX:+UseSerialGC -Xms16m -Xmx96m -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 \
    -XX:ActiveProcessorCount=2 -XX:ArchiveClassesAtExit="$OUT/cardrail.jsa" -jar "$OUT/cardrail-host.jar" cds >&2 \
    || rm -f "$OUT/cardrail.jsa"
[ -f "$OUT/cardrail.jsa" ] || echo "no class archive: the cell starts from the unpacked jar" >&2
touch "$OUT/ready"
