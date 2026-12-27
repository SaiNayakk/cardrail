#!/bin/bash
# Benchmarks JVM + Spring Boot host startup for a cardrail host group (banks, rails, cell) against a real
# Postgres 18 container, pinned to 2 CPUs with the live JVM flags from preprod/Dockerfile.host and
# deploy/laptop/compose.yml. Runs 5 alternating rounds across:
#   - fat:       repackaged Spring Boot fat jar
#   - extracted: jarmode=tools extracted jar
#   - cds-demo:  extracted jar + AppCDS trained with the DB-free cds warmup
#   - cds-group: extracted jar + AppCDS trained by a real start of the group
#   - phone:     what deploy/phone/unpack.sh makes
#
#   preprod/bench/startup.sh banks
set -Eeuo pipefail
GROUP=${1:?usage: startup.sh <banks|rails|cell>}
cd "$(dirname "$0")/../.."

FAT_JAR="host/target/cardrail-host.jar"
[ -f "$FAT_JAR" ] || { echo "missing $FAT_JAR; build host first" >&2; exit 1; }

case "$GROUP" in
    banks)
        export XMX=96m
        PORTS="8205 8208"
        SERVICES="issuer closedloop"
        PG_PORT=15432
        ;;
    rails)
        export XMX=144m
        PORTS="8206 8204 8203 8202 8201 8207"
        SERVICES="trace network acquirer vault gateway demoshop"
        PG_PORT=15433
        ;;
    cell)
        export XMX=176m
        PORTS="8206 8205 8204 8208 8203 8202 8201 8207"
        SERVICES="trace issuer network closedloop acquirer vault gateway demoshop"
        PG_PORT=15434
        ;;
    *)
        echo "unknown group: $GROUP (expected banks, rails, or cell)" >&2
        exit 2
        ;;
esac

WORK=$(mktemp -d)
PG="cardrail-startup-bench-${GROUP}-$$"
BG_PID=""
cleanup() {
    if [ -n "$BG_PID" ] && kill -0 "$BG_PID" 2>/dev/null; then
        kill -KILL "$BG_PID" 2>/dev/null || true
    fi
    docker rm -f "$PG" >/dev/null 2>&1 || true
    rm -rf "$WORK"
}
trap cleanup EXIT
trap 'echo "failed at line $LINENO: $BASH_COMMAND" >&2' ERR

docker run -d --rm --name "$PG" -p "127.0.0.1:${PG_PORT}:5432" \
    -e POSTGRES_DB=cardrail -e POSTGRES_USER=cardrail -e POSTGRES_PASSWORD=bench \
    postgres:18-alpine >/dev/null

timeout 60 bash -c "until docker exec '$PG' pg_isready -q -h 127.0.0.1 -U cardrail -d cardrail; do sleep 0.5; done"

export CARDRAIL_CELL=b
export CARDRAIL_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail"
export CARDRAIL_DB_USER=cardrail
export CARDRAIL_DB_PASSWORD=bench
export CARDRAIL_DEMO=true
export CARDRAIL_INTERNAL_KEY="bench-only-internal-key-0123456789"
export DB_POOL_SIZE=2
export DB_POOL_MIN_IDLE=0
export DB_POOL_IDLE_TIMEOUT=10000
export TRACE_URL="http://127.0.0.1:8206"
export ISSUER_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=issuer"
export MERIDIAN_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=meridian"
export TRACE_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=trace"
export NETWORK_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=network"
export ACQUIRER_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=acquirer"
export VAULT_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=vault"
export GATEWAY_DB_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/cardrail?currentSchema=gateway"
export ISSUER_DB_PASSWORD=bench
export MERIDIAN_DB_PASSWORD=bench
export TRACE_DB_PASSWORD=bench
export NETWORK_DB_PASSWORD=bench
export ACQUIRER_DB_PASSWORD=bench
export VAULT_DB_PASSWORD=bench
export GATEWAY_DB_PASSWORD=bench
export ISSUER_PAN_KEY="cHJlcHJvZC1vbmx5LWlzc3Vlci1wYW4ta2V5LTAwMDE="
export ISSUER_HASH_KEY="cHJlcHJvZC1vbmx5LWlzc3Vlci1oYXNoLWtleS0wMDI="
export ISSUER_CVK="cHJlcHJvZC1vbmx5LWlzc3Vlci1jdmsta2V5LTAwMDM="
export MERIDIAN_KEY="cHJlcHJvZC1vbmx5LW1lcmlkaWFuLWtleS0wMDAwMDY="
export NETWORK_KEY="cHJlcHJvZC1vbmx5LW5ldHdvcmsta2V5LTAwMDAwMDU="
export VAULT_KEY="cHJlcHJvZC1vbmx5LXZhdWx0LWtleS0wMDAwMDAwMDQ="
export DEMOSHOP_SECRET_KEY="sk_test_preprodOnlyDemoShopSecretKey0001"
export DEMOSHOP_PUBLISHABLE_KEY="pk_test_preprodOnlyDemoShop01"
export DEMOSHOP_WEBHOOK_SECRET="whsec_preprodOnlyDemoShopWebhookSecret01"
export LOG_FORMAT=ecs

