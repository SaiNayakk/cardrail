// Applies the reader's remembered light/dark choice before the app starts, so the page doesn't flash the other
// theme. The app's ThemeService reads and writes the same key.
(function () {
  try {
    var stored = localStorage.getItem('cardrail-theme');
    if (stored === 'light' || stored === 'dark') {
      document.documentElement.setAttribute('data-theme', stored);
    }
  } catch (e) {
    // Storage blocked: follow the system theme.
  }
})();
