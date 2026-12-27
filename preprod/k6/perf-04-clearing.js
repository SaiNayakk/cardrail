// PERF-04: clearing and settlement of a large batch (120 records across USD debit, USD credit, cross-border INR->USD
// sales, and USD refunds), measuring clearing file production/posting and settlement reconciliation, and checking
// double-entry books balance per currency afterwards.
//
// Threshold rationale for a 2-vCPU GitHub-hosted runner: pre-prod runs acquirer/issuer clearing every 5 s and Railnet
// settlement every 15 s. Creating 120 items in 10-wide concurrent batches takes ~3-8 s (budget < 20 s). Waiting for
// acquirer presentment, Railnet clearing, and Kestrel posting takes 1-2 clearing ticks plus batch DB posting (~10-25 s;
// budget < 45 s). Waiting for Railnet USD+INR settlement and both members' settlement collection takes 1-2 settlement
// ticks (~20-35 s; budget < 60 s).
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8280';
const DEMO_SECRET = __ENV.DEMOSHOP_SECRET_KEY || 'sk_test_preprodOnlyDemoShopSecretKey0001';
const DEMO_PUB_ENV = __ENV.DEMOSHOP_PUBLISHABLE_KEY || '';
const SPROUT_SECRET = __ENV.SPROUT_SECRET_KEY || 'sk_test_preprodOnlySproutSecretKey00001';
const SPROUT_PUB = __ENV.SPROUT_PUBLISHABLE_KEY || 'pk_test_preprodOnlySprout01';

const batchCreateMs = new Trend('perf04_batch_create_ms');
const clearingMs = new Trend('perf04_clearing_ms');
const reconcileMs = new Trend('perf04_reconcile_ms');

