# Performance notes

Measurements from the GitHub Actions `Startup benchmark` workflow (`preprod/bench/startup.sh`, `ubuntu-latest`, pinned to 2 CPUs with `taskset -c 0,1` and `-XX:ActiveProcessorCount=2`, Postgres 18, 5 alternating rounds per group) and CI `preprod` / `two-cells` runs.

## Host startup

Live JVM flags (`-XX:+UseSerialGC -Xms16m -Xmx${XMX} -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -Xss512k -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1`):

- `fat`: repackaged `cardrail-host.jar` (28.7 MB)
- `extracted`: `java -Djarmode=tools -jar cardrail-host.jar extract`
- `cds-demo`: extracted jar + AppCDS archive (`44 MB`) trained by `java -jar cardrail-host.jar cds` (`DemoShopApplication` with `spring.context.exit=onRefresh`, no database)
- `cds-group`: extracted jar + AppCDS archive (`54–59 MB`) trained by a real start of the group against Postgres
- `phone`: the directory `deploy/phone/unpack.sh` makes on the device, started with its own archive

The container image runs `cds-demo`; the phone runs `phone`. An archive only works from the absolute path it was trained at, so `unpack.sh` never moves a finished directory.

Numbers from run 52144343188 (commit `5fe2b6c`). Runner speed varies between runs, so compare variants within a table, not across runs.

### `banks` (`XMX=96m`, 2 contexts)

| Variant | Ready ms: median (min to max) | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |
|---|---:|---:|---:|---:|---:|
| `fat` | 4339 (4326 to 4388) | 0 ms | 1.00x | 165.5 (165.1 to 165.8) | +0.0 MB |
| `extracted` | 3454 (3406 to 3524) | 885 ms | 1.26x | 165.4 (165.3 to 166.6) | -0.1 MB |
| `cds-demo` | 2804 (2789 to 2828) | 1535 ms | 1.55x | 157.6 (157.4 to 158.3) | -7.9 MB |
| `cds-group` | 2638 (2605 to 2700) | 1701 ms | 1.64x | 157.8 (157.7 to 157.9) | -7.7 MB |
| `phone` | 2809 (2777 to 2882) | 1530 ms | 1.54x | 158.0 (157.6 to 158.7) | -7.5 MB |

### `rails` (`XMX=144m`, 6 contexts)

| Variant | Ready ms: median (min to max) | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |
|---|---:|---:|---:|---:|---:|
| `fat` | 5319 (5166 to 5414) | 0 ms | 1.00x | 197.4 (196.0 to 199.0) | +0.0 MB |
| `extracted` | 4197 (3980 to 4414) | 1122 ms | 1.27x | 198.7 (195.9 to 198.8) | +1.3 MB |
| `cds-demo` | 3769 (3660 to 3977) | 1550 ms | 1.41x | 189.2 (188.1 to 189.5) | -8.2 MB |
| `cds-group` | 3630 (3480 to 3814) | 1689 ms | 1.47x | 189.4 (188.9 to 189.6) | -8.0 MB |
| `phone` | 3863 (3599 to 3929) | 1456 ms | 1.38x | 188.0 (187.9 to 189.5) | -9.4 MB |

### `cell` (`XMX=176m`, 8 contexts)

| Variant | Ready ms: median (min to max) | Saved vs fat | Factor | Peak RSS MB: median (min to max) | RSS delta |
|---|---:|---:|---:|---:|---:|
| `fat` | 10964 (10805 to 11154) | 0 ms | 1.00x | 215.0 (212.3 to 215.2) | +0.0 MB |
| `extracted` | 8600 (8394 to 8765) | 2364 ms | 1.27x | 214.0 (213.8 to 214.7) | -1.0 MB |
| `cds-demo` | 7744 (7595 to 7935) | 3220 ms | 1.42x | 206.0 (205.7 to 208.0) | -9.0 MB |
| `cds-group` | 7345 (7271 to 7636) | 3619 ms | 1.49x | 207.6 (206.7 to 207.9) | -7.4 MB |
| `phone` | 7785 (7639 to 7853) | 3179 ms | 1.41x | 206.7 (206.1 to 208.3) | -8.3 MB |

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
