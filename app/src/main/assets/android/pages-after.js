/* After the extension's common.js: exports are saved through Android's "save as" screen. */
(function () {
  'use strict';
  window.PAGE.download = (filename, text, mime) => {
    window.PAGE.send('export', { filename: String(filename), text: String(text), mime: String(mime || 'text/plain') }).catch((e) => alert(e.message));
  };
  // The app's pages link to each other; "Settings" is the app's own page.
  document.documentElement.classList.add('android', 'app');
  const style = document.createElement('style');
  style.textContent = [
    '.desktop-only { display: none !important; }',
    'html.app .page { padding-bottom: 32px; }',
  ].join(' ');
  document.head.append(style);
  // The extension's Logs and Later pages don't know the app's History page: it goes before Settings.
  const nav = document.querySelector('nav.pages');
  if (nav && !nav.querySelector('a[href="history.html"]')) {
    const link = document.createElement('a');
    link.href = 'history.html';
    link.textContent = 'History';
    nav.insertBefore(link, nav.querySelector('a[href="options.html"]'));
  }
})();