export const options = {
  vus: 1,
  iterations: 1,
  thresholds: {
    perf04_batch_create_ms: ['max<20000'],
    perf04_clearing_ms: ['max<45000'],
    perf04_reconcile_ms: ['max<60000'],
    http_req_failed: ['rate<0.01'],
    checks: ['rate==1'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const demoPub = DEMO_PUB_ENV || http.get(`${BASE}/api/shop/v1/config`).json('publishableKey');
  const cards = http.get(`${BASE}/api/test-cards`).json();
  const debit = cards.find((c) => c.outcome.startsWith('Debit card with $5,000'));
  const credit = cards.find((c) => c.outcome.startsWith('Credit card with a $2,000'));
  if (!demoPub || !debit || !credit) throw new Error('the demo shop or test cards are missing');
  const toCard = (c) => {
    const [month, year] = c.expiry.split('/');
    return { number: c.number, expMonth: +month, expYear: +year, cvc: c.cvv2 };
  };
  return {
    demoPub,
    demoSecret: DEMO_SECRET,
    sproutPub: SPROUT_PUB,
    sproutSecret: SPROUT_SECRET,
    debit: toCard(debit),
    credit: toCard(credit),
  };
}

function createPaymentsBatch(specs, tag) {
  const tokReqs = specs.map((s) => [
    'POST',
    `${BASE}/hosted/tokens`,
    JSON.stringify({
      publishableKey: s.pub,
      number: s.card.number,
      expMonth: s.card.expMonth,
      expYear: s.card.expYear,
      cvc: s.card.cvc,
    }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'tokenise' } },
  ]);
  const tokRes = http.batch(tokReqs);
  const payReqs = [];
  for (let i = 0; i < specs.length; i++) {
    if (!check(tokRes[i], { 'batch tokenised': (r) => r.status === 201 })) return [];
    const s = specs[i];
    payReqs.push([
      'POST',
      `${BASE}/api/railpay/v3/payments`,
      JSON.stringify({ amount: s.amount, currency: s.currency, source: tokRes[i].json('id'), capture: true, description: tag }),
      {
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${s.secret}`,
          'Idempotency-Key': `p4-${tag}-${s.idx}-${Date.now()}`,
        },
        tags: { name: 'batch_payment' },
      },
    ]);
  }
  const payRes = http.batch(payReqs);
  const out = [];
  for (const r of payRes) {
    if (check(r, { 'batch payment captured': (res) => res.status === 201 && res.json('status') === 'captured' })) {
      out.push({ id: r.json('id'), rrn: r.json('reference') });
    }
  }
  return out;
}

function currencySums(accounts) {
  let usd = 0;
  let inr = 0;
  for (const [acct, val] of Object.entries(accounts || {})) {
    if (acct.endsWith(':INR')) inr += val;
    else usd += val;
  }
  return { usd, inr };
}

export default function (data) {
  const beforeRailnet = http.get(`${BASE}/api/books/railnet`, { tags: { name: 'books' } }).json();
  const beforeKestrel = http.get(`${BASE}/api/books/kestrel`, { tags: { name: 'books' } }).json();
  const baseSchemeUsd = beforeRailnet.accounts['income:scheme-fees'] ?? 0;
  const baseFxMarkup = beforeRailnet.accounts['income:fx-markup'] ?? 0;
  const baseSchemeInr = beforeRailnet.accounts['income:scheme-fees:INR'] ?? 0;
  const baseInterchange = beforeKestrel.accounts['income:interchange'] ?? 0;

  // Build 100 captured payments: 60 USD debit ($5.00), 20 USD credit ($5.00), 20 INR->USD debit (Rs.850.00 -> $10.20).
  const specs = [];
  for (let i = 0; i < 60; i++) {
    specs.push({ idx: i, pub: data.demoPub, secret: data.demoSecret, card: data.debit, amount: 500, currency: 'usd' });
  }
  for (let i = 60; i < 80; i++) {
    specs.push({ idx: i, pub: data.demoPub, secret: data.demoSecret, card: data.credit, amount: 500, currency: 'usd' });
  }
  for (let i = 80; i < 100; i++) {
    specs.push({ idx: i, pub: data.sproutPub, secret: data.sproutSecret, card: data.debit, amount: 85_000, currency: 'inr' });
  }

  const batchStart = Date.now();
  const sales = [];
  for (let i = 0; i < specs.length; i += 10) {
    const chunk = createPaymentsBatch(specs.slice(i, i + 10), `sale-${i}`);
    sales.push(...chunk);
  }

  // Plus 20 USD refunds ($2.00 each) on the first 20 USD debit sales -> 120 clearing items total.
  const refundRrns = [];
  for (let i = 0; i < 20; i += 10) {
    const refReqs = sales.slice(i, i + 10).map((s, j) => [
      'POST',
      `${BASE}/api/railpay/v3/payments/${s.id}/refunds`,
      JSON.stringify({ amount: 200 }),
      {
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${data.demoSecret}`,
          'Idempotency-Key': `p4-ref-${i + j}-${Date.now()}`,
        },
        tags: { name: 'batch_refund' },
      },
    ]);
    const refRes = http.batch(refReqs);
    for (const r of refRes) {
      if (check(r, { 'batch refund succeeded': (res) => res.status === 201 && res.json('status') === 'succeeded' })) {
        refundRrns.push(r.json('reference'));
      }
    }
  }
  batchCreateMs.add(Date.now() - batchStart);

  const allRrns = [...sales.map((s) => s.rrn), ...refundRrns];
  check(allRrns, { 'created 120 clearing items': (arr) => arr.length === 120 });

  // Wait for all 120 items to be presented by acquirer, cleared by Railnet, and posted by Kestrel.
  const reconcileStart = Date.now();
  const posted = new Set();
  const presented = new Set();
  const cleared = new Set();
  const deadlineClearing = reconcileStart + 75_000;
  // Trace events arrive in the background, so 'Posted' can show up before 'Cleared': wait for all three.
  const waiting = () => allRrns.filter((r) => !(presented.has(r) && cleared.has(r) && posted.has(r)));
  let pending = waiting();
  while (pending.length > 0 && Date.now() < deadlineClearing) {
    for (let i = 0; i < pending.length; i += 20) {
      const slice = pending.slice(i, i + 20);
      const traces = http.batch(slice.map((rrn) => ['GET', `${BASE}/api/trace/traces/${rrn}`, null, { tags: { name: 'trace' } }]));
      for (let j = 0; j < traces.length; j++) {
        if (traces[j].status !== 200) continue;
        const events = traces[j].json('events') || [];
        let pCount = 0;
        let cCount = 0;
        let postCount = 0;
        for (const ev of events) {
          const s = ev.summary || '';
          if (s.startsWith('Presented for clearing:')) pCount++;
          if (s.startsWith('Cleared:')) cCount++;
          if (s.startsWith('Posted:')) postCount++;
        }
        if (pCount === 1) presented.add(slice[j]);
        if (cCount === 1) cleared.add(slice[j]);
        if (postCount === 1) posted.add(slice[j]);
      }
    }
    pending = waiting();
    if (pending.length > 0) sleep(1);
  }
  clearingMs.add(Date.now() - reconcileStart);

  check(null, {
    'all 120 presented once': () => presented.size === allRrns.length,
    'all 120 cleared once': () => cleared.size === allRrns.length,
    'all 120 posted once': () => posted.size === allRrns.length,
  });

  // Wait for settlement in both USD and INR, then verify all books balance per currency.
  let settled = false;
  let rn;
  let acq;
  let kes;
  const deadlineSettle = reconcileStart + 90_000;
  while (Date.now() < deadlineSettle) {
    const [rnRes, acqRes, kesRes] = http.batch([
      ['GET', `${BASE}/api/books/railnet`, null, { tags: { name: 'books' } }],
      ['GET', `${BASE}/api/books/railpay-acquiring`, null, { tags: { name: 'books' } }],
      ['GET', `${BASE}/api/books/kestrel`, null, { tags: { name: 'books' } }],
    ]);
    if (rnRes.status === 200 && acqRes.status === 200 && kesRes.status === 200) {
      rn = rnRes.json();
      acq = acqRes.json();
      kes = kesRes.json();
      const duesZero =
        (rn.accounts['member:400101'] ?? 0) === 0 &&
        (rn.accounts['member:400101:INR'] ?? 0) === 0 &&
        (rn.accounts['member:286001'] ?? 0) === 0 &&
        (acq.accounts['due:railnet'] ?? 0) === 0 &&
        (acq.accounts['due:railnet:INR'] ?? 0) === 0 &&
        (kes.accounts['due:railnet'] ?? 0) === 0;
      const activityRecorded =
        (rn.accounts['income:scheme-fees'] ?? 0) < baseSchemeUsd &&
        (rn.accounts['income:fx-markup'] ?? 0) < baseFxMarkup &&
        (rn.accounts['income:scheme-fees:INR'] ?? 0) < baseSchemeInr &&
        (kes.accounts['income:interchange'] ?? 0) < baseInterchange;
      if (duesZero && activityRecorded) {
        settled = true;
        break;
      }
    }
    sleep(1);
  }
  reconcileMs.add(Date.now() - reconcileStart);

  const rnCurrency = currencySums(rn?.accounts);
  const acqCurrency = currencySums(acq?.accounts);
  check(null, {
    'batch settled in USD and INR': () => settled,
    'kestrel books balance': () => kes?.total === 0,
    'railnet books balance per currency': () => rn?.total === 0 && rnCurrency.usd === 0 && rnCurrency.inr === 0,
    'acquirer books balance per currency': () => acq?.total === 0 && acqCurrency.usd === 0 && acqCurrency.inr === 0,
  });
}

export function handleSummary(data) {
  const create = data.metrics.perf04_batch_create_ms?.values.max ?? -1;
  const clear = data.metrics.perf04_clearing_ms?.values.max ?? -1;
  const recon = data.metrics.perf04_reconcile_ms?.values.max ?? -1;
  return {
    '/out/perf-04-k6-summary.json': JSON.stringify(data, null, 2),
    stdout:
      `PERF-04 batch create ${Math.round(create)} ms, clearing ${Math.round(clear)} ms, ` +
      `reconcile ${Math.round(recon)} ms\n`,
  };
}
