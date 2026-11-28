// PERF-03: capture + refund mix under load, checking idempotency keys under concurrency.
//
// Hypothesis: under 4 concurrent capture+refund journeys a second (each firing 3 parallel captures with the same
// Idempotency-Key, followed by either 3 parallel same-key refunds or 2 parallel distinct-key over-refund attempts),
// idempotency and row locks prevent every double capture and double refund (zero invariant violations), with capture
// p95 under 600 ms and refund p95 under 1 s.
//
// Threshold rationale for a 2-vCPU GitHub-hosted runner: each iteration creates 1 authorisation and fires parallel
// batches (~9 requests/iteration = ~36 HTTP req/s). Capture is local to gateway+acquirer (typical p95 < 150 ms;
// 600 ms / 1200 ms allows for SerialGC pauses); refund crosses ISO 8583 to Railnet and Kestrel (typical p95 < 250 ms;
// 1000 ms / 2000 ms matches PERF-01's full-path budget). Zero tolerance on double captures or double refunds.
import http from 'k6/http';
import { check } from 'k6';
import { Rate } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8280';
const DEMO_SECRET = __ENV.DEMOSHOP_SECRET_KEY || 'sk_test_preprodOnlyDemoShopSecretKey0001';
const DEMO_PUB_ENV = __ENV.DEMOSHOP_PUBLISHABLE_KEY || '';

const doubleEffectErrors = new Rate('double_effect_errors');

const EXPECT_IDEMPOTENT = http.expectedStatuses(200, 201, 409);
const EXPECT_CONFLICT_RACE = http.expectedStatuses(201, 422);

