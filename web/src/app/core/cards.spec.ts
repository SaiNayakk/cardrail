import { describe, it, expect } from 'vitest';
import { groupCardNumber, pickFillCard } from './cards';

describe('card number grouping', () => {
  it('groups a 16-digit card number in blocks of four', () => {
    expect(groupCardNumber('2860010000000012')).toBe('2860 0100 0000 0012');
  });

  it('groups masked card numbers in blocks of four', () => {
    expect(groupCardNumber('286001******0012')).toBe('2860 01** **** 0012');
  });

  it('removes existing spaces before regrouping', () => {
    expect(groupCardNumber('2860 01000000  0012')).toBe('2860 0100 0000 0012');
  });

  it('handles empty or null values', () => {
    expect(groupCardNumber('')).toBe('');
    expect(groupCardNumber(null)).toBe('');
    expect(groupCardNumber(undefined)).toBe('');
  });

  it('handles odd length numbers cleanly', () => {
    expect(groupCardNumber('371234567890123')).toBe('3712 3456 7890 123');
  });
});

describe('pickFillCard', () => {
  // The issuer's demo cards, as /test-cards lists them
  const cards = [
    { number: '2860010000000023', expiry: '12/30', outcome: 'Debit card with $5: declined over $5 (insufficient funds)' },
    { number: '2860010000000064', expiry: '12/30', outcome: 'Debit card that asks you to confirm each online payment in the Kestrel Bank app (step-up)' },
    { number: '2860010000000056', expiry: '01/25', outcome: 'Expired in January 2025: declined (expired card)' },
    { number: '2860010000000015', expiry: '12/30', outcome: 'Debit card with $5,000: approved' },
    { number: '2860020000000012', expiry: '12/30', outcome: 'Credit card with a $2,000 limit: approved' },
  ];

  it('picks the first card that is simply approved', () => {
    expect(pickFillCard(cards)?.number).toBe('2860010000000015');
  });

  it('skips a card whose expiry is not MM/YY', () => {
    const [, , , debit, credit] = cards;
    expect(pickFillCard([{ ...debit, expiry: '3012' }, credit])?.number).toBe(credit.number);
  });

  it('has nothing to pick when no card is approved, or there are no cards', () => {
    expect(pickFillCard(cards.slice(0, 3))).toBeNull();
    expect(pickFillCard([])).toBeNull();
    expect(pickFillCard(null)).toBeNull();
  });
});
