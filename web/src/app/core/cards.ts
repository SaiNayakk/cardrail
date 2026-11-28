import { parseExpiry } from './expiry';

/** Groups a card number or masked PAN string into chunks of 4 characters (e.g. "2860 0100 0000 0012"). */
export function groupCardNumber(raw: string | null | undefined): string {
  if (!raw) {
    return '';
  }
  const clean = raw.trim().replace(/\s+/g, '');
  if (!clean) {
    return '';
  }
  const chunks = clean.match(/.{1,4}/g);
  return chunks ? chunks.join(' ') : clean;
}

/**
 * The test card to fill a checkout with when nobody picked one: the first whose outcome is a plain approval (not a
 * decline and not a step-up) and whose expiry reads as MM/YY, or null if there is none.
 */
export function pickFillCard<T extends { outcome: string; expiry: string }>(
  cards: readonly T[] | null | undefined,
): T | null {
  return (
    (cards ?? []).find(
      (c) =>
        /\bapproved\b/i.test(c.outcome) &&
        !/\bdeclined?\b|step-up|confirm/i.test(c.outcome) &&
        parseExpiry(c.expiry, 'MM/YY') !== null,
    ) ?? null
  );
}