export const options = {
  scenarios: {
    warmup: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      stages: [{ target: 4, duration: '15s' }],
      preAllocatedVUs: 8,
      maxVUs: 30,
    },
    steady: {
      executor: 'constant-arrival-rate',
      startTime: '15s',
      rate: 4,
      timeUnit: '1s',
      duration: '45s',
      preAllocatedVUs: 12,
      maxVUs: 40,
    },
  },
  thresholds: {
    double_effect_errors: ['rate==0'],
    'http_req_duration{scenario:steady,name:capture}': ['p(95)<600', 'p(99)<1200'],
    'http_req_duration{scenario:steady,name:refund}': ['p(95)<1000', 'p(99)<2000'],
    'http_req_duration{scenario:steady,name:authorise}': ['p(95)<1000'],
    'http_req_failed{scenario:steady}': ['rate<0.01'],
    'checks{scenario:steady}': ['rate>0.99'],
    'http_req_failed{scenario:warmup}': ['rate<0.01'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const demoPub = DEMO_PUB_ENV || http.get(`${BASE}/api/shop/v1/config`).json('publishableKey');
  const card = http.get(`${BASE}/api/test-cards`).json().find((c) => c.outcome.startsWith('Debit card with $5,000'));
  if (!demoPub || !card) throw new Error('the demo shop or its test card is missing');
  const [month, year] = card.expiry.split('/');
  return {
    demoPub,
    demoSecret: DEMO_SECRET,
    card: { number: card.number, expMonth: +month, expYear: +year, cvc: card.cvv2 },
  };
}

function headerValue(res, name) {
  const lower = name.toLowerCase();
  for (const k of Object.keys(res.headers)) {
    if (k.toLowerCase() === lower) return res.headers[k];
  }
  return undefined;
}

function uid(prefix) {
  return `${prefix}-${__VU}-${__ITER}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
}

export default function (data) {
  const authHeaders = {
    'Content-Type': 'application/json',
    Authorization: `Bearer ${data.demoSecret}`,
  };

  const tokenRes = http.post(
    `${BASE}/hosted/tokens`,
    JSON.stringify({
      publishableKey: data.demoPub,
      number: data.card.number,
      expMonth: data.card.expMonth,
      expYear: data.card.expYear,
      cvc: data.card.cvc,
    }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'tokenise' } },
  );
  if (!check(tokenRes, { tokenised: (r) => r.status === 201 })) return;

  const payRes = http.post(
    `${BASE}/api/railpay/v3/payments`,
    JSON.stringify({ amount: 200, currency: 'usd', source: tokenRes.json('id'), capture: false, description: 'PERF-03' }),
    { headers: { ...authHeaders, 'Idempotency-Key': uid('p3-auth') }, tags: { name: 'authorise' } },
  );
  if (!check(payRes, { authorised: (r) => r.status === 201 && r.json('status') === 'authorised' })) return;
  const payId = payRes.json('id');

  // 1. Concurrent capture race with identical Idempotency-Key.
  const capKey = uid('p3-cap');
  const capBody = JSON.stringify({ amount: 150 });
  const capBatch = http.batch([
    ['POST', `${BASE}/api/railpay/v3/payments/${payId}/capture`, capBody, {
      headers: { ...authHeaders, 'Idempotency-Key': capKey },
      tags: { name: 'capture' },
      responseCallback: EXPECT_IDEMPOTENT,
    }],
    ['POST', `${BASE}/api/railpay/v3/payments/${payId}/capture`, capBody, {
      headers: { ...authHeaders, 'Idempotency-Key': capKey },
      tags: { name: 'capture' },
      responseCallback: EXPECT_IDEMPOTENT,
    }],
    ['POST', `${BASE}/api/railpay/v3/payments/${payId}/capture`, capBody, {
      headers: { ...authHeaders, 'Idempotency-Key': capKey },
      tags: { name: 'capture' },
      responseCallback: EXPECT_IDEMPOTENT,
    }],
  ]);
  const capResponsesOk = capBatch.every(
    (r) =>
      (r.status === 200 && r.json('amountCaptured') === 150) ||
      (r.status === 409 && r.json('code') === 'request_in_progress'),
  );
  check(capBatch, { 'concurrent capture responses valid': () => capResponsesOk });

  const capReplay = http.post(`${BASE}/api/railpay/v3/payments/${payId}/capture`, capBody, {
    headers: { ...authHeaders, 'Idempotency-Key': capKey },
    tags: { name: 'capture' },
  });
  check(capReplay, {
    'capture replay returns original': (r) =>
      r.status === 200 &&
      r.json('amountCaptured') === 150 &&
      headerValue(r, 'Idempotent-Replayed') === 'true',
  });

  // 2. Refund concurrency mix: 75% same-key concurrent race, 25% distinct-key over-refund race.
  const distinctKeyRace = (__VU + __ITER) % 4 === 0;
  const refBody = JSON.stringify({ amount: 100 });
  if (distinctKeyRace) {
    const refBatch = http.batch([
      ['POST', `${BASE}/api/railpay/v3/payments/${payId}/refunds`, refBody, {
        headers: { ...authHeaders, 'Idempotency-Key': uid('p3-ref-a') },
        tags: { name: 'refund' },
        responseCallback: EXPECT_CONFLICT_RACE,
      }],
      ['POST', `${BASE}/api/railpay/v3/payments/${payId}/refunds`, refBody, {
        headers: { ...authHeaders, 'Idempotency-Key': uid('p3-ref-b') },
        tags: { name: 'refund' },
        responseCallback: EXPECT_CONFLICT_RACE,
      }],
    ]);
    const successes = refBatch.filter((r) => r.status === 201 && r.json('status') === 'succeeded').length;
    const rejected = refBatch.filter((r) => r.status === 422 && r.json('code') === 'refund_too_large').length;
    check(refBatch, { 'distinct-key over-refund race allows one': () => successes === 1 && rejected === 1 });
  } else {
    const refKey = uid('p3-ref');
    const refBatch = http.batch([
      ['POST', `${BASE}/api/railpay/v3/payments/${payId}/refunds`, refBody, {
        headers: { ...authHeaders, 'Idempotency-Key': refKey },
        tags: { name: 'refund' },
        responseCallback: EXPECT_IDEMPOTENT,
      }],
      ['POST', `${BASE}/api/railpay/v3/payments/${payId}/refunds`, refBody, {
        headers: { ...authHeaders, 'Idempotency-Key': refKey },
        tags: { name: 'refund' },
        responseCallback: EXPECT_IDEMPOTENT,
      }],
      ['POST', `${BASE}/api/railpay/v3/payments/${payId}/refunds`, refBody, {
        headers: { ...authHeaders, 'Idempotency-Key': refKey },
        tags: { name: 'refund' },
        responseCallback: EXPECT_IDEMPOTENT,
      }],
    ]);
    const refResponsesOk = refBatch.every(
      (r) =>
        (r.status === 201 && r.json('amount') === 100 && r.json('status') === 'succeeded') ||
        (r.status === 409 && r.json('code') === 'request_in_progress'),
    );
    check(refBatch, { 'concurrent refund responses valid': () => refResponsesOk });

    const refReplay = http.post(`${BASE}/api/railpay/v3/payments/${payId}/refunds`, refBody, {
      headers: { ...authHeaders, 'Idempotency-Key': refKey },
      tags: { name: 'refund' },
    });
    check(refReplay, {
      'refund replay returns original': (r) =>
        r.status === 201 &&
        r.json('amount') === 100 &&
        headerValue(r, 'Idempotent-Replayed') === 'true',
    });
  }

  // 3. Verify persisted payment state has exactly one capture (150) and one refund (100).
  const finalView = http.get(`${BASE}/api/railpay/v3/payments/${payId}`, {
    headers: { Authorization: `Bearer ${data.demoSecret}` },
    tags: { name: 'verify' },
  });
  const invariantOk =
    finalView.status === 200 &&
    finalView.json('status') === 'captured' &&
    finalView.json('amountCaptured') === 150 &&
    finalView.json('amountRefunded') === 100 &&
    Array.isArray(finalView.json('refunds')) &&
    finalView.json('refunds').length === 1;
  doubleEffectErrors.add(!invariantOk);
  check(finalView, { 'no double capture or refund': () => invariantOk });
}

export function handleSummary(data) {
  const cap = data.metrics['http_req_duration{scenario:steady,name:capture}']?.values;
  const ref = data.metrics['http_req_duration{scenario:steady,name:refund}']?.values;
  const violations = data.metrics.double_effect_errors?.values.rate ?? 1;
  return {
    '/out/perf-03-k6-summary.json': JSON.stringify(data, null, 2),
    stdout:
      `PERF-03 capture p95 ${Math.round(cap?.['p(95)'] ?? -1)} ms, refund p95 ${Math.round(ref?.['p(95)'] ?? -1)} ms, ` +
      `double-effect rate ${(violations * 100).toFixed(2)}%\n`,
  };
}
