import {
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  HostListener,
  OnDestroy,
  OnInit,
  ViewChild,
  computed,
  inject,
  signal,
} from '@angular/core';
import { DatePipe } from '@angular/common';
import { DomSanitizer, SafeResourceUrl } from '@angular/platform-browser';
import { RouterLink } from '@angular/router';
import { Api, createOrderId } from '../core/api';
import { groupCardNumber, pickFillCard } from '../core/cards';
import { formatEventType, getEventAmount } from '../core/events';
import { Loader } from '../core/loader';
import { formatCents } from '../core/money';
import { isRetryable, messageOf } from '../core/problem';
import {
  Payment,
  Product,
  ShopConfig,
  TestCard,
  WebhookEvent,
} from '../core/types';
import { CopyButton } from '../ui/copy-button';
import { OrdersList } from '../ui/orders-list';
import { FocusReturn, trapTabKey } from '../ui/focus-trap';
import {
  confirmPaymentWithRetry,
  formatPaymentStatus,
  isStepUpAuthenticationMessage,
} from '../core/cardholder';

interface HostedFormReadyMessage {
  type: 'cardrail:ready';
}

interface HostedFormTokenMessage {
  type: 'cardrail:token';
  token: {
    id: string;
    last4: string;
    brand: string;
  };
}

interface HostedFormErrorMessage {
  type: 'cardrail:error';
  message: string;
}

interface HostedFormFilledMessage {
  type: 'cardrail:filled';
}

type HostedFormMessage =
  | HostedFormReadyMessage
  | HostedFormTokenMessage
  | HostedFormErrorMessage
  | HostedFormFilledMessage;

/** How long the hosted form has to say it filled itself in before the shop says it couldn't. */
const FILL_TIMEOUT_MS = 2000;

