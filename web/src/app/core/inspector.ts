import { describeResponseCode, getMtiName, ISO_FIELD_NAMES, ResponseCodeInfo } from './iso8583';
import { PARTY_NAMES, TraceEvent } from './types';

/** The data elements worth showing at a glance, in the order shown. Hidden ones (14, 35, 52, 55) never are. */
export const KEY_DATA_ELEMENTS = ['2', '3', '4', '49', '11', '37', '38', '70', '90'] as const;

export type MessageRole = 'request' | 'response' | 'advice' | 'advice response' | 'notification';

export interface InspectedField {
  de: string;
  name: string;
  value: string;
}

export interface InspectedMessage {
  event: TraceEvent;
  mti: string;
  mtiName: string;
  role: MessageRole;
  fromName: string;
  toName: string;
  fields: InspectedField[];
  /** Field 39, if the message carries one. */
  response: ResponseCodeInfo | null;
  /** Milliseconds since the message before it in the trace; null for the first. */
  deltaMs: number | null;
  /** Milliseconds since the first message. */
  elapsedMs: number;
  /** For a response: milliseconds since the request it answers, if that request is in the trace. */
  roundTripMs: number | null;
}

/** What an MTI's third digit (its function) says the message is. */
export function mtiRole(mti: string): MessageRole {
  switch (mti.charAt(2)) {
    case '0':
      return 'request';
    case '1':
      return 'response';
    case '2':
      return 'advice';
    case '3':
      return 'advice response';
    default:
      return 'notification';
  }
}

/** The MTI of the request a response answers (0110 answers 0100, 0430 answers 0420); null if it isn't a response. */
export function requestMtiFor(mti: string): string | null {
  const fn = Number(mti.charAt(2));
  if (!/^\d{4}$/.test(mti) || fn % 2 !== 1) {
    return null;
  }
  return `${mti.slice(0, 2)}${fn - 1}${mti.charAt(3)}`;
}

const CURRENCIES: Record<string, string> = { '840': 'USD', '356': 'INR' };

/** A field 4/6 amount (minor units) in the currency field 49/51 names; the raw digits if either can't be read. */
export function formatIsoMoney(raw: string, currencyCode: string | undefined): string {
  const minor = Number.parseInt(raw.trim(), 10);
  const currency = CURRENCIES[(currencyCode ?? '840').trim()];
  if (Number.isNaN(minor) || !currency) {
    return raw;
  }
  return new Intl.NumberFormat('en-US', { style: 'currency', currency }).format(minor / 100);
}

function fieldValue(de: string, details: Record<string, string>): string {
  const raw = String(details[de] ?? '');
  if (de === '4') {
    return formatIsoMoney(raw, details['49']);
  }
  if (de === '49') {
    return CURRENCIES[raw.trim()] ? `${raw.trim()} (${CURRENCIES[raw.trim()]})` : raw;
  }
  return raw;
}

function timeOf(event: TraceEvent): number {
  const t = new Date(event.at).getTime();
  return Number.isNaN(t) ? 0 : t;
}

/**
 * The ISO 8583 messages of a trace, in order, each with its key data elements, its response code and how long
 * after the previous message (and after its own request) it was recorded. Notes are left out.
 */
export function inspectTrace(events: readonly TraceEvent[]): InspectedMessage[] {
  const messages = events.filter((e) => e.kind === 'iso8583' && !!e.mti && /^\d{4}$/.test(e.mti));
  const result: InspectedMessage[] = [];
  const answered = new Set<number>();
  const start = messages.length > 0 ? timeOf(messages[0]) : 0;

  messages.forEach((event, index) => {
    const mti = event.mti as string;
    const details = event.details ?? {};
    const at = timeOf(event);

    let roundTripMs: number | null = null;
    const requestMti = requestMtiFor(mti);
    if (requestMti) {
      for (let i = index - 1; i >= 0; i--) {
        const candidate = messages[i];
        if (
          !answered.has(i) &&
          candidate.mti === requestMti &&
          candidate.from === event.to &&
          candidate.to === event.from
        ) {
          answered.add(i);
          roundTripMs = at - timeOf(candidate);
          break;
        }
      }
    }

    result.push({
      event,
      mti,
      mtiName: getMtiName(mti),
      role: mtiRole(mti),
      fromName: PARTY_NAMES[event.from] ?? event.from,
      toName: PARTY_NAMES[event.to] ?? event.to,
      fields: KEY_DATA_ELEMENTS.filter(
        (de) => details[de] !== undefined && String(details[de]).trim() !== '',
      ).map((de) => ({
        de,
        name: ISO_FIELD_NAMES[de] ?? `Field ${de}`,
        value: fieldValue(de, details),
      })),
      response: describeResponseCode(details['39']),
      deltaMs: index === 0 ? null : at - timeOf(messages[index - 1]),
      elapsedMs: at - start,
      roundTripMs,
    });
  });
  return result;
}

/** A gap between two messages: `+12 ms`, `+1.25 s`; a negative gap (clocks disagreeing) keeps its sign. */
export function formatDelta(ms: number | null): string {
  if (ms === null || Number.isNaN(ms)) {
    return '';
  }
  const sign = ms < 0 ? '−' : '+';
  const abs = Math.abs(Math.round(ms));
  return abs < 1000 ? `${sign}${abs} ms` : `${sign}${(abs / 1000).toFixed(2)} s`;
}
