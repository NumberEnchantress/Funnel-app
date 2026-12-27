/*
 * Picture-in-picture and background play: the page tells the app what the video is doing, and the app
 * tells the page when it is in picture-in-picture (show only the video) or wants it played / paused (the
 * buttons in the small window and in the notification).
 *
 *   page → app:  { type: 'media.state', watch, playing, ad, width, height, title, channel, position, duration }
 *   app → page:  { type: 'media', action: 'play' | 'pause' | 'toggle' | 'pip' | 'full' | 'seek', on, by }
 */
(function () {
  'use strict';
  const O = globalThis.OTAAT;
  const isWatch = () => location.pathname === '/watch';

  /** The main video: the one in YouTube's player (an ad plays in the same element). */
  function video() {
    return document.querySelector('#movie_player video, .html5-video-player video') || document.querySelector('video');
  }

  function adShowing() {
    const p = document.querySelector('#movie_player, .html5-video-player');
    return !!p && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting'));
  }

  function details() {
    try {
      const d = document.querySelector('#movie_player').getPlayerResponse().videoDetails;
      const v = new URLSearchParams(location.search).get('v') || '';
      if (d && d.videoId === v) return { title: String(d.title || ''), channel: String(d.author || '') };
    } catch (_) {
      /* not ready yet */
    }
    const t = document.title.replace(/\s*-\s*YouTube\s*$/, '');
    return { title: t, channel: '' };
  }

  function state() {
    const v = video();
    const watch = isWatch();
    const playing = !!v && watch && !v.paused && !v.ended;
    const d = watch ? details() : { title: '', channel: '' };
    return {
      type: 'media.state',
      watch,
      videoId: watch ? new URLSearchParams(location.search).get('v') || '' : '',
      playing,
      ad: adShowing(),
      width: (v && v.videoWidth) || 16,
      height: (v && v.videoHeight) || 9,
      title: d.title,
      channel: d.channel,
      // Whole seconds: enough for the notification, and it keeps the messages few.
      position: v && isFinite(v.currentTime) ? Math.floor(v.currentTime) : 0,
      duration: v && isFinite(v.duration) ? Math.floor(v.duration) : 0,
    };
  }

  let last = '';
  let sentAt = 0;
  let sentPosition = 0;
  function report(force) {
    const s = state();
    // Position changes every second: on its own it doesn't make a message, as the notification moves its
    // progress bar by itself. Only a jump (a seek, or a position read too early) is sent again.
    const key = JSON.stringify({ ...s, position: 0 });
    const expected = sentPosition + (JSON.parse(last || '{}').playing ? (Date.now() - sentAt) / 1000 : 0);
    // While it plays, the position is sent every 15 s anyway, so History can resume close to where it stopped.
    const stale = s.playing && Date.now() - sentAt > 15000;
    if (!force && !stale && key === last && Math.abs(s.position - expected) < 3) return;
    last = key;
    sentAt = Date.now();
    sentPosition = s.position;
    browser.post(s);
  }

  for (const ev of ['play', 'playing', 'pause', 'ended', 'loadedmetadata', 'emptied', 'durationchange']) {
    window.addEventListener(ev, (e) => e.target instanceof HTMLVideoElement && report(false), true);
  }
  // Address changes (YouTube's single-page navigation), titles arriving late, ads starting and ending.
  setInterval(() => {
    report(false);
    // Off a video page the sideways layout has nothing to show (the app turns it off too, a moment later).
    if (!isWatch() && document.documentElement.hasAttribute('otaat-full')) full(false);
  }, 1000);

  // ---------------------------------------------------------------- picture-in-picture: the window's size
  // YouTube's player guesses picture-in-picture from the window's size: a window under a third of the
  // screen is taken as one, and the video paused. The app's own small window (and split screen) should
  // play on, so the page is told the window is as large as it has been.
  let wideW = 0;
  let wideH = 0;
  // The browser's own getters, taken before they are replaced below.
  function realGetter(name) {
    const d = Object.getOwnPropertyDescriptor(window, name) || Object.getOwnPropertyDescriptor(Window.prototype, name);
    return d && d.get ? () => d.get.call(window) : null;
  }
  const outerW = realGetter('outerWidth');
  const outerH = realGetter('outerHeight');
  function windowSize() {
    const w = outerW ? outerW() : innerWidth;
    const h = outerH ? outerH() : innerHeight;
    wideW = Math.max(wideW, w, screen.width || 0);
    wideH = Math.max(wideH, h, screen.height || 0);
    // Smaller than half the largest size seen: a small window. Report the large one.
    return w * h < (wideW * wideH) / 2 ? [wideW, wideH] : [w, h];
  }
  try {
    Object.defineProperty(window, 'outerWidth', { configurable: true, get: () => windowSize()[0], set() {} });
    Object.defineProperty(window, 'outerHeight', { configurable: true, get: () => windowSize()[1], set() {} });
  } catch (_) {
    /* not redefinable: YouTube may then pause in picture-in-picture */
  }

  // ---------------------------------------------------------------- background play
  // YouTube's phone site pauses its video when the page is hidden (screen off, another app). With
  // background play on, a page that is playing a video stays "visible" to it: the hidden state and its
  // change event are held back from YouTube while a video plays on a watch page.
  let backgroundPlay = false;
  let heldHidden = false;
  const realHidden = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');
  const realState = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');
  const reallyHidden = () => (realHidden ? realHidden.get.call(document) : false);
  function holdVisible() {
    return backgroundPlay && isWatch() && heldHidden;
  }
  try {
    Object.defineProperty(document, 'hidden', {
      configurable: true,
      get: () => (holdVisible() ? false : reallyHidden()),
    });
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => (holdVisible() ? 'visible' : realState ? realState.get.call(document) : 'visible'),
    });
  } catch (_) {
    /* can't redefine here: background play then stops when the page is hidden */
  }
  document.addEventListener(
    'visibilitychange',
    (e) => {
      const v = video();
      if (reallyHidden()) {
        // Going away while a video plays: keep it playing (YouTube never hears about it).
        heldHidden = backgroundPlay && isWatch() && !!v && !v.paused && !v.ended;
        if (heldHidden) e.stopImmediatePropagation();
      } else if (heldHidden) {
        // Back: YouTube never saw it leave, so it needn't see it come back either.
        heldHidden = false;
        e.stopImmediatePropagation();
      }
    },
    true
  );

  /** Lays the player over the whole window: in picture-in-picture (`otaat-pip`), or sideways (`otaat-full`). */
  function layout(attr, on) {
    const root = document.documentElement;
    if (on === root.hasAttribute(attr)) return;
    if (on) {
      root.setAttribute(attr, '');
      window.scrollTo(0, 0);
    } else {
      root.removeAttribute(attr);
    }
    // YouTube sizes its video from the player's box: let it measure again.
    window.dispatchEvent(new Event('resize'));
  }
  const pip = (on) => layout('otaat-pip', on);
  const full = (on) => layout('otaat-full', on);

  /** YouTube's player, when its API is there: going through it keeps its own buttons and state in step. */
  function player() {
    const p = document.querySelector('#movie_player');
    return p && typeof p.playVideo === 'function' && typeof p.pauseVideo === 'function' ? p : null;
  }
  function play(v) {
    const p = player();
    if (p) p.playVideo();
    else if (v) v.play().catch(() => {});
  }
  function pause(v) {
    const p = player();
    if (p) p.pauseVideo();
    else if (v) v.pause();
  }

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || msg.type !== 'media') return;
    const v = video();
    switch (msg.action) {
      case 'pip':
        pip(!!msg.on);
        break;
      case 'full':
        full(!!msg.on);
        break;
      case 'config':
        backgroundPlay = !!msg.backgroundPlay;
        if (msg.pip !== undefined) pip(!!msg.pip);
        if (msg.full !== undefined) full(!!msg.full);
        break;
      case 'play':
        if (v && v.paused) play(v);
        break;
      case 'pause':
        if (v && !v.paused) pause(v);
        break;
      case 'toggle':
        if (v) {
          if (v.paused) play(v);
          else pause(v);
        }
        break;
      case 'seek':
        if (v && isFinite(v.duration) && !adShowing()) {
          const to = Math.max(0, Math.min(v.duration - 1, v.currentTime + Number(msg.by || 0)));
          const p = document.querySelector('#movie_player');
          if (p && typeof p.seekTo === 'function') p.seekTo(to, true);
          else v.currentTime = to;
        }
        break;
      case 'report':
        last = '';
        report(true);
        break;
      default:
        break;
    }
    setTimeout(() => report(true), 50);
  });

  // Tests only.
  if (O) O.media = { state, pip, held: () => heldHidden, windowSize };
})();
