import { afterEach, describe, expect, it } from 'vitest';
import { FocusReturn, focusableIn, trapTabKey } from './focus-trap';

function tab(shiftKey = false): KeyboardEvent {
  return new KeyboardEvent('keydown', { key: 'Tab', shiftKey, cancelable: true });
}

describe('focus trap', () => {
  afterEach(() => {
    document.body.innerHTML = '';
  });

  function dialog(): { box: HTMLElement; first: HTMLElement; last: HTMLElement } {
    document.body.innerHTML = `
      <button id="opener">Open</button>
      <div id="box" tabindex="-1">
        <button id="first">Close</button>
        <button disabled>Disabled</button>
        <a href="#x" id="last">Link</a>
      </div>`;
    return {
      box: document.getElementById('box')!,
      first: document.getElementById('first')!,
      last: document.getElementById('last')!,
    };
  }

  it('lists only what Tab can reach', () => {
    const { box, first, last } = dialog();
    expect(focusableIn(box)).toEqual([first, last]);
  });

  it('wraps Tab from the last element to the first, and Shift+Tab back', () => {
    const { box, first, last } = dialog();
    last.focus();
    const forward = tab();
    expect(trapTabKey(forward, box)).toBe(true);
    expect(forward.defaultPrevented).toBe(true);
    expect(document.activeElement).toBe(first);

    const back = tab(true);
    expect(trapTabKey(back, box)).toBe(true);
    expect(document.activeElement).toBe(last);
  });

  it('leaves Tab alone between elements in the middle, and ignores other keys', () => {
    const { box, first } = dialog();
    first.focus();
    const forward = tab();
    expect(trapTabKey(forward, box)).toBe(false);
    expect(forward.defaultPrevented).toBe(false);
    expect(trapTabKey(new KeyboardEvent('keydown', { key: 'Enter' }), box)).toBe(false);
  });

  it('pulls focus back in if it has escaped the container', () => {
    const { box, first } = dialog();
    document.getElementById('opener')!.focus();
    trapTabKey(tab(), box);
    expect(document.activeElement).toBe(first);
  });
});

describe('FocusReturn', () => {
  afterEach(() => {
    document.body.innerHTML = '';
  });

  it('puts focus back on the opener', () => {
    document.body.innerHTML = '<button id="opener">Open</button><button id="other">Other</button>';
    const opener = document.getElementById('opener')!;
    opener.focus();
    const ret = new FocusReturn();
    ret.capture();
    document.getElementById('other')!.focus();
    expect(ret.restore()).toBe(opener);
    expect(document.activeElement).toBe(opener);
  });

  it('uses the fallback when the opener has left the page', () => {
    document.body.innerHTML =
      '<button id="opener">Open</button><div id="fallback" tabindex="-1"></div>';
    const opener = document.getElementById('opener')!;
    opener.focus();
    const ret = new FocusReturn();
    ret.capture();
    opener.remove();
    const fallback = document.getElementById('fallback')!;
    expect(ret.restore(fallback)).toBe(fallback);
    expect(document.activeElement).toBe(fallback);
  });
});