timeout 120 java -XX:+UseSerialGC -Xmx64m -jar "$FAT_JAR" migrate >/dev/null

EXT_DIR="$WORK/ext"
timeout 120 java -Djarmode=tools -jar "$FAT_JAR" extract --destination "$EXT_DIR"

DEMO_JSA="$WORK/demo.jsa"
timeout 120 taskset -c 0,1 java -XX:+UseSerialGC -Xms16m -Xmx96m \
    -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -XX:ActiveProcessorCount=2 \
    -XX:ArchiveClassesAtExit="$DEMO_JSA" -jar "$EXT_DIR/cardrail-host.jar" cds >/dev/null

GROUP_JSA="$WORK/group.jsa"
timeout 120 taskset -c 0,1 java -XX:+UseSerialGC -Xms16m -Xmx"$XMX" \
    -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -Xss512k \
    -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=32m \
    -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -XX:ActiveProcessorCount=2 \
    -Dcardrail.exit-after-start=true -XX:ArchiveClassesAtExit="$GROUP_JSA" \
    -jar "$EXT_DIR/cardrail-host.jar" "$GROUP" >/dev/null

[ -s "$DEMO_JSA" ] && [ -s "$GROUP_JSA" ]

# What a release does on the phone, with its own script, and proof that the JVM really uses the archive
cp deploy/phone/unpack.sh "$WORK/"
cp "$FAT_JAR" "$WORK/cardrail-host.jar.new"
APP="$WORK/$(cd "$WORK" && sh unpack.sh cardrail-host.jar.new 2>/dev/null)"
timeout 120 java -XX:+UseSerialGC -XX:SharedArchiveFile="$APP/cardrail.jsa" -Xlog:class+load=info:file="$WORK/load.log" \
    -jar "$APP/cardrail-host.jar" cds >/dev/null
archived=$(grep -c 'shared objects file (top)' "$WORK/load.log" || true)
[ "$archived" -gt 1000 ] || { echo "the phone's class archive isn't used: $archived classes came from it" >&2; exit 1; }

VARIANTS="fat extracted cds-demo cds-group phone"
declare -A WALL_MS HOST_MS PEAK_MB CTX_MS

