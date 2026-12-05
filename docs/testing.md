# Testing

| Level | Where | Runs |
|---|---|---|
| Unit | Each module's `src/test` | CI, for each module that changed |
| Integration | Each service's tests, against a real Postgres 18 (Testcontainers) and real TCP sockets | CI, for each module that changed |
| End to end | [`e2e`](https://github.com/SaiNayakk/cardrail/tree/main/e2e), against pre-prod through its public edge only | CI, every pull request |

The codec's tests check bytes written out by hand, so they don't trust the codec's own arithmetic. Service tests
fake only the party on the other side of a socket or an HTTP call (a fake issuer behind Railnet, a fake network
behind the acquirer), never their own database.

## End-to-end tests

Each pays the demo shop the way the web app does (the hosted form's token endpoint, then the shop's checkout)
and checks the result and its trace.

| Id | Checks |
|---|---|
| E2E-01 | An approved payment's trace shows every party in order: merchant, gateway, acquirer, 0100 to Railnet, 0100 to Kestrel Bank, 0110 back each way, the acquirer's answer, the gateway's |
| E2E-02 | Each test card gets its published outcome (51, 62, 41, 00 on credit) |
| E2E-03 | The expired card is refused by the hosted form before it reaches anyone |
| E2E-04 | The same checkout sent twice (a double click, a retry after a lost answer) charges once |
| E2E-05 | No full card number, expiry or security code appears in a trace |
| E2E-06 | The edge never forwards internal or actuator routes |
| E2E-07 | The merchant API refuses a call without a secret key |
| E2E-08 | A refund is its own authorisation (processing code 20) with its own trace, and can't exceed what was paid |
| E2E-09 | The shop is told by a signed webhook, which it checks before believing |
| E2E-10 | Version 1 of the merchant API is still answered at its first address, and version 2 at its own |

## Clearing, settlement and reconciliation

Pre-prod runs the clearing day fast (files every 5 s, settlement every 15 s), so these wait up to two minutes.

| Id | Checks |
|---|---|
| CLEAR-01 | A captured payment is presented with the merchant's fee, cleared by Railnet with interchange, and posted to the cardholder |
| SETTLE-01 | Once settled, the shop is paid what it sold less refunds, fees and disputes, to the cent |
| DISPUTE-01 | A cardholder disputes a purchase; the chargeback reaches the shop; the shop answers with evidence; the representment reaches the cardholder's bank and the shop wins |
| RECON-01 | Every party's books add up to zero |
| RECON-02 | Once the day is quiet, everything cleared has been settled and booked by both sides: nothing is due anywhere |

## The cardholder's side

| Id | Checks |
|---|---|
| STEPUP-01 | The card's bank asks the cardholder to confirm; the code is in their app; with it the payment goes through, authorised again with the proof |
| CARD-01 | A visitor's own card: frozen it's declined (62), over its own limit declined (61), reported lost declined (41), and the new card works once activated |
| CARD-02 | The shared test cards can be looked at, never changed |

## The closed loop

| Id | Checks |
|---|---|
| CLOSED-01 | A Meridian card goes from the acquirer straight to Meridian and back, with no network hop; Meridian keeps its 3% discount and its books balance |
| CLOSED-02 | Meridian declines over a cardmember's limit, as the issuer it is |

## Cross-border FX (Sprout)

| Id | Checks |
|---|---|
| FX-01 | Sprout (`IN`/`INR`, MCC `6211`) creates a `v3` checkout session for an INR wallet top-up, converts via Railnet (`4/49` `356` -> `6/51` `840` + field `10`), authorises at Kestrel Bank in USD, and keeps all parties' books balanced |

## Performance

| Id | Hypothesis | Last result |
|---|---|---|
| PERF-01 | At a steady 5 checkouts a second, each tokenising a card and paying through the gateway, acquirer, Railnet and Kestrel Bank (with capture and trace reports), p95 stays under 1 s and under 1% fail | CI pre-prod (2026-11-28): p95 **21 ms**, **0%** failed. Earlier (2026-11-02): p95 142 ms; hosts used 183 MB (acquiring), 172 MB (network, with Meridian), 150 MB (issuing) |
| PERF-02 | At a steady 8 authorisations a second (80% domestic USD, 20% cross-border INR->USD via Sprout) through gateway, acquirer, Railnet and Kestrel Bank, p50 stays under 300 ms, p95 under 1 s (1.2 s cross-border), p99 under 2 s, and under 1% fail | CI pre-prod (2026-11-28): p50 **12 ms**, p95 **16 ms**, p99 **22 ms**, **0%** failed |
| PERF-03 | Under 4 concurrent capture+refund journeys a second (3 parallel same-key captures and either 3 parallel same-key refunds or 2 competing distinct-key over-refund attempts), zero double captures or double refunds occur, capture p95 stays under 600 ms (p99 < 1.2 s), and refund p95 stays under 1 s (p99 < 2 s) | CI pre-prod (2026-11-28): **0** double captures or refunds; capture p95 **6 ms**, refund p95 **11 ms** |
| PERF-04 | A 120-record batch (60 USD debit sales, 20 USD credit sales, 20 cross-border INR->USD sales, 20 USD refunds) is created under 20 s, presented/cleared/posted within 45 s, and settled with USD and INR books balanced within 60 s | CI pre-prod (2026-11-28): created in **0.9 s**, cleared and posted in **6.3 s**, settled and balanced in **19.4 s** |

Scripts: [`preprod/k6/perf-01-checkout.js`](https://github.com/SaiNayakk/cardrail/blob/main/preprod/k6/perf-01-checkout.js),
[`preprod/k6/perf-02-authorisation.js`](https://github.com/SaiNayakk/cardrail/blob/main/preprod/k6/perf-02-authorisation.js),
[`preprod/k6/perf-03-capture-refund.js`](https://github.com/SaiNayakk/cardrail/blob/main/preprod/k6/perf-03-capture-refund.js),
[`preprod/k6/perf-04-clearing.js`](https://github.com/SaiNayakk/cardrail/blob/main/preprod/k6/perf-04-clearing.js).
Each run's k6 summary is kept with the CI run's evidence.

## Chaos experiments

They pause or restart real containers in pre-prod or inject out-of-order/duplicate deliveries, then check that
nobody is charged for a payment the merchant was told failed, no approval the merchant was told about is lost,
nothing is half-booked, and every party's books balance per currency.

| Id | Hypothesis |
|---|---|
| CHAOS-01 | Kestrel Bank freezes: Railnet stands in within its limits ($19.99 approved, $250 declined 91), and once Kestrel answers again it receives the 0120 advice, and an 0420 for any forwarded payment stand-in declined |
| CHAOS-02 | Railnet freezes mid-payment: the payment is unknown, never declined; once Railnet is back the original goes through after all and the acquirer's 0420 reverses it at the issuer; the merchant sees "reversed" |
| CHAOS-03 | After every experiment, payments work normally again, with no stand-in |
| CHAOS-04 | Kestrel Bank is slow beyond the 3 s network timeout: Railnet forwards the 0100, times out and stands in, then reconciles via 0120/0130, clearing and settlement with all books balanced |
| CHAOS-05 | FX rate source is unavailable during a cross-border INR->USD checkout: quote and checkout session creation fail closed (`503 fx_unavailable`) with nothing half-booked, and retrying with the same `Idempotency-Key` succeeds once FX recovers |
| CHAOS-06 | Duplicate and out-of-order signed webhooks (`refund.succeeded` before `payment.captured`, stale `payment.authorised`, replayed event IDs, duplicate refund IDs) produce exactly-once effects at the merchant |
| CHAOS-07 | Railnet restarts mid-clearing: clearing resumes with no duplicate or missing records across USD and INR, and all parties' books balance per currency afterwards |
