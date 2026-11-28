import { afterEach, describe, expect, it } from 'vitest';
import {
  THEME_STORAGE_KEY,
  ThemeService,
  nextThemePreference,
  parseThemePreference,
  resolveTheme,
} from './theme';

describe('theme preference', () => {
  it('cycles system, light, dark and back', () => {
    expect(nextThemePreference('system')).toBe('light');
    expect(nextThemePreference('light')).toBe('dark');
    expect(nextThemePreference('dark')).toBe('system');
  });

  it('follows the system only when asked to', () => {
    expect(resolveTheme('system', true)).toBe('dark');
    expect(resolveTheme('system', false)).toBe('light');
    expect(resolveTheme('light', true)).toBe('light');
    expect(resolveTheme('dark', false)).toBe('dark');
  });

  it('treats anything unexpected in storage as "follow the system"', () => {
    expect(parseThemePreference('dark')).toBe('dark');
    expect(parseThemePreference('light')).toBe('light');
    expect(parseThemePreference('purple')).toBe('system');
    expect(parseThemePreference(null)).toBe('system');
  });
});

describe('ThemeService', () => {
  afterEach(() => {
    localStorage.removeItem(THEME_STORAGE_KEY);
    document.documentElement.removeAttribute('data-theme');
  });

  it('remembers a chosen theme and sets it on the root element', () => {
    const service = new ThemeService();
    service.set('dark');
    expect(localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark');
    expect(document.documentElement.getAttribute('data-theme')).toBe('dark');

    expect(new ThemeService().preference()).toBe('dark');
  });

  it('forgets the choice when going back to the system theme', () => {
    const service = new ThemeService();
    service.set('light');
    service.set('system');
    expect(localStorage.getItem(THEME_STORAGE_KEY)).toBeNull();
    expect(document.documentElement.hasAttribute('data-theme')).toBe(false);
  });
});
