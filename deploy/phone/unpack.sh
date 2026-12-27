#!/bin/sh
# Unpacks a release's jar next to itself, with an archive of its loaded classes, so the phone's cell starts faster
# (docs/perf-notes.md). release.sh runs it on the phone, before the release is switched in: the archive only fits
# the JVM that wrote it.
#
#   sh unpack.sh cardrail-host.jar.new app.new
#
# Without the archive the unpacked jar still runs; without either, start.sh runs the jar itself.
set -eu
JAR=$1
mkdir -p "$(dirname "$2")"
OUT="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"     # absolute: the JVM archives no classes from a relative path
rm -rf "$OUT" "$OUT.src"
trap 'rm -rf "$OUT.src"' EXIT
mkdir "$OUT.src"
cp "$JAR" "$OUT.src/cardrail-host.jar"                     # the unpacker only takes a name ending in .jar
timeout 120 nice -n 10 java -Djarmode=tools -jar "$OUT.src/cardrail-host.jar" extract --destination "$OUT" \
    || { rm -rf "$OUT"; echo "could not unpack the jar: the cell starts from the jar itself"; exit 0; }
timeout 120 nice -n 10 java -XX:+UseSerialGC -Xms16m -Xmx96m -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 \
    -XX:ActiveProcessorCount=2 -XX:ArchiveClassesAtExit="$OUT/cardrail.jsa" -jar "$OUT/cardrail-host.jar" cds \
    || rm -f "$OUT/cardrail.jsa"
[ -f "$OUT/cardrail.jsa" ] || echo "no class archive: the cell starts from the unpacked jar"
sha256sum "$JAR" | cut -d' ' -f1 > "$OUT/jar.sha256"
