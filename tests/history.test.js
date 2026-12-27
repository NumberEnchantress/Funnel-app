'use strict';
/* The app's History page (app/src/main/assets/pages/history.html), in jsdom, with a fake app behind it. */
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const { JSDOM } = require('jsdom');

const PAGES = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'pages');
const ANDROID_JS = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'android');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const HOUR = 3600 * 1000;

/** Loads a page with its scripts in order; `answer(msg)` plays the app. */
async function openPage(file, answer, only = null) {
  const html = fs.readFileSync(path.join(PAGES, file), 'utf8').replace(/<script src="[^"]*"><\/script>/g, '');
  const dom = new JSDOM(html, { runScripts: 'outside-only', url: 'https://appassets.androidplatform.net/app/pages/' + file });
  const w = dom.window;
  const sent = [];
  w.confirm = () => true;
  w.alert = () => {};
  w.browser = {
    runtime: {
      sendMessage: async (msg) => {
        sent.push(msg);
        return answer(msg);
      },
      getPlatformInfo: async () => ({ os: 'android' }),
    },
  };
  const scripts = [...fs.readFileSync(path.join(PAGES, file), 'utf8').matchAll(/<script src="([^"]*)"><\/script>/g)].map((m) => m[1]);
  for (const src of scripts) {
    if (src.endsWith('pages-shim.js') || src.endsWith('settings.js')) continue; // the fake browser above stands in
    if (only && !only.some((o) => src.endsWith(o))) continue;
    const p = src.startsWith('../android/') ? path.join(ANDROID_JS, path.basename(src)) : path.join(PAGES, src);
    w.eval(fs.readFileSync(p, 'utf8'));
  }
  await sleep(30);
  return { w, doc: w.document, sent };
}

function fakeHistory(items) {
  let rows = items.slice();
  return (msg) => {
    if (msg.type === 'history.list') {
      const out = rows.filter((r) => !msg.beforeTs || r.lastTs < msg.beforeTs).sort((a, b) => b.lastTs - a.lastTs);
      return { items: out.slice(0, msg.limit), total: rows.length };
    }
    if (msg.type === 'history.remove') {
      rows = rows.filter((r) => r.videoId !== msg.videoId);
      return { ok: true };
    }
    if (msg.type === 'history.clear') {
      rows = [];
      return { ok: true };
    }
    return { ok: true };
  };
}

test('history: newest first, a half-watched video resumes where it was left, a finished one starts over', async () => {
  const now = Date.now();
  const { doc } = await openPage('history.html', fakeHistory([
    { videoId: 'aaaaaaaaaaa', title: 'Old one', channel: 'Chan A', lastTs: now - 2 * HOUR, position: 600, duration: 610 },
    { videoId: 'bbbbbbbbbbb', title: 'New one', channel: 'Chan B', lastTs: now - 1000, position: 125, duration: 1200 },
  ]));
  const titles = [...doc.querySelectorAll('a.title')];
  assert.deepEqual(titles.map((a) => a.textContent), ['New one', 'Old one']);
  assert.equal(titles[0].getAttribute('href'), 'https://m.youtube.com/watch?v=bbbbbbbbbbb&t=125s');
  assert.equal(titles[1].getAttribute('href'), 'https://m.youtube.com/watch?v=aaaaaaaaaaa');
  assert.match(doc.querySelector('.meta').textContent, /Chan B .*2:05 of 20:00/);
  assert.equal(doc.querySelector('.bar').style.width, '10%');
  assert.equal(doc.querySelector('#summary').textContent, '2 videos');
});

test('history: search, remove and clear', async () => {
  const now = Date.now();
  const { w, doc, sent } = await openPage('history.html', fakeHistory([
    { videoId: 'aaaaaaaaaaa', title: 'Fiber optics', channel: 'Science', lastTs: now - 5000, position: 30, duration: 900 },
    { videoId: 'bbbbbbbbbbb', title: 'Bread', channel: 'Cooking', lastTs: now - 1000, position: 0, duration: 300 },
  ]));
  const q = doc.getElementById('q');
  q.value = 'science';
  q.dispatchEvent(new w.Event('input'));
  assert.deepEqual([...doc.querySelectorAll('a.title')].map((a) => a.textContent), ['Fiber optics']);
  q.value = '';
  q.dispatchEvent(new w.Event('input'));

  doc.querySelector('li[data-id="bbbbbbbbbbb"] button.x').click();
  await sleep(20);
  assert.ok(sent.some((m) => m.type === 'history.remove' && m.videoId === 'bbbbbbbbbbb'));
  assert.deepEqual([...doc.querySelectorAll('a.title')].map((a) => a.textContent), ['Fiber optics']);

  doc.getElementById('clear').click();
  await sleep(20);
  assert.ok(sent.some((m) => m.type === 'history.clear'));
  assert.match(doc.getElementById('list').textContent, /Nothing yet/);
});

test('history: pages through older videos', async () => {
  const now = Date.now();
  const many = Array.from({ length: 130 }, (_, i) => ({
    videoId: `vid${String(i).padStart(8, '0')}`, title: `Video ${i}`, lastTs: now - i * 60000, position: 0, duration: 60,
  }));
  const { doc } = await openPage('history.html', fakeHistory(many));
  assert.equal(doc.querySelectorAll('li').length, 100);
  assert.equal(doc.getElementById('more').hidden, false);
  doc.getElementById('more').click();
  await sleep(30);
  assert.equal(doc.querySelectorAll('li').length, 130);
  assert.equal(doc.getElementById('more').hidden, true);
});

test('history: the Logs page links to it, before Settings', async () => {
  const { doc } = await openPage('logs.html', () => ({ ok: true }), ['common.js', 'pages-after.js']);
  const links = [...doc.querySelectorAll('nav.pages a')].map((a) => a.getAttribute('href'));
  assert.deepEqual(links, ['logs.html', 'later.html', 'history.html', 'options.html']);
});
