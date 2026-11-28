import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core';
import { InspectedMessage, formatDelta, inspectTrace } from '../core/inspector';
import { TraceEvent } from '../core/types';

/**
 * The ISO 8583 messages of a trace as a list: each message's MTI, its key data elements, its response code (field
 * 39) as a badge, and how long after the hop before it it was recorded.
 */
@Component({
  selector: 'app-packet-inspector',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <section class="card inspector" aria-labelledby="inspector-heading">
      <div class="inspector-head">
        <div>
          <h2 id="inspector-heading" class="inspector-title">Packet inspector</h2>
          <p class="muted small inspector-sub">
            Each ISO 8583 message on the wire: its type (MTI), key data elements, and the time since
            the hop before it.
          </p>
        </div>
        @if (packets().length > 0) {
          <span class="mono small faint total-time" title="From the first message to the last">
            {{ packets().length }} {{ packets().length === 1 ? 'message' : 'messages' }} &middot;
            {{ totalTime() }}
          </span>
        }
      </div>

      @if (packets().length === 0) {
        <p class="muted small">No ISO 8583 messages in this trace yet.</p>
      } @else {
        <ol class="packets">
          @for (pkt of packets(); track pkt.event.id) {
            <li
              class="packet"
              [class.packet-response]="pkt.role === 'response' || pkt.role === 'advice response'"
            >
              <div class="packet-delta mono" [attr.aria-label]="deltaLabel(pkt)">
                {{ pkt.deltaMs === null ? 'start' : delta(pkt.deltaMs) }}
              </div>

              <div class="packet-body">
                <div class="packet-top">
                  <span class="mti-chip mono">{{ pkt.mti }}</span>
                  <span class="packet-name">{{ pkt.mtiName }}</span>
                  @if (pkt.response; as rc) {
                    <span
                      class="badge rc-badge"
                      [class.badge-approved]="rc.outcome === 'approved'"
                      [class.badge-declined]="rc.outcome === 'declined'"
                      [class.badge-unknown]="rc.outcome === 'step-up' || rc.outcome === 'error'"
                      [title]="'Field 39 (response code) ' + rc.code + ': ' + rc.text"
                    >
                      <span class="mono">DE 39 &middot; {{ rc.code }}</span>
                      <span>{{ rc.text }}</span>
                    </span>
                  }
                </div>

                <p class="packet-route small muted">
                  {{ pkt.fromName }} <span aria-hidden="true">&rarr;</span
                  ><span class="sr-only">to</span> {{ pkt.toName }}
                  @if (pkt.roundTripMs !== null) {
                    <span class="faint">&middot; answered in {{ duration(pkt.roundTripMs) }}</span>
                  }
                </p>

                @if (pkt.fields.length > 0) {
                  <dl class="packet-fields">
                    @for (f of pkt.fields; track f.de) {
                      <div class="packet-field">
                        <dt>
                          <span class="mono">DE {{ f.de }}</span> {{ f.name }}
                        </dt>
                        <dd class="mono">{{ f.value }}</dd>
                      </div>
                    }
                  </dl>
                }

                <button
                  type="button"
                  class="btn btn-quiet btn-sm packet-more"
                  (click)="inspect.emit(pkt.event)"
                  [attr.aria-label]="
                    'All data elements of ' + pkt.mti + ' ' + pkt.mtiName + ' from ' + pkt.fromName
                  "
                >
                  All data elements &rarr;
                </button>
              </div>
            </li>
          }
        </ol>
      }
    </section>
  `,
  styles: `
    :host {
      display: block;
    }

    .inspector {
      margin-bottom: 24px;
    }

    .inspector-head {
      display: flex;
      justify-content: space-between;
      align-items: flex-start;
      gap: 12px;
      flex-wrap: wrap;
      margin-bottom: 16px;
    }

    .inspector-title {
      font-size: 1.05rem;
      margin-bottom: 4px;
    }

    .inspector-sub {
      margin: 0;
    }

    .total-time {
      white-space: nowrap;
    }

    .packets {
      list-style: none;
      margin: 0;
      padding: 0;
      display: flex;
      flex-direction: column;
    }

    .packet {
      display: grid;
      grid-template-columns: 72px minmax(0, 1fr);
      gap: 12px;
      padding: 12px 0;
      border-top: 1px solid var(--line);
    }

    .packet:first-child {
      border-top: none;
      padding-top: 0;
    }

    .packet-delta {
      font-size: 0.75rem;
      color: var(--ink-faint);
      text-align: right;
      padding-top: 3px;
      white-space: nowrap;
    }

    .packet-body {
      min-width: 0;
      display: flex;
      flex-direction: column;
      gap: 6px;
      align-items: flex-start;
    }

    .packet-top {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .mti-chip {
      font-size: 0.8125rem;
      font-weight: 600;
      color: var(--accent);
      background-color: var(--accent-soft);
      padding: 1px 6px;
      border-radius: var(--radius-sm);
    }

    .packet-response .mti-chip {
      color: var(--ink);
      background-color: var(--surface-subtle);
      border: 1px solid var(--line);
    }

    .packet-name {
      font-weight: 600;
      font-size: 0.9375rem;
      color: var(--ink);
    }

    .rc-badge {
      white-space: nowrap;
      gap: 6px;
    }

    .packet-route {
      margin: 0;
    }

    .packet-fields {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
      gap: 8px 16px;
      margin: 2px 0 0;
      width: 100%;
    }

    .packet-field {
      min-width: 0;
    }

    .packet-field dt {
      font-size: 0.6875rem;
      color: var(--ink-faint);
      margin-bottom: 1px;
    }

    .packet-field dd {
      margin: 0;
      font-size: 0.8125rem;
      color: var(--ink);
      overflow-wrap: anywhere;
    }

    .packet-more {
      margin-left: -8px;
    }

    @media (max-width: 520px) {
      .packet {
        grid-template-columns: minmax(0, 1fr);
        gap: 4px;
      }

      .packet-delta {
        text-align: left;
        padding-top: 0;
      }
    }
  `,
})
export class PacketInspector {
  readonly events = input<readonly TraceEvent[]>([]);
  /** Asks for a message's full data elements (the trace page opens them in its side panel). */
  readonly inspect = output<TraceEvent>();

  protected readonly packets = computed<InspectedMessage[]>(() => inspectTrace(this.events()));

  protected readonly totalTime = computed(() => {
    const list = this.packets();
    return list.length > 0 ? this.duration(list[list.length - 1].elapsedMs) : '';
  });

  protected delta(ms: number | null): string {
    return formatDelta(ms);
  }

  /** A length of time, without the sign a gap carries. */
  protected duration(ms: number): string {
    return formatDelta(ms).replace(/^[+−]/, '');
  }

  protected deltaLabel(pkt: InspectedMessage): string {
    if (pkt.deltaMs === null) {
      return 'First message';
    }
    return pkt.deltaMs < 0
      ? `Recorded ${this.duration(pkt.deltaMs)} before the previous message (the parties' clocks differ)`
      : `${this.duration(pkt.deltaMs)} after the previous message`;
  }
}