run_one() {
    local variant=$1 round=$2
    local jar="$EXT_DIR/cardrail-host.jar"
    local cds_args=()
    case "$variant" in
        fat)       jar="$FAT_JAR" ;;
        extracted) ;;
        cds-demo)  cds_args=("-XX:SharedArchiveFile=$DEMO_JSA") ;;
        cds-group) cds_args=("-XX:SharedArchiveFile=$GROUP_JSA") ;;
        phone)     jar="$APP/cardrail-host.jar"; cds_args=("-XX:SharedArchiveFile=$APP/cardrail.jsa") ;;
    esac

    local log="$WORK/${variant}_${round}.log"
    local t0 t1 wall peak_kb peak_mb
    t0=$(date +%s%N)
    taskset -c 0,1 java -XX:+UseSerialGC -Xms16m -Xmx"$XMX" \
        -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -Xss512k \
        -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=32m \
        -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -XX:ActiveProcessorCount=2 \
        ${cds_args[@]+"${cds_args[@]}"} -jar "$jar" "$GROUP" >"$log" 2>&1 &
    BG_PID=$!

    local pending="$PORTS"
    local deadline=$(( $(date +%s) + 60 ))
    while [ -n "$pending" ]; do
        if ! kill -0 "$BG_PID" 2>/dev/null; then
            echo "host exited early in $variant round $round:" >&2
            tail -n 40 "$log" >&2
            exit 1
        fi
        if [ "$(date +%s)" -ge "$deadline" ]; then
            echo "timed out waiting for ports [$pending] in $variant round $round:" >&2
            tail -n 40 "$log" >&2
            exit 1
        fi
        local next_pending=""
        for p in $pending; do
            if ! curl -fs -m 1 "http://127.0.0.1:${p}/actuator/health/readiness" 2>/dev/null | grep -q '"UP"'; then
                next_pending="${next_pending}${next_pending:+ }${p}"
            fi
        done
        pending="$next_pending"
        [ -n "$pending" ] && sleep 0.05
    done
    t1=$(date +%s%N)
    wall=$(( (t1 - t0) / 1000000 ))
    peak_kb=$(awk '/^VmHWM:/ {print $2}' "/proc/${BG_PID}/status" 2>/dev/null || awk '/^VmRSS:/ {print $2}' "/proc/${BG_PID}/status")
    peak_mb=$(awk "BEGIN {printf \"%.1f\", ${peak_kb:-0} / 1024}")

    kill -TERM "$BG_PID" 2>/dev/null || true
    for _ in $(seq 1 100); do
        kill -0 "$BG_PID" 2>/dev/null || break
        sleep 0.05
    done
    if kill -0 "$BG_PID" 2>/dev/null; then
        kill -KILL "$BG_PID" 2>/dev/null || true
    fi
    wait "$BG_PID" 2>/dev/null || true
    BG_PID=""

    local host_ms
    host_ms=$(sed -n 's/.*services in one JVM (\([0-9]*\) ms).*/\1/p' "$log" | tail -n1)
    WALL_MS[$variant]+="$wall "
    HOST_MS[$variant]+="${host_ms:-$wall} "
    PEAK_MB[$variant]+="$peak_mb "
    for svc in $SERVICES; do
        local cms
        cms=$(sed -n "s/.*Started ${svc} context in \([0-9]*\) ms.*/\1/p" "$log" | tail -n1)
        CTX_MS[$variant,$svc]+="${cms:-0} "
    done
}

for round in 1 2 3 4 5; do
    for variant in $VARIANTS; do
        run_one "$variant" "$round"
    done
done

stat_int() { tr ' ' '\n' <<<"$1" | grep . | sort -n | awk '{v[NR]=$1} END {printf "%s %s %s", v[3], v[1], v[NR]}'; }
stat_flt() { tr ' ' '\n' <<<"$1" | grep . | sort -g | awk '{v[NR]=$1} END {printf "%s %s %s", v[3], v[1], v[NR]}'; }

read -r base_med _ _ <<<"$(stat_int "${WALL_MS[fat]}")"
read -r base_rss _ _ <<<"$(stat_flt "${PEAK_MB[fat]}")"

echo "### Host startup: \`$GROUP\` (\`XMX=$XMX\`, 2 CPUs, Postgres 18, 5 alternating rounds)"
echo ""
echo "Archive sizes: \`demo.jsa\` $(du -h "$DEMO_JSA" | awk '{print $1}'), \`group.jsa\` $(du -h "$GROUP_JSA" | awk '{print $1}')"
echo ""
echo "| Variant | Ready ms: median (min to max) | Host ms: median | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |"
echo "|---|---|---|---|---|---|---|"
for variant in $VARIANTS; do
    read -r wm wl wh <<<"$(stat_int "${WALL_MS[$variant]}")"
    read -r hm _ _ <<<"$(stat_int "${HOST_MS[$variant]}")"
    read -r rm rl rh <<<"$(stat_flt "${PEAK_MB[$variant]}")"
    saved=$((base_med - wm))
    factor=$(awk "BEGIN {printf \"%.2fx\", $base_med / $wm}")
    rss_delta=$(awk "BEGIN {printf \"%+.1f MB\", $rm - $base_rss}")
    echo "| $variant | $wm ($wl to $wh) | $hm | ${saved} ms | $factor | $rm ($rl to $rh) | $rss_delta |"
done

echo ""
echo "#### Per-context median ms (\`$GROUP\`)"
echo ""
header="| Context |"
sep="|---|"
for variant in $VARIANTS; do header+=" $variant |"; sep+="---|"; done
echo "$header"
echo "$sep"
for svc in $SERVICES; do
    row="| $svc |"
    for variant in $VARIANTS; do
        read -r cm _ _ <<<"$(stat_int "${CTX_MS[$variant,$svc]}")"
        row+=" ${cm} ms |"
    done
    echo "$row"
done
