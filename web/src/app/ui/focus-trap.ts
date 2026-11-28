/** Everything a keyboard can land on inside a dialog, iframes included. */
export const FOCUSABLE_SELECTOR = [
  'a[href]',
  'button:not([disabled])',
  'input:not([disabled])',
  'select:not([disabled])',
  'textarea:not([disabled])',
  'iframe',
  '[tabindex]:not([tabindex="-1"])',
].join(', ');

/** The elements Tab can reach inside a container, in document order (hidden ones left out). */
export function focusableIn(container: HTMLElement): HTMLElement[] {
  return Array.from(container.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR)).filter(
    (el) => !el.hasAttribute('hidden') && el.getAttribute('aria-hidden') !== 'true',
  );
}

/**
 * Keeps Tab and Shift+Tab inside a container: from the last element Tab goes to the first, and back. Call it from
 * the container's keydown handler. Returns true if it moved focus.
 */
export function trapTabKey(event: KeyboardEvent, container: HTMLElement): boolean {
  if (event.key !== 'Tab') {
    return false;
  }
  const items = focusableIn(container);
  if (items.length === 0) {
    event.preventDefault();
    container.focus();
    return true;
  }
  const first = items[0];
  const last = items[items.length - 1];
  const active = document.activeElement;
  const outside = !active || !container.contains(active);
  if (event.shiftKey && (active === first || active === container || outside)) {
    event.preventDefault();
    last.focus();
    return true;
  }
  if (!event.shiftKey && (active === last || outside)) {
    event.preventDefault();
    first.focus();
    return true;
  }
  return false;
}

/** Remembers what had focus when a dialog opened, so closing it can put focus back there. */
export class FocusReturn {
  private opener: HTMLElement | null = null;

  /** Call as the dialog opens. */
  capture(): void {
    const active = typeof document !== 'undefined' ? document.activeElement : null;
    this.opener = active instanceof HTMLElement && active !== document.body ? active : null;
  }

  /**
   * Call once the dialog has closed. Focus goes back to the opener if it is still on the page, otherwise to the
   * fallback, if any. Returns the element focused.
   */
  restore(fallback?: HTMLElement | null): HTMLElement | null {
    const target = this.opener?.isConnected ? this.opener : (fallback ?? null);
    this.opener = null;
    target?.focus();
    return target;
  }

  get pending(): boolean {
    return this.opener !== null;
  }
}
