# Performance notes

Measurements from the GitHub Actions `Startup benchmark` workflow (`preprod/bench/startup.sh`, `ubuntu-latest`, pinned to 2 CPUs with `taskset -c 0,1` and `-XX:ActiveProcessorCount=2`, Postgres 18, 5 alternating rounds per group) and CI `preprod` / `two-cells` runs.

## Host startup

Live JVM flags (`-XX:+UseSerialGC -Xms16m -Xmx${XMX} -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -Xss512k -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1`):

- `fat`: repackaged `cardrail-host.jar` (28.7 MB)
- `extracted`: `java -Djarmode=tools -jar cardrail-host.jar extract`
- `cds-demo`: extracted jar + AppCDS archive (`44 MB`) trained by `java -jar cardrail-host.jar cds` (`DemoShopApplication` with `spring.context.exit=onRefresh`, no database)
- `cds-group`: extracted jar + AppCDS archive (`54–59 MB`) trained by a real start of the group against Postgres

### `banks` (`XMX=96m`, 2 contexts)

| Variant | Ready ms: median (min to max) | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |
|---|---:|---:|---:|---:|---:|
| `fat` | 5,447 (5,351–5,459) | 0 ms | 1.00x | 166.4 (165.3–166.5) | +0.0 MB |
| `extracted` | 4,241 (4,152–4,371) | 1,206 ms | 1.28x | 165.5 (164.5–166.8) | -0.9 MB |
| `cds-demo` | 3,444 (3,413–3,563) | 2,003 ms | 1.58x | 157.7 (157.5–159.2) | -8.7 MB |
| `cds-group` | 3,221 (3,199–3,341) | 2,226 ms | 1.69x | 157.7 (157.7–157.9) | -8.7 MB |

Per-context medians: `issuer` 4,182 → 3,338 → 2,517 → 2,275 ms; `closedloop` 886 → 685 → 749 → 777 ms.

### `rails` (`XMX=144m`, 6 contexts)

| Variant | Ready ms: median (min to max) | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |
|---|---:|---:|---:|---:|---:|
| `fat` | 7,487 (7,412–7,627) | 0 ms | 1.00x | 199.2 (197.4–199.5) | +0.0 MB |
| `extracted` | 5,917 (5,870–6,034) | 1,570 ms | 1.27x | 198.4 (198.3–198.4) | -0.8 MB |
| `cds-demo` | 5,166 (5,112–5,210) | 2,321 ms | 1.45x | 189.5 (189.2–189.8) | -9.7 MB |
| `cds-group` | 4,913 (4,900–4,988) | 2,574 ms | 1.52x | 189.2 (189.0–189.3) | -10.0 MB |

Per-context medians: `trace` 3,414 → 2,697 → 1,997 → 1,808 ms; `network` 1,146 → 934 → 938 → 901 ms; `acquirer` 740 → 616 → 605 → 600 ms; `vault` 649 → 542 → 545 → 545 ms; `gateway` 686 → 567 → 569 → 560 ms; `demoshop` 452 → 357 → 352 → 350 ms.

### `cell` (`XMX=176m`, 8 contexts)

| Variant | Ready ms: median (min to max) | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |
|---|---:|---:|---:|---:|---:|
| `fat` | 7,644 (7,412–8,149) | 0 ms | 1.00x | 214.3 (212.4–219.3) | +0.0 MB |
| `extracted` | 6,217 (6,173–6,260) | 1,427 ms | 1.23x | 214.4 (214.1–216.6) | +0.1 MB |
| `cds-demo` | 5,533 (5,321–5,685) | 2,111 ms | 1.38x | 207.4 (204.9–207.9) | -6.9 MB |
| `cds-group` | 5,319 (5,177–5,539) | 2,325 ms | 1.44x | 207.3 (206.1–207.8) | -7.0 MB |

Per-context medians: `trace` 2,944 → 2,483 → 1,794 → 1,572 ms; `issuer` 1,060 → 887 → 806 → 773 ms; `network` 679 → 557 → 539 → 539 ms; `closedloop` 573 → 469 → 483 → 494 ms; `acquirer` 598 → 504 → 488 → 481 ms; `vault` 564 → 493 → 484 → 492 ms; `gateway` 576 → 501 → 510 → 509 ms; `demoshop` 384 → 195 → 190 → 303 ms.

### Container memory in CI (`main` vs `perf/startup`)

| Container | `main` | `perf/startup` (`cds-demo`) | Delta |
|---|---:|---:|---:|
| `preprod-issuing` | 147.7 MiB | 134.8 MiB | -12.9 MiB |
| `preprod-network` | 173.0 MiB | 160.2 MiB | -12.8 MiB |
| `preprod-acquiring` | 189.6 MiB | 174.6 MiB | -15.0 MiB |
| `two-cells-banks` | 150.3 MiB | 134.9 MiB | -15.4 MiB |
| `two-cells-rails` | 190.4 MiB | 177.1 MiB | -13.3 MiB |

### What did not help (rejected)

- **Parallel context startup in `Host.start`**: 6 DB-free `DemoShopApplication` contexts pinned to 2 CPUs (`-Xmx144m`, 5 rounds) ran slower when parallelized: sequential **6,872 ms** (6,729–8,234), 2-thread parallel **7,821 ms** (7,032–8,746), 5-thread parallel **7,496 ms** (7,053–8,029).
- **Removing `-XX:TieredStopAtLevel=1 -XX:CICompilerCount=1`**: single-context startup with AppCDS regressed from **2,341 ms** / **126.8 MB** working set to **3,433 ms** / **174.1 MB** (`+47.3 MB`).
- **`-XX:CICompilerCount=2` or `-Xms64m`**: within noise (-34 ms / -60 ms) while increasing working set (`+1.2 MB` / `+10.4 MB`).
- **`spring.main.lazy-initialization=true`**: saves ~460 ms (2,884 → 2,424 ms) on `demoshop` alone, but defers `@Scheduled` / `SmartLifecycle` startup and moves initialization latency onto the first payment.

## PERF-04 wait vs work split

From CI `main` `preprod-evidence` (`preprod-logs.txt` and `perf-04-k6-summary.json`, 132 records cleared including 120 batch items):

- `perf04_batch_create_ms`: **1,603 ms**
- `perf04_clearing_ms`: **4,387 ms** — ~0.64 s actual work (`AcquirerBooks.present()` + `Clearing.receive()` = 439 ms, of which `Clearing.receive()` = 244 ms; `IssuerBooks.collectFiles()` ≈ 200 ms) and **~3.75 s (~85%)** waiting for the `5s` `AcquirerBooks` / `IssuerBooks` clearing schedulers and k6's `1s` trace poll.
- `perf04_reconcile_ms`: **19,487 ms** — ~0.70 s (**~3.6%**) total work (`Settlement.settle()` USD + INR = 13 ms; `AcquirerBooks.collectSettlements()` + `payOut()` = 17 ms; `IssuerBooks.collectSettlements()` < 20 ms) and **~18.79 s (~96.4%)** waiting on the `5s` clearing and `15s` settlement fixed-delay timers plus k6's `1s` poll.
