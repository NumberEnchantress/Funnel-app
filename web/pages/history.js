/*
 * The app's History page: the videos played in the app, newest first. A tap plays the video again from
 * where it was left (unless it was finished). Kept by the app only; the logs are not changed by it.
 */
(function () {
  'use strict';
  const { send, h } = window.PAGE;
  const $ = (id) => document.getElementById(id);
  const PAGE_SIZE = 100;

  let items = [];
  let total = 0;
  let done = false;

  function clock(s) {
    s = Math.max(0, Math.floor(s || 0));
    const hh = Math.floor(s / 3600);
    const mm = Math.floor((s % 3600) / 60);
    const ss = String(s % 60).padStart(2, '0');
    return hh ? `${hh}:${String(mm).padStart(2, '0')}:${ss}` : `${mm}:${ss}`;
  }

  /** Where a tap takes you: the point it was left at, or the start if it was (nearly) finished or barely begun. */
  function watchUrl(it) {
    const id = encodeURIComponent(it.videoId);
    const resume = it.position >= 10 && !(it.duration && it.position >= it.duration - 15);
    return `https://m.youtube.com/watch?v=${id}${resume ? `&t=${it.position}s` : ''}`;
  }

  function dayLabel(ts) {
    const d = new Date(ts);
    const today = new Date();
    const yest = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1);
    if (d.toDateString() === today.toDateString()) return 'Today';
    if (d.toDateString() === yest.toDateString()) return 'Yesterday';
    return d.toLocaleDateString(undefined, { weekday: 'long', day: 'numeric', month: 'long', year: 'numeric' });
  }

  function row(it) {
    const url = watchUrl(it);
    const pct = it.duration ? Math.min(100, Math.round((it.position / it.duration) * 100)) : 0;
    const time = new Date(it.lastTs).toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
    const progress = it.duration ? `${clock(it.position)} of ${clock(it.duration)}` : clock(it.position);
    return h('li', { 'data-id': it.videoId },
      h('a', { class: 'thumb', href: url, 'aria-hidden': 'true', tabindex: '-1' },
        h('img', { src: `https://i.ytimg.com/vi/${encodeURIComponent(it.videoId)}/mqdefault.jpg`, alt: '', loading: 'lazy' }),
        it.duration ? h('span', { class: 'len', text: clock(it.duration) }) : null,
        pct ? h('span', { class: 'bar', style: `width:${pct}%` }) : null),
      h('div', { class: 'info' },
        h('a', { class: 'title', href: url, text: it.title || it.videoId }),
        h('div', { class: 'meta', text: [it.channel, `${time} · ${progress}`].filter(Boolean).join(' · ') })),
      h('button', { class: 'x', title: 'Remove from history', 'aria-label': `Remove ${it.title || it.videoId} from history`,
        onclick: () => remove(it.videoId) }, '×'));
  }

  function render() {
    const q = $('q').value.trim().toLowerCase();
    const shown = q ? items.filter((it) => `${it.title || ''} ${it.channel || ''}`.toLowerCase().includes(q)) : items;
    const list = $('list');
    list.replaceChildren();
    let day = '';
    let ul = null;
    for (const it of shown) {
      const label = dayLabel(it.lastTs);
      if (label !== day) {
        day = label;
        list.append(h('h3', { class: 'day', text: label }));
        ul = h('ul', { class: 'hist' });
        list.append(ul);
      }
      ul.append(row(it));
    }
    if (!items.length) list.append(h('p', { class: 'empty muted', text: 'Nothing yet. Videos you play in the app show up here.' }));
    else if (!shown.length) list.append(h('p', { class: 'empty muted', text: done ? 'No matches.' : 'No matches among the videos loaded so far.' }));
    $('summary').textContent = total ? `${total} video${total === 1 ? '' : 's'}` : '';
    $('more').hidden = done;
    $('clear').disabled = !total;
  }

  async function loadMore() {
    const before = items.length ? items[items.length - 1].lastTs : 0;
    const res = await send('history.list', { beforeTs: before, limit: PAGE_SIZE });
    items = items.concat(res.items || []);
    total = res.total || 0;
    done = (res.items || []).length < PAGE_SIZE;
    render();
  }

  async function remove(videoId) {
    await send('history.remove', { videoId });
    items = items.filter((it) => it.videoId !== videoId);
    total = Math.max(0, total - 1);
    render();
  }

  $('q').addEventListener('input', render);
  $('more').addEventListener('click', () => loadMore().catch((e) => alert(e.message)));
  $('clear').addEventListener('click', async () => {
    if (!confirm('Clear the whole history? Your logs are not affected.')) return;
    await send('history.clear');
    items = [];
    total = 0;
    done = true;
    render();
  });

  // Coming back to the page (after playing something) shows it at the top.
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState !== 'visible') return;
    items = [];
    loadMore().catch(() => {});
  });

  window.OTAAT_HISTORY = { watchUrl, clock }; // for tests
  loadMore().catch((e) => {
    $('list').replaceChildren(h('p', { class: 'status err', text: e.message }));
  });
})();
