import { describe, expect, it } from 'vitest';
import { describeResponseCode } from './iso8583';
import { formatDelta, formatIsoMoney, inspectTrace, mtiRole, requestMtiFor } from './inspector';
import { TraceEvent } from './types';

let nextId = 1;
function iso(
  mti: string,
  from: string,
  to: string,
  at: string,
  details: Record<string, string> = {},
): TraceEvent {
  return {
    id: nextId++,
    traceKey: 'RRN1',
    reporter: from,
    from,
    to,
    kind: 'iso8583',
    mti,
    summary: mti,
    details,
    at,
  };
}

const T = (ms: number) => new Date(Date.UTC(2026, 10, 29, 12, 0, 0, ms)).toISOString();

describe('describeResponseCode', () => {
  it('reads approvals, declines, step-up and system errors', () => {
    expect(describeResponseCode('00')).toEqual({
      code: '00',
      text: 'Approved',
      outcome: 'approved',
    });
    expect(describeResponseCode('51')).toEqual({
      code: '51',
      text: 'Insufficient funds',
      outcome: 'declined',
    });
    expect(describeResponseCode('1a')?.outcome).toBe('step-up');
    expect(describeResponseCode('91')?.outcome).toBe('error');
    expect(describeResponseCode('N7')?.text).toBe('Card security code mismatch');
  });

  it('never calls an unlisted code approved, and has nothing to say about a missing one', () => {
    expect(describeResponseCode('Z9')).toEqual({
      code: 'Z9',
      text: 'Response code Z9',
      outcome: 'error',
    });
    expect(describeResponseCode('')).toBeNull();
    expect(describeResponseCode(undefined)).toBeNull();
  });
});

describe('MTI helpers', () => {
  it('reads the function digit', () => {
    expect(mtiRole('0100')).toBe('request');
    expect(mtiRole('0110')).toBe('response');
    expect(mtiRole('0420')).toBe('advice');
    expect(mtiRole('0430')).toBe('advice response');
  });

  it('finds the request a response answers', () => {
    expect(requestMtiFor('0110')).toBe('0100');
    expect(requestMtiFor('0430')).toBe('0420');
    expect(requestMtiFor('0810')).toBe('0800');
    expect(requestMtiFor('0100')).toBeNull();
    expect(requestMtiFor('01x0')).toBeNull();
  });
});

describe('inspectTrace', () => {
  const events: TraceEvent[] = [
    iso('0100', 'railpay-acquiring', 'railnet', T(0), {
      '2': '286001******0012',
      '4': '000000000450',
      '11': '000001',
      '37': 'RRN1',
      '49': '840',
      '14': '3012',
    }),
    {
      id: nextId++,
      traceKey: 'RRN1',
      reporter: 'railnet',
      from: 'railnet',
      to: 'railnet',
      kind: 'note',
      summary: 'Routed by BIN',
      at: T(3),
    },
    iso('0100', 'railnet', 'kestrel', T(5), { '4': '000000000450', '11': '700001', '37': 'RRN1' }),
    iso('0110', 'kestrel', 'railnet', T(17), {
      '11': '700001',
      '37': 'RRN1',
      '38': 'A1B2C3',
      '39': '00',
    }),
    iso('0110', 'railnet', 'railpay-acquiring', T(20), {
      '11': '000001',
      '37': 'RRN1',
      '38': 'A1B2C3',
      '39': '00',
    }),
  ];
  const out = inspectTrace(events);

  it('keeps only ISO 8583 messages, in order', () => {
    expect(out.map((m) => m.mti)).toEqual(['0100', '0100', '0110', '0110']);
    expect(out[0].mtiName).toBe('Authorisation request');
    expect(out[0].fromName).toBe('Railpay Acquiring');
    expect(out[0].toName).toBe('Railnet (network)');
  });

  it('measures each hop from the message before it, and from the first', () => {
    expect(out.map((m) => m.deltaMs)).toEqual([null, 5, 12, 3]);
    expect(out.map((m) => m.elapsedMs)).toEqual([0, 5, 17, 20]);
  });

  it('pairs each response with the request it answers, on the same link', () => {
    expect(out[0].roundTripMs).toBeNull();
    expect(out[2].roundTripMs).toBe(12); // Kestrel answered Railnet's 0100
    expect(out[3].roundTripMs).toBe(20); // Railnet answered the acquirer's 0100
  });

  it('shows the key data elements, with amounts in their currency, and never the hidden ones', () => {
    const des = out[0].fields.map((f) => f.de);
    expect(des).toEqual(['2', '4', '49', '11', '37']);
    expect(des).not.toContain('14');
    expect(out[0].fields.find((f) => f.de === '4')?.value).toBe('$4.50');
    expect(out[0].fields.find((f) => f.de === '49')?.value).toBe('840 (USD)');
  });

  it('reads field 39 into a response badge', () => {
    expect(out[0].response).toBeNull();
    expect(out[3].response).toEqual({ code: '00', text: 'Approved', outcome: 'approved' });
  });

  it('copes with an empty trace and with messages that have no details', () => {
    expect(inspectTrace([])).toEqual([]);
    const bare = inspectTrace([{ ...events[0], details: undefined }]);
    expect(bare[0].fields).toEqual([]);
    expect(bare[0].response).toBeNull();
  });
});

describe('formatIsoMoney', () => {
  it('formats in the currency of field 49', () => {
    expect(formatIsoMoney('000000012345', '840')).toBe('$123.45');
    expect(formatIsoMoney('000000012345', '356')).toBe('₹123.45');
    expect(formatIsoMoney('000000012345', '999')).toBe('000000012345');
    expect(formatIsoMoney('abc', '840')).toBe('abc');
  });
});

describe('formatDelta', () => {
  it('reads as a gap', () => {
    expect(formatDelta(null)).toBe('');
    expect(formatDelta(0)).toBe('+0 ms');
    expect(formatDelta(12.4)).toBe('+12 ms');
    expect(formatDelta(1250)).toBe('+1.25 s');
    expect(formatDelta(-3)).toBe('−3 ms');
  });
});
