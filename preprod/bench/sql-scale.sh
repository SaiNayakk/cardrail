#!/bin/bash
# How clearing, settlement and payout queries slow down as history grows: each one before and after its fix, on the
# schema the real migrations build. "old" stops before the index migrations, "new" has them all. Runs alternate old
# and new, 5 rounds of 1 s each, on Postgres 18 in a container of its own.
#
#   preprod/bench/sql-scale.sh 100000      (rows of history)
set -Eeuo pipefail
N=${1:?usage: sql-scale.sh <rows of history>}
cd "$(dirname "$0")/../.."
C=cardrail-sql-bench-$$
docker run -d --rm --name "$C" -e POSTGRES_PASSWORD=bench postgres:18-alpine >/dev/null
trap 'docker rm -f "$C" >/dev/null' EXIT
trap 'echo "failed at line $LINENO: $BASH_COMMAND" >&2' ERR
until docker exec "$C" pg_isready -q -h 127.0.0.1 -U postgres; do sleep 1; done
sql() { docker exec -i "$C" psql -q -U postgres -v ON_ERROR_STOP=1 -v n="$N" "$@"; }

for side in old new; do
    for m in network acquirer closedloop; do
        {
            echo "create schema ${m}_$side; set search_path = ${m}_$side;"
            for f in $(ls $m/src/main/resources/db/$m/V*.sql | sort -V); do
                [ "$side" = old ] && case "$f" in *V5__settlement_indexes*|*V6__payout_index*|*V3__payout_index*) continue ;; esac
                cat "$f"
            done
        } | sql >/dev/null
    done
    # the last 1000 records are the file being cleared now; everything before is settled and paid out
    sql <<SQL
set search_path = network_$side;
insert into clearing_files (file_id, direction, member_id, business_date, content, records, total_cents)
  select 'f' || g, 'IN', '400101', current_date, '', 1000, 0 from generate_series(1, :n / 1000) g;
insert into clearing_records (in_file_seq, out_file_seq, type, acquirer_id, issuer_id, rrn, amount_cents, currency,
                              billing_amount_cents, status, settlement_id, billing_settlement_id)
  select (g - 1) / 1000 + 1, case when g <= :n - 1000 then (g - 1) / 1000 + 1 end,
         case when g % 7 = 0 then 'CREDIT' else 'SALE' end, '400101', '286001', lpad(g::text, 12, '0'), 500, '840', 500,
         'ROUTED', case when g <= :n - 1000 then 'stl_' || (g - 1) / 1000 end, case when g <= :n - 1000 then 'stl_' || (g - 1) / 1000 end
  from generate_series(1, :n) g;