@Component({
  selector: 'app-shop',
  imports: [RouterLink, CopyButton, DatePipe, OrdersList],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <main class="container">
      <div class="shop-header">
        <div>
          <h1>Railpay demo shop</h1>
          <p class="muted">
            Select items and checkout using test payment cards to see real-time network routing.
          </p>
        </div>
      </div>

      @if (configLoader.loading()) {
        <div class="card loading-card" role="status">
          <p class="muted">Loading shop catalogue…</p>
        </div>
      } @else if (configLoader.error(); as err) {
        <div class="card error-card" role="alert">
          <p class="error-msg">{{ err }}</p>
          <button type="button" class="btn btn-secondary btn-sm" (click)="configLoader.reload()">
            Retry loading shop
          </button>
        </div>
      } @else if (configLoader.value(); as cfg) {
        <div class="shop-layout">
          <!-- Left Column: Checkout Section and Orders -->
          <div class="checkout-column">
            <!-- Product selection card -->
            <section class="card" aria-labelledby="heading-items">
              <h2 id="heading-items" class="card-title">1. Select products</h2>

              <div class="field">
                <label for="product-select">Product</label>
                <select
                  id="product-select"
                  [value]="selectedProductId()"
                  (change)="onProductChange($event)"
                >
                  @for (prod of cfg.products; track prod.id) {
                    <option [value]="prod.id">
                      {{ prod.name }} &mdash; {{ formatMoney(prod.priceCents) }}
                    </option>
                  }
                </select>
              </div>

              <div class="field">
                <label for="quantity-select">Quantity (1 to 5)</label>
                <select
                  id="quantity-select"
                  [value]="quantity()"
                  (change)="onQuantityChange($event)"
                >
                  <option [value]="1">1</option>
                  <option [value]="2">2</option>
                  <option [value]="3">3</option>
                  <option [value]="4">4</option>
                  <option [value]="5">5</option>
                </select>
              </div>

              <div class="order-summary">
                <span class="muted">Total due</span>
                <span class="total-amount mono num">{{ formatMoney(totalCents()) }}</span>
              </div>
            </section>

            <!-- Card payment card -->
            <section class="card checkout-card" aria-labelledby="heading-payment">
              <div class="payment-title-row">
                <h2 id="heading-payment" class="card-title">2. Card payment</h2>
                <span class="badge">Hosted by Railpay</span>
              </div>

              <div class="security-notice">
                <svg class="notice-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.75" aria-hidden="true">
                  <rect x="3" y="7" width="10" height="7" rx="1.5" />
                  <path d="M5 7V4.5a3 3 0 0 1 6 0V7" />
                </svg>
                <span>
                  Card details go directly to Railpay and never touch the shop's servers.
                </span>
              </div>

              <div class="fill-row">
                <button
                  type="button"
                  class="btn btn-secondary btn-sm fill-btn"
                  [disabled]="!canFill()"
                  (click)="fillTestCard()"
                >
                  <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <rect x="1.5" y="3.5" width="13" height="9" rx="1.5" />
                    <path d="M1.5 6.5h13M4 10h3" />
                  </svg>
                  Fill test card
                </button>
                @if (defaultFillCard(); as fc) {
                  <span class="faint small">{{ fc.outcome }}</span>
                }
              </div>
              <p class="sr-only" aria-live="polite">{{ fillNotice() }}</p>
              @if (fillError()) {
                <div class="inline-error" role="alert"><p class="small">{{ fillError() }}</p></div>
              }

              <!-- Hosted Iframe Container -->
              <div class="iframe-box">
                @if (iframeUrl()) {
                  <iframe
                    #cardIframe
                    [src]="iframeUrl()"
                    title="Railpay hosted card input form"
                    class="card-iframe"
                    [class.loaded]="iframeReady()"
                    allow="payment"
                  ></iframe>
                }
                @if (!iframeReady()) {
                  <div class="iframe-placeholder" role="status">
                    <p class="muted small">Loading secure card form…</p>
                  </div>
                }
              </div>

              <!-- Action buttons & status -->
              <div class="checkout-actions">
                <button
                  type="button"
                  class="btn btn-pay"
                  [disabled]="!canPay()"
                  (click)="pay()"
                >
                  @if (paying()) {
                    Processing payment…
                  } @else {
                    Pay {{ formatMoney(totalCents()) }}
                  }
                </button>
              </div>

              <!-- Payment Errors -->
              @if (checkoutError()) {
                <div class="card-error-notice" role="alert" aria-live="assertive">
                  <p class="error-msg">{{ checkoutError() }}</p>
                  @if (canRetryCurrentOrder()) {
                    <p class="small muted">
                      You can safely retry payment; your order ID is preserved.
                    </p>
                  }
                </div>
              }

              <!-- Definite Outcome Alert -->
              @if (paymentOutcome(); as p) {
                <div
                  #outcomeCard
                  tabindex="-1"
                  class="outcome-card"
                  [class.outcome-approved]="p.status === 'captured' || p.status === 'authorised'"
                  [class.outcome-declined]="p.status === 'declined' || p.status === 'failed'"
                  [class.outcome-unknown]="p.status === 'unknown' || p.status === 'reversed' || p.status === 'voided' || p.status === 'requires_action'"
                  role="status"
                  aria-live="polite"
                >
                  <div class="outcome-header">
                    <span class="outcome-badge">
                      {{ formatStatus(p.status) }}
                    </span>
                    <span class="outcome-time mono small">{{ p.createdAt | date: 'mediumTime' }}</span>
                  </div>

                  <div class="outcome-content">
                    @if (p.status === 'captured' || p.status === 'authorised') {
                      <p>
                        Authorisation code:
                        <strong class="mono">{{ p.authCode || 'Approved' }}</strong>
                      </p>
                    } @else if (p.status === 'requires_action') {
                      <p>
                        Waiting for the cardholder to confirm with Kestrel Bank.
                      </p>
                      <div class="step-up-actions">
                        <button
                          type="button"
                          class="btn btn-sm"
                          (click)="resumeChallenge(p)"
                        >
                          Continue
                        </button>
                        <a
                          routerLink="/card"
                          target="_blank"
                          rel="noopener"
                          class="btn btn-secondary btn-sm"
                        >
                          Open Kestrel Bank app &rarr;
                        </a>
                      </div>
                    } @else if (p.status === 'declined') {
                      <p>
                        Reason:
                        <strong>{{ p.declineReason || 'Transaction declined by card issuer' }}</strong>
                      </p>
                    } @else if (p.status === 'reversed') {
                      <p>The network didn't answer in time, so it was reversed. You were not charged.</p>
                    } @else if (p.status === 'voided') {
                      <p>The payment was voided. You were not charged.</p>
                    } @else if (p.status === 'unknown') {
                      <p>The network didn't answer in time. It is being reversed; you won't be charged.</p>
                    } @else {
                      <p>The payment could not be completed.</p>
                    }

                    <div class="outcome-trace-cta">
                      <a [routerLink]="['/trace', p.reference]" class="btn btn-trace">
                        Watch this payment's journey &rarr;
                      </a>
                    </div>
                  </div>
                </div>
              }
            </section>

            <!-- Your orders section -->
            <app-orders-list #ordersList />
          </div>

          <!-- Right Column: What Railpay told the shop and Test cards -->
          <div class="helper-column">
            <!-- Small panel: What Railpay told the shop -->
            <aside class="card webhooks-card" aria-labelledby="heading-webhooks">
              <div class="webhooks-header">
                <h2 id="heading-webhooks" class="card-title">What Railpay told the shop</h2>
                <span class="badge" title="Refreshes every 5 seconds">Live 5s</span>
              </div>
              <p class="muted small webhook-explainer">
                Railpay signs each of these; the shop checks the signature before believing it.
              </p>

              @if (webhooks().length === 0) {
                <p class="muted small">Waiting for webhooks from Railpay…</p>
              } @else {
                <div class="webhooks-list" role="feed" aria-label="Webhooks received from Railpay">
                  @for (ev of webhooks(); track ev.id) {
                    <div class="webhook-item">
                      <div class="webhook-item-top">
                        <span class="webhook-type">{{ eventTitle(ev.type) }}</span>
                        <span class="mono small faint">{{ ev.createdAt | date: 'mediumTime' }}</span>
                      </div>
                      @if (eventAmt(ev); as amt) {
                        <div class="webhook-item-bottom">
                          <span class="mono num small">{{ formatMoney(amt) }}</span>
                        </div>
                      }
                    </div>
                  }
                </div>
              }
            </aside>

            <!-- Try a Test Card Helper -->
            <aside class="card helper-card" aria-labelledby="heading-test-cards">
              <div class="helper-header">
                <h2 id="heading-test-cards" class="card-title">Try a test card</h2>
                <a routerLink="/test-cards" class="small">All cards &rarr;</a>
              </div>
              <p class="muted small">
                Copy and paste test numbers directly into the hosted form to simulate different issuer outcomes:
              </p>

              @if (cardsLoader.loading()) {
                <p class="muted small">Loading test cards…</p>
              } @else if (cardsLoader.error(); as err) {
                <div class="inline-error" role="alert">
                  <p class="small">{{ err }}</p>
                  <button type="button" class="btn btn-secondary btn-sm" (click)="cardsLoader.reload()">
                    Retry
                  </button>
                </div>
              } @else if (cardsLoader.value(); as cards) {
                <div class="cards-list">
                  @for (card of cards; track card.number) {
                    <div class="test-card-item">
                      <div class="test-card-head">
                        <span class="card-kind-badge">{{ card.kind }}</span>
                        <span class="card-outcome-desc">{{ card.outcome }}</span>
                        <button
                          type="button"
                          class="btn btn-quiet btn-sm use-card-btn"
                          [disabled]="!canFill()"
                          (click)="fillTestCard(card)"
                          [attr.aria-label]="'Fill the card form with ' + formatCard(card.number) + ': ' + card.outcome"
                        >
                          Use
                        </button>
                      </div>

                      <div class="card-digits-row">
                        <span class="card-digits mono">{{ formatCard(card.number) }}</span>
                        <app-copy-button
                          [textToCopy]="card.number"
                          fieldName="card number"
                        />
                      </div>

                      <div class="card-sub-digits">
                        <div class="sub-digit-item">
                          <span class="faint small">Exp:</span>
                          <span class="mono">{{ card.expiry }}</span>
                          <app-copy-button
                            [textToCopy]="card.expiry"
                            fieldName="expiry"
                          />
                        </div>

                        <div class="sub-digit-item">
                          <span class="faint small">CVV:</span>
                          <span class="mono">{{ card.cvv2 }}</span>
                          <app-copy-button
                            [textToCopy]="card.cvv2"
                            fieldName="security code"
                          />
                        </div>
                      </div>
                    </div>
                  }
                </div>
              }
            </aside>
          </div>
        </div>
      }

      <!-- Step-up Challenge Modal Dialog -->
      @if (showChallengeModal()) {
        <div class="modal-backdrop" (click)="cancelChallenge()">
          <div
            #challengeDialog
            class="modal-dialog"
            role="dialog"
            aria-modal="true"
            aria-labelledby="challenge-dialog-title"
            (click)="$event.stopPropagation()"
            (keydown)="onChallengeKeydown($event)"
            tabindex="-1"
          >
            <div class="modal-header">
              <h2 id="challenge-dialog-title" class="modal-title">Confirm with your bank</h2>
              <button
                #challengeCancelBtn
                type="button"
                class="btn btn-secondary btn-sm"
                (click)="cancelChallenge()"
                aria-label="Cancel confirmation"
              >
                Cancel
              </button>
            </div>

            <div class="challenge-layout">
              <div class="challenge-iframe-box">
                @if (challengeIframeUrl(); as url) {
                  <iframe
                    #challengeIframe
                    [src]="url"
                    title="Confirm with your bank"
                    class="challenge-iframe"
                    allow="payment"
                  ></iframe>
                }
                @if (confirmingChallenge()) {
                  <div class="challenge-overlay" role="status">
                    <span class="spinner" aria-hidden="true"></span>
                    <p class="overlay-text">Confirming with Kestrel Bank…</p>
                  </div>
                }
              </div>

              <aside class="challenge-hint-col">
                <div class="hint-card">
                  <p class="hint-title">Your code is in the Kestrel Bank app</p>
                  <p class="muted small">
                    Approve this payment or check your one-time code in the app.
                  </p>
                  <a
                    routerLink="/card"
                    target="_blank"
                    rel="noopener"
                    class="btn btn-secondary btn-sm hint-btn"
                  >
                    Open Kestrel Bank app &rarr;
                  </a>
                </div>
              </aside>
            </div>
          </div>
        </div>
      }
    </main>
  `,
  styles: `
    .shop-header { margin: 16px 0 24px; }
    .shop-layout { display: grid; grid-template-columns: 1fr; gap: 24px; }
    @media (min-width: 900px) { .shop-layout { grid-template-columns: 1.15fr 0.85fr; } }
    .checkout-column, .helper-column { display: flex; flex-direction: column; gap: 20px; }
    .card-title { font-size: 1.05rem; margin-bottom: 4px; }
    .payment-title-row { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
    .order-summary { display: flex; justify-content: space-between; align-items: center; padding-top: 16px; margin-top: 16px; border-top: 1px solid var(--line); }
    .total-amount { font-size: 1.25rem; font-weight: 600; }
    .security-notice { display: flex; align-items: center; gap: 8px; padding: 10px 12px; background-color: var(--surface-subtle); border-radius: var(--radius-sm); font-size: 0.8125rem; color: var(--ink-muted); margin-bottom: 16px; }
    .notice-icon { width: 14px; height: 14px; flex-shrink: 0; color: var(--accent); }
    .iframe-box { position: relative; min-height: 248px; border: 1px solid var(--line); border-radius: var(--radius-sm); background-color: var(--surface-subtle); overflow: hidden; }
    .card-iframe { width: 100%; height: 248px; border: none; display: block; opacity: 0; transition: opacity var(--duration-fast) var(--ease-out); }
    .card-iframe.loaded { opacity: 1; }
    .iframe-placeholder { position: absolute; inset: 0; display: flex; align-items: center; justify-content: center; background-color: var(--surface-subtle); }
    .checkout-actions { margin-top: 16px; }
    .btn-pay { width: 100%; }
    .card-error-notice { margin-top: 14px; padding: 12px; background-color: var(--status-declined-bg); border: 1px solid var(--status-declined); border-radius: var(--radius-sm); color: var(--status-declined); }
    .error-msg { font-weight: 500; margin-bottom: 4px; }
    .error-text { color: var(--status-declined); }
    .outcome-card { margin-top: 20px; padding: 16px; border-radius: var(--radius); border: 1px solid var(--line); }
    .outcome-approved { background-color: var(--status-approved-bg); border-color: var(--status-approved); color: var(--status-approved); }
    .outcome-declined { background-color: var(--status-declined-bg); border-color: var(--status-declined); color: var(--status-declined); }
    .outcome-unknown { background-color: var(--status-unknown-bg); border-color: var(--status-unknown); color: var(--status-unknown); }
    .outcome-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; }
    .outcome-badge { font-size: 0.8125rem; font-weight: 600; text-transform: uppercase; letter-spacing: 0.05em; }
    .outcome-content p { color: var(--ink); margin-bottom: 14px; }
    .step-up-actions { display: flex; gap: 8px; align-items: center; margin-bottom: 14px; flex-wrap: wrap; }
    .outcome-trace-cta { margin-top: 12px; }
    .btn-trace { background-color: var(--ink); color: var(--bg); font-weight: 600; width: 100%; }
    .btn-trace:hover { background-color: var(--ink-muted); color: var(--bg); }
    .webhooks-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px; }
    .webhook-explainer { margin-bottom: 12px; }
    .webhooks-list { display: flex; flex-direction: column; gap: 8px; max-height: 320px; overflow-y: auto; }
    .webhook-item { padding: 8px 10px; background-color: var(--surface-subtle); border: 1px solid var(--line); border-radius: var(--radius-sm); display: flex; flex-direction: column; gap: 2px; }
    .webhook-item-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
    .webhook-type { font-weight: 500; font-size: 0.8125rem; color: var(--ink); }
    .helper-header { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 8px; }
    .cards-list { display: flex; flex-direction: column; gap: 12px; margin-top: 14px; }
    .test-card-item { padding: 12px; background-color: var(--surface-subtle); border: 1px solid var(--line); border-radius: var(--radius-sm); display: flex; flex-direction: column; gap: 8px; }
    .test-card-head { display: flex; align-items: center; gap: 8px; }
    .card-kind-badge { font-size: 0.6875rem; font-weight: 600; padding: 2px 6px; background-color: var(--line); border-radius: var(--radius-sm); color: var(--ink); }
    .card-outcome-desc { font-size: 0.75rem; color: var(--ink-muted); font-weight: 500; }
    .card-digits-row { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
    .card-digits { font-size: 0.875rem; font-weight: 600; color: var(--ink); letter-spacing: 0.04em; }
    .card-sub-digits { display: flex; align-items: center; gap: 16px; font-size: 0.8125rem; }
    .sub-digit-item { display: flex; align-items: center; gap: 6px; }
    .fill-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
    .fill-btn svg { width: 16px; height: 16px; flex-shrink: 0; }
    .use-card-btn { margin-left: auto; flex-shrink: 0; }
    .outcome-card:focus { outline: none; }
    .outcome-card:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; }

    /* Modal dialog */
    .modal-backdrop {
      position: fixed;
      inset: 0;
      background: rgba(15, 23, 42, 0.65);
      z-index: 100;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 16px;
    }
    .modal-dialog {
      background: var(--surface);
      border: 1px solid var(--line-strong);
      border-radius: var(--radius-lg);
      width: 100%;
      max-width: 780px;
      max-height: calc(100dvh - 32px);
      overflow-y: auto;
      padding: 20px;
      box-shadow: var(--shadow-panel);
    }
    .modal-header {
      display: flex;
      justify-content: space-between;
      align-items: center;
      margin-bottom: 16px;
    }
    .modal-title {
      font-size: 1.15rem;
      margin: 0;
    }
    .challenge-layout {
      display: grid;
      grid-template-columns: 1fr;
      gap: 16px;
    }
    @media (min-width: 720px) {
      .challenge-layout {
        grid-template-columns: 1fr 220px;
      }
    }
    .challenge-iframe-box {
      position: relative;
      height: 420px;
      border: 1px solid var(--line);
      border-radius: var(--radius-sm);
      overflow: hidden;
      background-color: var(--surface-subtle);
    }
    .challenge-iframe {
      width: 100%;
      height: 420px;
      border: none;
      display: block;
    }
    .challenge-overlay {
      position: absolute;
      inset: 0;
      background-color: color-mix(in srgb, var(--surface) 94%, transparent);
      color: var(--ink);
      display: flex;
      flex-direction: column;
      gap: 12px;
      align-items: center;
      justify-content: center;
      animation: overlayIn var(--duration-fast) var(--ease-out);
    }
    .overlay-text { margin: 0; font-weight: 500; color: var(--ink); }
    @keyframes overlayIn { from { opacity: 0; } to { opacity: 1; } }
    .challenge-hint-col {
      display: flex;
      flex-direction: column;
    }
    .hint-card {
      padding: 16px;
      background-color: var(--surface-subtle);
      border: 1px solid var(--line);
      border-radius: var(--radius-sm);
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .hint-title {
      font-weight: 600;
      font-size: 0.9375rem;
      margin: 0;
      color: var(--ink);
    }
    .hint-btn {
      width: 100%;
      text-align: center;
    }
  `,
})
export class Shop implements OnInit, OnDestroy {
  private readonly api = inject(Api);
  private readonly sanitizer = inject(DomSanitizer);

  @ViewChild('cardIframe') private iframeRef?: ElementRef<HTMLIFrameElement>;
  @ViewChild('ordersList') private ordersList?: OrdersList;
  @ViewChild('challengeIframe') private challengeIframeRef?: ElementRef<HTMLIFrameElement>;
  @ViewChild('challengeDialog') private challengeDialogRef?: ElementRef<HTMLDivElement>;
  @ViewChild('challengeCancelBtn') private challengeCancelBtnRef?: ElementRef<HTMLButtonElement>;
  @ViewChild('outcomeCard') private outcomeCardRef?: ElementRef<HTMLDivElement>;

  private readonly challengeFocus = new FocusReturn();

  protected readonly configLoader = new Loader<ShopConfig>(() => this.api.getShopConfig());
  protected readonly cardsLoader = new Loader<TestCard[]>(() => this.api.getAllTestCards());

  protected readonly selectedProductId = signal<string>('');
  protected readonly quantity = signal<number>(1);
  protected readonly iframeReady = signal<boolean>(false);
  protected readonly iframeVersion = signal<number>(1);
  protected readonly paying = signal<boolean>(false);
  protected readonly checkoutError = signal<string>('');
  protected readonly paymentOutcome = signal<Payment | null>(null);
  protected readonly canRetryCurrentOrder = signal<boolean>(false);

  // Step-up challenge state
  protected readonly showChallengeModal = signal<boolean>(false);
  protected readonly challengeIframeUrl = signal<SafeResourceUrl | null>(null);
  protected readonly activeChallengePayment = signal<Payment | null>(null);
  protected readonly confirmingChallenge = signal<boolean>(false);

  // Fill test card state
  protected readonly filling = signal<boolean>(false);
  protected readonly fillError = signal<string>('');
  protected readonly fillNotice = signal<string>('');
  private fillTimer: ReturnType<typeof setTimeout> | null = null;

  protected readonly defaultFillCard = computed<TestCard | null>(() => pickFillCard(this.cardsLoader.value()));

  protected readonly canFill = computed<boolean>(
    () => this.iframeReady() && !this.paying() && !this.filling() && this.defaultFillCard() !== null,
  );

  // Webhooks state
  protected readonly webhooks = signal<WebhookEvent[]>([]);
  private webhookTimer: ReturnType<typeof setInterval> | null = null;

  private currentOrderId = createOrderId();
  private pendingToken: string | null = null;
  private tokenPromiseResolve: ((token: { id: string }) => void) | null = null;
  private tokenPromiseReject: ((err: Error) => void) | null = null;

  protected readonly iframeUrl = computed<SafeResourceUrl | null>(() => {
    const cfg = this.configLoader.value();
    this.iframeVersion();
    if (!cfg || !cfg.publishableKey) {
      return null;
    }
    const origin = typeof window !== 'undefined' ? window.location.origin : '';
    const src = `/hosted/card-form?key=${encodeURIComponent(cfg.publishableKey)}&origin=${encodeURIComponent(origin)}`;
    return this.sanitizer.bypassSecurityTrustResourceUrl(src);
  });

  protected readonly selectedProduct = computed<Product | null>(() => {
    const cfg = this.configLoader.value();
    if (!cfg || !cfg.products || cfg.products.length === 0) {
      return null;
    }
    const currentId = this.selectedProductId();
    return cfg.products.find((p) => p.id === currentId) ?? cfg.products[0];
  });

  protected readonly totalCents = computed<number>(() => {
    const p = this.selectedProduct();
    if (!p) {
      return 0;
    }
    return p.priceCents * this.quantity();
  });

  protected readonly canPay = computed<boolean>(() => {
    return (
      !this.paying() &&
      this.iframeReady() &&
      this.selectedProduct() !== null &&
      this.quantity() >= 1 &&
      this.quantity() <= 5
    );
  });

  ngOnInit(): void {
    void this.configLoader.reload().then(() => {
      const cfg = this.configLoader.value();
      if (cfg && cfg.products.length > 0) {
        this.selectedProductId.set(cfg.products[0].id);
      }
    });
    this.startWebhookPolling();
  }

  ngOnDestroy(): void {
    this.stopWebhookPolling();
    this.cancelPendingTokenization();
    this.clearFillTimer();
  }

  @HostListener('document:visibilitychange')
  onVisibilityChange(): void {
    if (typeof document === 'undefined') {
      return;
    }
    if (document.visibilityState === 'visible') {
      this.fetchWebhooks();
      if (!this.webhookTimer) {
        this.startWebhookPolling();
      }
    } else {
      this.stopWebhookPolling();
    }
  }

  @HostListener('window:message', ['$event'])
  onWindowMessage(event: MessageEvent): void {
    if (typeof window === 'undefined') {
      return;
    }
    if (event.origin !== window.location.origin) {
      return;
    }

    // Step-up challenge response from Kestrel Bank iframe
    if (
      this.showChallengeModal() &&
      this.challengeIframeRef?.nativeElement?.contentWindow &&
      event.source === this.challengeIframeRef.nativeElement.contentWindow
    ) {
      if (isStepUpAuthenticationMessage(event.data, event.origin, window.location.origin)) {
        void this.handleChallengeMessage();
        return;
      }
    }

    if (this.iframeRef && event.source !== this.iframeRef.nativeElement.contentWindow) {
      return;
    }

    const data = event.data as HostedFormMessage;
    if (!data || typeof data.type !== 'string') {
      return;
    }

    if (data.type === 'cardrail:ready') {
      this.iframeReady.set(true);
    } else if (data.type === 'cardrail:token') {
      if (this.tokenPromiseResolve) {
        this.tokenPromiseResolve(data.token);
        this.tokenPromiseResolve = null;
        this.tokenPromiseReject = null;
      }
    } else if (data.type === 'cardrail:filled') {
      if (this.filling()) {
        this.clearFillTimer();
        this.filling.set(false);
        this.fillError.set('');
        this.fillNotice.set('Test card filled in. Press Pay to check out.');
      }
    } else if (data.type === 'cardrail:error') {
      if (this.tokenPromiseReject) {
        this.tokenPromiseReject(new Error(data.message || 'Tokenisation failed'));
        this.tokenPromiseResolve = null;
        this.tokenPromiseReject = null;
      }
    }
  }

  protected onProductChange(event: Event): void {
    const target = event.target as HTMLSelectElement;
    this.selectedProductId.set(target.value);
  }

  protected onQuantityChange(event: Event): void {
    const target = event.target as HTMLSelectElement;
    const q = Number.parseInt(target.value, 10);
    this.quantity.set(Math.max(1, Math.min(5, Number.isNaN(q) ? 1 : q)));
  }

  protected async pay(): Promise<void> {
    const product = this.selectedProduct();
    if (!product || !this.canPay()) {
      return;
    }

    this.paying.set(true);
    this.checkoutError.set('');
    this.canRetryCurrentOrder.set(false);

    let token = this.pendingToken;
    if (!token) {
      try {
        token = (await this.requestTokenFromIframe()).id;
      } catch (err: unknown) {
        this.checkoutError.set(messageOf(err));
        this.paying.set(false);
        return;
      }
      this.pendingToken = token;
    }

    try {
      const payment = await this.api.checkout({
        product: product.id,
        quantity: this.quantity(),
        token,
        orderId: this.currentOrderId,
      });

      if (payment.status === 'requires_action' && payment.nextAction?.url) {
        this.openChallenge(payment);
        void this.ordersList?.reload();
        this.fetchWebhooks();
        return;
      }

      this.paymentOutcome.set(payment);
      this.startNewOrder();
      void this.ordersList?.reload();
      this.fetchWebhooks();
    } catch (err: unknown) {
      this.checkoutError.set(messageOf(err));
      if (isRetryable(err)) {
        this.canRetryCurrentOrder.set(true);
      } else {
        this.startNewOrder();
      }
    } finally {
      this.paying.set(false);
    }
  }

  protected openChallenge(payment: Payment): void {
    if (!this.showChallengeModal()) {
      this.challengeFocus.capture();
    }
    this.activeChallengePayment.set(payment);
    const origin = typeof window !== 'undefined' ? window.location.origin : '';
    const src = `${payment.nextAction!.url}?origin=${encodeURIComponent(origin)}`;
    this.challengeIframeUrl.set(this.sanitizer.bypassSecurityTrustResourceUrl(src));
    this.showChallengeModal.set(true);
    setTimeout(() => {
      if (this.challengeCancelBtnRef?.nativeElement) {
        this.challengeCancelBtnRef.nativeElement.focus();
      } else if (this.challengeDialogRef?.nativeElement) {
        this.challengeDialogRef.nativeElement.focus();
      }
    }, 50);
  }

  protected cancelChallenge(): void {
    const payment = this.activeChallengePayment();
    this.closeChallenge();
    if (payment) {
      this.paymentOutcome.set(payment);
      void this.ordersList?.reload();
      this.fetchWebhooks();
    }
  }

  /**
   * Closes the step-up dialog and gives focus back to what opened it (the Pay or Continue button). If that has
   * gone (the payment finished), focus goes to the outcome, which says what happened.
   */
  private closeChallenge(): void {
    this.showChallengeModal.set(false);
    setTimeout(() => this.challengeFocus.restore(this.outcomeCardRef?.nativeElement ?? null));
  }

  protected resumeChallenge(payment: Payment): void {
    this.openChallenge(payment);
  }

  protected onChallengeKeydown(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      event.preventDefault();
      this.cancelChallenge();
      return;
    }
    const dialog = this.challengeDialogRef?.nativeElement;
    if (dialog) {
      trapTabKey(event, dialog);
    }
  }

  private async handleChallengeMessage(): Promise<void> {
    const payment = this.activeChallengePayment();
    if (!payment) {
      return;
    }

    this.confirmingChallenge.set(true);
    try {
      const outcome = await confirmPaymentWithRetry(this.api, payment.id, 3, 1000);
      this.closeChallenge();
      this.activeChallengePayment.set(null);
      this.paymentOutcome.set(outcome);
      this.startNewOrder();
      void this.ordersList?.reload();
      this.fetchWebhooks();
    } catch (err: unknown) {
      this.closeChallenge();
      this.checkoutError.set(messageOf(err));
      this.paymentOutcome.set(payment);
      void this.ordersList?.reload();
    } finally {
      this.confirmingChallenge.set(false);
    }
  }

  protected formatStatus(status: string): string {
    return formatPaymentStatus(status);
  }

  protected fetchWebhooks(): void {
    this.api
      .getWebhooks()
      .then((events) => {
        if (Array.isArray(events)) {
          this.webhooks.set(events);
        }
      })
      .catch(() => {
        // Silent catch for background polling
      });
  }

  private startWebhookPolling(): void {
    this.fetchWebhooks();
    if (typeof window !== 'undefined') {
      this.stopWebhookPolling();
      this.webhookTimer = setInterval(() => {
        if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
          this.fetchWebhooks();
        }
      }, 5000);
    }
  }

  private stopWebhookPolling(): void {
    if (this.webhookTimer !== null) {
      clearInterval(this.webhookTimer);
      this.webhookTimer = null;
    }
  }

  private startNewOrder(): void {
    this.currentOrderId = createOrderId();
    this.pendingToken = null;
    this.reloadIframe();
  }

  private requestTokenFromIframe(): Promise<{ id: string }> {
    return new Promise((resolve, reject) => {
      if (!this.iframeRef?.nativeElement.contentWindow) {
        reject(new Error('Hosted card form is not active.'));
        return;
      }

      const timeout = setTimeout(() => {
        if (this.tokenPromiseReject) {
          this.tokenPromiseReject(new Error('Card form tokenisation timed out. Please try again.'));
          this.tokenPromiseResolve = null;
          this.tokenPromiseReject = null;
        }
      }, 15000);
      this.tokenPromiseResolve = (token) => {
        clearTimeout(timeout);
        resolve(token);
      };
      this.tokenPromiseReject = (err) => {
        clearTimeout(timeout);
        reject(err);
      };

      const targetOrigin = window.location.origin;
      this.iframeRef.nativeElement.contentWindow.postMessage(
        { type: 'cardrail:tokenise' },
        targetOrigin,
      );
    });
  }

  private cancelPendingTokenization(): void {
    if (this.tokenPromiseReject) {
      this.tokenPromiseReject(new Error('Payment cancelled.'));
      this.tokenPromiseResolve = null;
      this.tokenPromiseReject = null;
    }
  }

  /**
   * Asks Railpay's hosted form to fill itself in with a test card (the approved one unless another is given). The
   * shop never writes into the form: it sends the public test card numbers and the form types them in itself.
   */
  protected fillTestCard(card?: TestCard): void {
    const chosen = card ?? this.defaultFillCard();
    const frame = this.iframeRef?.nativeElement.contentWindow;
    if (!chosen || !frame || !this.canFill()) {
      return;
    }
    this.filling.set(true);
    this.fillError.set('');
    this.fillNotice.set('');
    this.clearFillTimer();
    this.fillTimer = setTimeout(() => {
      this.fillTimer = null;
      this.filling.set(false);
      this.fillError.set(
        "The card form didn't fill in. Copy a test card's number, expiry and security code into it instead.",
      );
    }, FILL_TIMEOUT_MS);
    frame.postMessage(
      { type: 'cardrail:fill', card: { number: chosen.number, expiry: chosen.expiry, cvc: chosen.cvv2 } },
      window.location.origin,
    );
  }

  private clearFillTimer(): void {
    if (this.fillTimer !== null) {
      clearTimeout(this.fillTimer);
      this.fillTimer = null;
    }
  }

  private reloadIframe(): void {
    this.iframeReady.set(false);
    this.iframeVersion.update((v) => v + 1);
  }

  protected formatMoney(cents: number): string {
    return formatCents(cents);
  }

  protected formatCard(num: string): string {
    return groupCardNumber(num);
  }

  protected eventTitle(type: string): string {
    return formatEventType(type);
  }

  protected eventAmt(ev: WebhookEvent): number | undefined {
    return getEventAmount(ev);
  }
}
