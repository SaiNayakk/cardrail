// PERF-02: authorisation throughput and latency through gateway -> acquirer -> Railnet -> Kestrel, including a share
// of cross-border INR->USD payments.
//
// Hypothesis: at a steady 8 authorisations a second (80% domestic USD, 20% cross-border INR->USD via Sprout), p50
// stays under 300 ms, p95 under 1 s (1.2 s for cross-border), p99 under 2 s, and fewer than 1% fail.
//
// Threshold rationale for a 2-vCPU GitHub-hosted runner: acquiring (128 MB), network (96 MB), and issuing (80 MB) run
// with -XX:+UseSerialGC and C1-only compilation (-XX:TieredStopAtLevel=1) against a 192 MB Postgres container. Typical
// p50 is ~50-80 ms and p95 ~100-200 ms; 300 ms / 1000 ms / 2000 ms leaves headroom for SerialGC stop-the-world pauses
// while catching thread-pool saturation (16 threads) or DB connection-pool exhaustion (5 connections).
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://localhost:8280';
const DEMO_SECRET = __ENV.DEMOSHOP_SECRET_KEY || 'sk_test_preprodOnlyDemoShopSecretKey0001';
const DEMO_PUB_ENV = __ENV.DEMOSHOP_PUBLISHABLE_KEY || '';
const SPROUT_SECRET = __ENV.SPROUT_SECRET_KEY || 'sk_test_preprodOnlySproutSecretKey00001';
const SPROUT_PUB = __ENV.SPROUT_PUBLISHABLE_KEY || 'pk_test_preprodOnlySprout01';

export const options = {
  scenarios: {
    warmup: {
      executor: 'ramping-arrival-rate',
      startRate: 2,
      timeUnit: '1s',
      stages: [{ target: 8, duration: '15s' }],
      preAllocatedVUs: 12,
      maxVUs: 50,
    },
    steady: {
      executor: 'constant-arrival-rate',
      startTime: '15s',
      rate: 8,
      timeUnit: '1s',
      duration: '45s',
      preAllocatedVUs: 16,
      maxVUs: 60,
    },
  },
  thresholds: {
    'http_req_duration{scenario:steady,name:authorise}': ['p(50)<300', 'p(95)<1000', 'p(99)<2000'],
    'http_req_duration{scenario:steady,name:authorise,kind:usd}': ['p(95)<1000'],
    'http_req_duration{scenario:steady,name:authorise,kind:inr}': ['p(95)<1200'],
    'http_req_duration{scenario:steady,name:tokenise}': ['p(95)<300'],
    'http_req_failed{scenario:steady}': ['rate<0.01'],
    'checks{scenario:steady}': ['rate>0.99'],
    'http_req_duration{scenario:warmup,name:authorise}': ['p(95)<1200'],
    'http_req_failed{scenario:warmup}': ['rate<0.01'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const demoPub = DEMO_PUB_ENV || http.get(`${BASE}/api/shop/v1/config`).json('publishableKey');
  const card = http.get(`${BASE}/api/test-cards`).json().find((c) => c.outcome.startsWith('Debit card with $5,000'));
  if (!demoPub || !card) throw new Error('the demo shop or its test card is missing');
  const quote = http.get(`${BASE}/api/railpay/v3/fx/quote?currency=inr&amount=8500`, {
    headers: { Authorization: `Bearer ${SPROUT_SECRET}` },
  });
  if (quote.status !== 200) throw new Error(`Sprout FX quote failed: ${quote.status} ${quote.body}`);
  const [month, year] = card.expiry.split('/');
  return {
    demoPub,
    demoSecret: DEMO_SECRET,
    sproutPub: SPROUT_PUB,
    sproutSecret: SPROUT_SECRET,
    card: { number: card.number, expMonth: +month, expYear: +year, cvc: card.cvv2 },
  };
}

function idempotencyKey(prefix) {
  return `${prefix}-${__VU}-${__ITER}-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
}

export default function (data) {
  const crossBorder = (__VU + __ITER) % 5 === 0;
  const publishableKey = crossBorder ? data.sproutPub : data.demoPub;
  const secretKey = crossBorder ? data.sproutSecret : data.demoSecret;

  const token = http.post(
    `${BASE}/hosted/tokens`,
    JSON.stringify({
      publishableKey,
      number: data.card.number,
      expMonth: data.card.expMonth,
      expYear: data.card.expYear,
      cvc: data.card.cvc,
    }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'tokenise' } },
  );
  if (!check(token, { tokenised: (r) => r.status === 201 })) return;

  const payload = crossBorder
    ? { amount: 8500, currency: 'inr', source: token.json('id'), capture: false, description: 'PERF-02 cross-border' }
    : { amount: 100, currency: 'usd', source: token.json('id'), capture: false, description: 'PERF-02 domestic' };

  const res = http.post(`${BASE}/api/railpay/v3/payments`, JSON.stringify(payload), {
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${secretKey}`,
      'Idempotency-Key': idempotencyKey('perf02'),
    },
    tags: { name: 'authorise', kind: crossBorder ? 'inr' : 'usd' },
  });

  if (crossBorder) {
    check(res, {
      'cross-border authorised': (r) =>
        r.status === 201 &&
        r.json('status') === 'authorised' &&
        r.json('responseCode') === '00' &&
        r.json('currency') === 'inr' &&
        r.json('billingCurrency') === 'usd' &&
        r.json('billingAmount') === 102 &&
        r.json('conversionRate') === '70120000',
    });
  } else {
    check(res, {
      'domestic authorised': (r) =>
        r.status === 201 &&
        r.json('status') === 'authorised' &&
        r.json('responseCode') === '00' &&
        Boolean(r.json('authCode')),
    });
  }
}

export function handleSummary(data) {
  const auth = data.metrics['http_req_duration{scenario:steady,name:authorise}']?.values;
  const failed = data.metrics['http_req_failed{scenario:steady}']?.values.rate ?? 1;
  return {
    '/out/perf-02-k6-summary.json': JSON.stringify(data, null, 2),
    stdout:
      `PERF-02 authorise p50 ${Math.round(auth?.med ?? -1)} ms, p95 ${Math.round(auth?.['p(95)'] ?? -1)} ms, ` +
      `p99 ${Math.round(auth?.['p(99)'] ?? -1)} ms, failed ${(failed * 100).toFixed(2)}%\n`,
  };
}
