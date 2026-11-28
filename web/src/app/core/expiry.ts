/**
 * Card expiry dates come in two shapes, and they are easy to mix up:
 *
 * - `MM/YY` is what a cardholder reads and types (and what the test cards and the card view give), e.g. `12/30`.
 * - `YYMM` is ISO 8583 field 14 and what Kestrel Bank answers with when it issues a card, e.g. `3012`.
 *
 * `1211` is a valid date either way round (November 2012 as YYMM, December 2011 as MMYY), so the format can't be
 * guessed from the digits. Every conversion here is told which format it is reading.
 */
export type ExpiryFormat = 'MM/YY' | 'YYMM';

export interface Expiry {
  /** Two digits, 01 to 12. */
  month: string;
  /** Two digits, the year within the century. */
  year: string;
}

function validMonth(mm: string): boolean {
  const n = Number(mm);
  return n >= 1 && n <= 12;
}

/** Reads an expiry in the given format; null if it isn't exactly that shape or the month isn't 01 to 12. */
export function parseExpiry(raw: string | null | undefined, format: ExpiryFormat): Expiry | null {
  const value = (raw ?? '').trim();
  const match =
    format === 'MM/YY' ? /^(\d{2})\/(\d{2})$/.exec(value) : /^(\d{2})(\d{2})$/.exec(value);
  if (!match) {
    return null;
  }
  const [month, year] = format === 'MM/YY' ? [match[1], match[2]] : [match[2], match[1]];
  return validMonth(month) ? { month, year } : null;
}

/** An expiry as a cardholder reads it (`MM/YY`), from either format; empty if it can't be read. */
export function formatExpiry(raw: string | null | undefined, format: ExpiryFormat): string {
  const expiry = parseExpiry(raw, format);
  return expiry ? `${expiry.month}/${expiry.year}` : '';
}

/** `MM/YY` to ISO 8583 field 14 (`YYMM`); empty if it can't be read. */
export function toIsoExpiry(mmYy: string | null | undefined): string {
  const expiry = parseExpiry(mmYy, 'MM/YY');
  return expiry ? `${expiry.year}${expiry.month}` : '';
}

/**
 * Tidies what someone is typing into an `MM/YY` box: keeps the digits, at most four, and puts the slash after the
 * month (`1230` becomes `12/30`). It never reorders digits, so a YYMM pasted in stays visibly wrong.
 */
export function normaliseExpiryInput(typed: string): string {
  const digits = typed.replace(/\D/g, '').slice(0, 4);
  return digits.length > 2 ? `${digits.slice(0, 2)}/${digits.slice(2)}` : digits;
}
