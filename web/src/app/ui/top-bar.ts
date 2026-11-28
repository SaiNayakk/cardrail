import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  HostListener,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { NavigationEnd, Router, RouterLink, RouterLinkActive } from '@angular/router';
import { ThemePreference, ThemeService, nextThemePreference } from '../core/theme';

interface NavLink {
  path: string;
  label: string;
}

const NAV_LINKS: NavLink[] = [
  { path: '/shop', label: 'Shop' },
  { path: '/card', label: 'Cardholder app' },
  { path: '/dashboard', label: 'Shop dashboard' },
  { path: '/books', label: 'Books' },
  { path: '/how-it-works', label: 'How it works' },
  { path: '/test-cards', label: 'Test cards' },
  { path: '/traces', label: 'Traces' },
];

const THEME_LABELS: Record<ThemePreference, string> = {
  system: 'System',
  light: 'Light',
  dark: 'Dark',
};

@Component({
  selector: 'app-top-bar',
  imports: [RouterLink, RouterLinkActive],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <header class="header">
      <div class="header-inner">
        <a routerLink="/" class="brand" aria-label="cardrail home">
          <svg class="logo" viewBox="0 0 32 32" fill="none" aria-hidden="true">
            <rect width="32" height="32" rx="7" fill="currentColor" />
            <rect x="6" y="8" width="20" height="16" rx="3" stroke="var(--bg)" stroke-width="2" />
            <line x1="6" y1="13" x2="26" y2="13" stroke="var(--bg)" stroke-width="2" />
            <circle cx="11" cy="18" r="1.5" fill="var(--bg)" />
            <circle cx="16" cy="18" r="1.5" fill="var(--bg)" />
            <circle cx="21" cy="18" r="1.5" fill="var(--bg)" />
          </svg>
          <span class="brand-text">cardrail</span>
        </a>

        <nav class="nav nav-desktop" aria-label="Main navigation">
          @for (link of links; track link.path) {
            <a [routerLink]="link.path" routerLinkActive="active" ariaCurrentWhenActive="page" class="nav-link">{{ link.label }}</a>
          }
        </nav>

        <div class="header-actions">
          <button
            type="button"
            class="icon-btn theme-btn"
            (click)="theme.cycle()"
            [attr.aria-label]="themeButtonLabel()"
            [title]="themeButtonLabel()"
          >
            @switch (theme.preference()) {
              @case ('light') {
                <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" aria-hidden="true">
                  <circle cx="10" cy="10" r="3.5" />
                  <path d="M10 2v1.5M10 16.5V18M2 10h1.5M16.5 10H18M4.3 4.3l1.1 1.1M14.6 14.6l1.1 1.1M4.3 15.7l1.1-1.1M14.6 5.4l1.1-1.1" />
                </svg>
              }
              @case ('dark') {
                <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linejoin="round" aria-hidden="true">
                  <path d="M16.5 12.2A7 7 0 0 1 7.8 3.5a7 7 0 1 0 8.7 8.7Z" />
                </svg>
              }
              @default {
                <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <rect x="2.5" y="3.5" width="15" height="10" rx="1.5" />
                  <path d="M7 16.5h6M10 13.5v3" />
                </svg>
              }
            }
            <span class="theme-text" aria-hidden="true">{{ themeLabel() }}</span>
          </button>

          <button
            #menuButton
            type="button"
            class="icon-btn menu-btn"
            [attr.aria-expanded]="menuOpen()"
            aria-controls="mobile-nav"
            (click)="toggleMenu()"
          >
            <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" aria-hidden="true">
              @if (menuOpen()) {
                <path d="M5 5l10 10M15 5L5 15" />
              } @else {
                <path d="M3 6h14M3 10h14M3 14h14" />
              }
            </svg>
            <span class="menu-text">Menu</span>
          </button>
        </div>
      </div>

      @if (menuOpen()) {
        <nav
          id="mobile-nav"
          class="nav-mobile"
          aria-label="Main navigation"
        >
          @for (link of links; track link.path) {
            <a
              [routerLink]="link.path"
              routerLinkActive="active"
              ariaCurrentWhenActive="page"
              class="nav-link nav-link-mobile"
              (click)="closeMenu(false)"
            >{{ link.label }}</a>
          }
        </nav>
      }
    </header>
    @if (menuOpen()) {
      <div class="menu-scrim" (click)="closeMenu(false)" aria-hidden="true"></div>
    }
  `,
  styles: `
    .header {
      background-color: var(--surface);
      border-bottom: 1px solid var(--line);
      position: sticky;
      top: 0;
      z-index: 20;
    }

    .header-inner {
      max-width: 1080px;
      margin: 0 auto;
      padding: 0 16px;
      height: 56px;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 16px;
    }

    .brand {
      display: inline-flex;
      align-items: center;
      gap: 10px;
      min-height: 44px;
      text-decoration: none;
      color: var(--ink);
      font-weight: 600;
      font-size: 1.125rem;
      letter-spacing: -0.02em;
    }

    .brand:hover {
      color: var(--ink);
    }

    .logo {
      width: 26px;
      height: 26px;
      flex-shrink: 0;
      color: var(--ink);
    }

    .brand-text {
      line-height: 1;
    }

    .nav {
      display: flex;
      align-items: center;
      gap: 4px;
    }

    .nav-desktop {
      display: none;
      margin-left: auto;
    }

    .nav-link {
      padding: 8px 12px;
      border-radius: var(--radius-sm);
      color: var(--ink-muted);
      text-decoration: none;
      font-size: 0.875rem;
      font-weight: 500;
      min-height: 40px;
      display: inline-flex;
      align-items: center;
      white-space: nowrap;
      transition: color var(--duration-fast) var(--ease-out),
                  background-color var(--duration-fast) var(--ease-out);
    }

    .nav-link.active {
      color: var(--accent);
      background-color: var(--accent-soft);
      font-weight: 600;
    }

    .header-actions {
      display: flex;
      align-items: center;
      gap: 4px;
      flex-shrink: 0;
    }

    .icon-btn {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      min-width: 44px;
      min-height: 44px;
      padding: 0 10px;
      border: 1px solid transparent;
      border-radius: var(--radius-sm);
      background: transparent;
      color: var(--ink-muted);
      font-family: inherit;
      font-size: 0.875rem;
      font-weight: 500;
      cursor: pointer;
      -webkit-tap-highlight-color: transparent;
      transition: color var(--duration-fast) var(--ease-out),
                  background-color var(--duration-fast) var(--ease-out);
    }

    .icon-btn:active {
      background-color: var(--surface-subtle);
    }

    .icon-btn svg {
      width: 20px;
      height: 20px;
      flex-shrink: 0;
    }

    .theme-text {
      display: none;
    }

    .menu-btn[aria-expanded='true'] {
      color: var(--ink);
      background-color: var(--surface-subtle);
    }

    .nav-mobile {
      position: absolute;
      top: 100%;
      left: 0;
      right: 0;
      display: flex;
      flex-direction: column;
      gap: 2px;
      padding: 8px 16px 16px;
      background-color: var(--surface);
      border-bottom: 1px solid var(--line);
      max-height: calc(100dvh - 56px);
      overflow-y: auto;
      animation: menuIn var(--duration-fast) var(--ease-out);
    }

    .nav-link-mobile {
      min-height: 48px;
      font-size: 1rem;
      padding: 0 12px;
    }

    .menu-scrim {
      position: fixed;
      inset: 0;
      z-index: 19;
      background-color: rgba(9, 13, 22, 0.4);
      animation: scrimIn var(--duration-fast) var(--ease-out);
    }

    @keyframes menuIn {
      from { opacity: 0; transform: translateY(-4px); }
      to { opacity: 1; transform: translateY(0); }
    }

    @keyframes scrimIn {
      from { opacity: 0; }
      to { opacity: 1; }
    }

    @media (hover: hover) and (pointer: fine) {
      .nav-link:hover,
      .icon-btn:hover {
        color: var(--ink);
        background-color: var(--surface-subtle);
      }

      .nav-link.active:hover {
        color: var(--accent);
        background-color: var(--accent-soft);
      }
    }

    @media (min-width: 960px) {
      .nav-desktop {
        display: flex;
      }

      .menu-btn,
      .nav-mobile,
      .menu-scrim {
        display: none;
      }

      .header-actions {
        margin-left: 4px;
      }
    }

    @media (min-width: 1200px) {
      .theme-text {
        display: inline;
      }
    }
  `,
})
export class TopBar {
  protected readonly theme = inject(ThemeService);
  protected readonly links = NAV_LINKS;
  protected readonly menuOpen = signal(false);

  private readonly menuButton = viewChild<ElementRef<HTMLButtonElement>>('menuButton');
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);

  protected readonly themeLabel = computed(() => THEME_LABELS[this.theme.preference()]);

  protected readonly themeButtonLabel = computed(() => {
    const current = this.theme.preference();
    const shown = current === 'system' ? `System (${this.theme.resolved()})` : THEME_LABELS[current];
    return `Theme: ${shown}. Switch to ${THEME_LABELS[nextThemePreference(current)].toLowerCase()}`;
  });

  constructor() {
    const sub = inject(Router).events.subscribe((e) => {
      if (e instanceof NavigationEnd) {
        this.menuOpen.set(false);
      }
    });
    inject(DestroyRef).onDestroy(() => sub.unsubscribe());
  }

  protected toggleMenu(): void {
    this.menuOpen.update((open) => !open);
  }

  protected closeMenu(returnFocus: boolean): void {
    if (!this.menuOpen()) {
      return;
    }
    this.menuOpen.set(false);
    if (returnFocus) {
      this.menuButton()?.nativeElement.focus();
    }
  }

  @HostListener('document:keydown.escape')
  protected onEscape(): void {
    if (!this.menuOpen()) {
      return;
    }
    const active = document.activeElement;
    this.closeMenu(!active || active === document.body || this.host.nativeElement.contains(active));
  }
}
