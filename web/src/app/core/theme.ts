import { Injectable, signal } from '@angular/core';

/** What the reader chose: follow the system, or always light or dark. */
export type ThemePreference = 'system' | 'light' | 'dark';

/** Where the choice is kept in this browser. The same key is read by the script in index.html before first paint. */
export const THEME_STORAGE_KEY = 'cardrail-theme';

const ORDER: ThemePreference[] = ['system', 'light', 'dark'];

/** The choice after this one: system, then light, then dark, then back to system. */
export function nextThemePreference(current: ThemePreference): ThemePreference {
  return ORDER[(ORDER.indexOf(current) + 1) % ORDER.length];
}

/** The theme actually shown for a choice, given whether the system prefers dark. */
export function resolveTheme(
  preference: ThemePreference,
  systemPrefersDark: boolean,
): 'light' | 'dark' {
  return preference === 'system' ? (systemPrefersDark ? 'dark' : 'light') : preference;
}

/** Reads a stored choice; anything unexpected (or no storage at all) means "follow the system". */
export function parseThemePreference(stored: string | null | undefined): ThemePreference {
  return stored === 'light' || stored === 'dark' ? stored : 'system';
}

/** The reader's light/dark choice, kept per browser and applied as `data-theme` on the root element. */
@Injectable({ providedIn: 'root' })
export class ThemeService {
  readonly preference = signal<ThemePreference>('system');
  readonly systemPrefersDark = signal(false);

  constructor() {
    if (typeof window === 'undefined') {
      return;
    }
    let stored: string | null = null;
    try {
      stored = window.localStorage.getItem(THEME_STORAGE_KEY);
    } catch {
      // Storage blocked: follow the system for this visit.
    }
    this.preference.set(parseThemePreference(stored));

    const query = window.matchMedia?.('(prefers-color-scheme: dark)');
    if (query) {
      this.systemPrefersDark.set(query.matches);
      query.addEventListener?.('change', (e) => this.systemPrefersDark.set(e.matches));
    }
    this.apply();
  }

  /** The theme currently shown. */
  resolved(): 'light' | 'dark' {
    return resolveTheme(this.preference(), this.systemPrefersDark());
  }

  set(preference: ThemePreference): void {
    this.preference.set(preference);
    try {
      if (preference === 'system') {
        window.localStorage.removeItem(THEME_STORAGE_KEY);
      } else {
        window.localStorage.setItem(THEME_STORAGE_KEY, preference);
      }
    } catch {
      // Storage blocked: the choice lasts until the page is closed.
    }
    this.apply();
  }

  cycle(): void {
    this.set(nextThemePreference(this.preference()));
  }

  private apply(): void {
    if (typeof document === 'undefined') {
      return;
    }
    const root = document.documentElement;
    const preference = this.preference();
    if (preference === 'system') {
      root.removeAttribute('data-theme');
    } else {
      root.setAttribute('data-theme', preference);
    }
  }
}