insert into journals (id, key, description) select ('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid, 'k' || g, 'sale' from generate_series(1, :n) g;
insert into postings (journal_id, account, cents)
  select ('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid, a, c from generate_series(1, :n) g,
         (values ('member:400101', -470), ('member:286001', 472), ('income:scheme-fees', -2)) v (a, c);
set search_path = acquirer_$side;
insert into merchants (id, mid, name, mcc, city) select ('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid, 'M' || g, 'm', '5999', 'x' from generate_series(1, 20) g;
insert into authorisations (id, merchant_id, tid, rrn, stan, transmitted, bin, last4, amount_cents, currency, status,
                            captured_cents, presented_cents, mdr_cents, presented_file, settlement_id, payout_id)
  select ('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid, ('00000000-0000-0000-0000-' || lpad((g % 20 + 1)::text, 12, '0'))::uuid,
         'T', lpad(g::text, 12, '0'), '1', '1', '286001', '1111', 500, '840', 'CAPTURED', 500, 500, 13, 'f',
         's', case when g <= :n - 1000 then 'p' end from generate_series(1, :n) g;
set search_path = closedloop_$side;
insert into merchants (id, acquirer_id, mid, name) select ('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid, '400101', 'M' || g, 'm' from generate_series(100, 119) g;
insert into authorisations (id, merchant_id, acquirer_id, rrn, amount_cents, response_code, status, submitted_cents, payout_id)
  select ('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid, ('00000000-0000-0000-0000-' || lpad((g % 20 + 100)::text, 12, '0'))::uuid,
         '400101', lpad(g::text, 12, '0'), 500, '00', 'SUBMITTED', 500, case when g <= :n - 1000 then 'p' end from generate_series(1, :n) g;
SQL
done
sql -c "vacuum analyze" >/dev/null

# The clearing change is to the statement, not the schema: it must pick exactly the same rows.
diff_rows=$(sql -At <<SQL
set search_path = network_old;
select count(*) from clearing_records f where in_file_seq = :n / 1000 and
  (select array_agg(id) from clearing_records c where c.in_file_seq = f.in_file_seq and c.rrn = f.rrn and c.type = f.type and c.status = 'ROUTED')
  is distinct from
  (select array_agg(id) from clearing_records c where c.type = f.type and c.acquirer_id = f.acquirer_id and c.rrn = f.rrn and c.status = 'ROUTED' and c.in_file_seq = f.in_file_seq);
SQL
)
[ "$diff_rows" = 0 ] || { echo "the new clearing statement picks other rows ($diff_rows)"; exit 1; }

R="\\set g random($N - 999, $N)"
put() { docker exec -i "$C" sh -c "cat > /tmp/$1.sql"; }
for side in old new; do
    if [ $side = old ]; then where="in_file_seq = $N / 1000 and rrn = lpad((:g)::text, 12, '0') and type = 'SALE' and status = 'ROUTED'"
    else where="type = 'SALE' and acquirer_id = '400101' and rrn = lpad((:g)::text, 12, '0') and status = 'ROUTED' and in_file_seq = $N / 1000"; fi
    printf '%s\n' "$R" "update network_$side.clearing_records set out_file_seq = 1 where $where;" | put route-record_$side
    echo "select type, rrn, amount_cents from network_$side.clearing_records where billing_settlement_id = 'stl_3' and ((acquirer_id = '286001' and currency = '840') or issuer_id = '286001') order by id;" | put settlement-report_$side
    echo "select count(*)::int from network_$side.clearing_records where billing_settlement_id = 'stl_3' and ((acquirer_id = '286001' and currency = '840') or issuer_id = '286001');" | put settlement-count_$side
    A=acquirer_$side.authorisations
    S="where merchant_id = m.id and settlement_id is not null and payout_id is null and kind ="
    echo "select m.id, coalesce((select sum(presented_cents) from $A $S 'PURCHASE'), 0), coalesce((select sum(presented_cents) from $A $S 'REFUND'), 0), coalesce((select sum(mdr_cents) from $A $S 'PURCHASE'), 0) from acquirer_$side.merchants m;" | put payout-check_$side
    printf '%s\n' "$R" "update $A set settlement_id = 's' where rrn = lpad((:g)::text, 12, '0');" | put write-cost-acquirer_$side
    echo "select m.id, sum(a.submitted_cents) from closedloop_$side.merchants m join closedloop_$side.authorisations a on a.merchant_id = m.id where a.status = 'SUBMITTED' and a.payout_id is null group by m.id;" | put meridian-payout-check_$side
    echo "select account, sum(cents) from network_$side.postings where account like 'member:%' group by account;" | put ledger-balances_$side
done

QUERIES="route-record settlement-report settlement-count payout-check meridian-payout-check write-cost-acquirer ledger-balances"
one() { docker exec -e PGOPTIONS='-c synchronous_commit=off' "$C" pgbench -n -M prepared -T 1 -U postgres -d postgres -f "/tmp/$1.sql" | awk '/latency average/ {print $4}'; }
declare -A T
for round in 1 2 3 4 5; do
    for q in $QUERIES; do for side in old new; do T[$q,$side]+="$(one "${q}_$side") "; done; done
done
stat() { tr ' ' '\n' <<<"$1" | grep . | sort -g | awk '{v[NR]=$1} END {printf "%s %s %s", v[3], v[1], v[NR]}'; }
echo "| Query, $N rows of history | Old ms: median (min to max) | New ms: median (min to max) | Factor |"
echo "|---|---|---|---|"
for q in $QUERIES; do
    read -r om ol oh <<<"$(stat "${T[$q,old]}")"; read -r nm nl nh <<<"$(stat "${T[$q,new]}")"
    echo "| $q | $om ($ol to $oh) | $nm ($nl to $nh) | $(awk "BEGIN {printf \"%.1fx\", $om / $nm}") |"
done
echo
echo "Plans for route-record:"
sql -c "explain (analyze, buffers) select 1 from network_old.clearing_records where in_file_seq = $N / 1000 and rrn = lpad(($N - 5)::text, 12, '0') and type = 'SALE' and status = 'ROUTED'" \
    -c "explain (analyze, buffers) select 1 from network_new.clearing_records where type = 'SALE' and acquirer_id = '400101' and rrn = lpad(($N - 5)::text, 12, '0') and status = 'ROUTED' and in_file_seq = $N / 1000"
