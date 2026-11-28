import { describe, expect, it } from 'vitest';
import { formatExpiry, normaliseExpiryInput, parseExpiry, toIsoExpiry } from './expiry';

describe('formatExpiry', () => {
  it('reads ISO 8583 field 14 (YYMM) as year first', () => {
    expect(formatExpiry('3012', 'YYMM')).toBe('12/30');
    expect(formatExpiry('2501', 'YYMM')).toBe('01/25');
  });

  it('keeps a cardholder expiry (MM/YY) as it is', () => {
    expect(formatExpiry('12/30', 'MM/YY')).toBe('12/30');
    expect(formatExpiry(' 01/25 ', 'MM/YY')).toBe('01/25');
  });

  it('reads the same digits differently depending on the stated format', () => {
    // 1211 is November 2012 as YYMM; it would be December 2011 as MMYY.
    expect(formatExpiry('1211', 'YYMM')).toBe('11/12');
    expect(parseExpiry('12/11', 'MM/YY')).toEqual({ month: '12', year: '11' });
  });

  it('refuses a value in the other format rather than guessing', () => {
    expect(formatExpiry('12/30', 'YYMM')).toBe('');
    expect(formatExpiry('3012', 'MM/YY')).toBe('');
    // 1230 as YYMM would be month 30
    expect(formatExpiry('1230', 'YYMM')).toBe('');
  });

  it('refuses months outside 01 to 12 and anything malformed', () => {
    expect(formatExpiry('13/30', 'MM/YY')).toBe('');
    expect(formatExpiry('00/30', 'MM/YY')).toBe('');
    expect(formatExpiry('3000', 'YYMM')).toBe('');
    expect(formatExpiry('301', 'YYMM')).toBe('');
    expect(formatExpiry('', 'YYMM')).toBe('');
    expect(formatExpiry(null, 'MM/YY')).toBe('');
    expect(formatExpiry(undefined, 'YYMM')).toBe('');
  });
});

describe('toIsoExpiry', () => {
  it('turns MM/YY into field 14 (YYMM)', () => {
    expect(toIsoExpiry('12/30')).toBe('3012');
    expect(toIsoExpiry('01/25')).toBe('2501');
    expect(toIsoExpiry('3012')).toBe('');
  });

  it('round-trips both ways', () => {
    for (const mmYy of ['01/25', '06/27', '11/12', '12/30']) {
      expect(formatExpiry(toIsoExpiry(mmYy), 'YYMM')).toBe(mmYy);
    }
  });
});

describe('normaliseExpiryInput', () => {
  it('adds the slash after the month and drops everything but four digits', () => {
    expect(normaliseExpiryInput('1')).toBe('1');
    expect(normaliseExpiryInput('12')).toBe('12');
    expect(normaliseExpiryInput('123')).toBe('12/3');
    expect(normaliseExpiryInput('1230')).toBe('12/30');
    expect(normaliseExpiryInput('12/30')).toBe('12/30');
    expect(normaliseExpiryInput('12 / 305')).toBe('12/30');
  });
});
