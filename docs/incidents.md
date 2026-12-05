# Incidents

Blameless write-ups: what happened, why, and what changed so it can't happen the same way again.

## 2026-11-02 to 2026-12-05: the first request after a takeover sometimes hung

**Impact.** CELL-02, the pre-prod test where the laptop takes the phone's banks over, failed three times in CI
(2026-11-02, 2026-11-28, 2026-12-05) and passed in other runs of the same code. The failure was always the same: the first
request after the takeover, a cardholder signing in through the public edge, got no answer in 20 s
(`HttpTimeoutException`), and CELL-03 then failed because it had no card to hand back. Only pre-prod saw it, but a
live takeover goes through the same edge, so live customers could have seen it too: the first requests after a
takeover would hang for up to a minute, then fail.

**Cause.** The edge (nginx) finds the hosts by name through Docker's DNS and kept each answer for 10 s
(`resolver ... valid=10s`). When the laptop takes over, the standby starts and answers under the same names at a new
address, but the edge went on sending to the address of the stopped container until its cached answer expired. A
connection to that address was never refused: it just waited, for nginx's default connect timeout of 60 s, which is
longer than the test's 20 s, so the test gave up first (nginx logged `499`, client closed).

What made it intermittent was timing. In the passing runs, 11 to 17 s passed between the last request before the
takeover and the first one after it, so the cached answer had already expired. In the failing run it was about 8 s.
The evidence: the edge's `499`, the standby up and healthy, and its database idle, so the request
never reached it. It didn't reproduce on Docker Desktop, which tends to give the standby the address the stopped
container just freed.

**What changed.** The edge now keeps a name's address for 1 s (`valid=1s`) and gives up on a host that doesn't
accept the connection after 3 s (`proxy_connect_timeout 3s`), so a dead host is a `502` in seconds, not a hang for a
minute ([`default.conf.template`](https://github.com/SaiNayakk/cardrail/blob/main/web/nginx/default.conf.template)).
CI's two-cells job passed with the change. The live cells get it with the next tagged release.

**Lesson.** A failover is only as fast as the slowest cache of where things are. Look for every place that caches an
address (DNS in a proxy, a JVM, a connection pool) when the thing it points to can move.

## 2026-11: the performance tests' results were never kept

**Impact.** PERF-01 to PERF-04 ran in every pre-prod job, but their summaries were never saved with the job's
evidence, so [testing](testing.md#performance) had no recorded results from CI. The tests themselves still passed or
failed correctly.

**Cause.** The k6 image runs as its own user (uid 12345). The output folder was created by the CI runner's user, so
k6 had no right to write its summary there and logged `permission denied`, which doesn't fail the run. It only shows on
a Linux runner, where the folder belongs to the runner's user.

**What changed.** CI makes the output folder writable by everyone before k6 runs. All four summaries are now part of
the `preprod-evidence` artifact, and the numbers are recorded in [testing](testing.md#performance).
