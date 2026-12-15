#!/usr/bin/env node
/*
 * Chiroot playback harness — runs the REAL app/src/main/assets/mediabridge.js
 * against a model of the Chiroot site player (Main.html) and asserts what the
 * native app is told, and what the page does, for every transport command.
 *
 * Why a model instead of a browser: the bridge only ever talks to
 *  - the page's <audio id="audio"> element (play/pause/ended/loadstart events),
 *  - the page's own player API window.__chirootPlayerNav,
 *  - the page's own controls #btn-play (a toggle), #btn-next, #btn-prev, and
 *  - window.ChirootNative.mediaState(playing, title, artist).
 * The model below reproduces exactly those semantics, including the ones that
 * matter for the bugs this harness guards:
 *   - play() on an element without a source rejects (as browsers do),
 *   - the page keeps its own `isPlaying` flag and #btn-play toggles on it
 *     (Main.html: safeOn(playBtn, 'click', () => isPlaying ? pause() : play())),
 *   - a native pause that bypasses the page leaves `isPlaying` stale, so the
 *     page's next Play tap pauses instead of playing ("Play does nothing").
 *
 * Usage: node tools/bridge-harness/run.js [--verbose]
 */

'use strict';

const fs = require('fs');
const path = require('path');

const VERBOSE = process.argv.includes('--verbose');
const BRIDGE_PATH = process.env.CHIROOT_BRIDGE
  ? path.resolve(process.env.CHIROOT_BRIDGE)
  : path.join(__dirname, '..', '..', 'app', 'src', 'main', 'assets', 'mediabridge.js');

let failures = 0;
let checks = 0;

function ok(condition, label, detail) {
  checks++;
  if (condition) {
    console.log('  PASS  ' + label);
  } else {
    failures++;
    console.log('  FAIL  ' + label + (detail ? '\n        ' + detail : ''));
  }
}

function note(message) {
  console.log('  ..    ' + message);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/* ------------------------------------------------------------------ DOM ---- */

class Element {
  constructor(tag, attrs) {
    this.tagName = tag;
    this.attrs = attrs || {};
    this.listeners = {};
    this.paused = tag === 'AUDIO';
    this.ended = false;
    this.currentTime = 0;
    this.muted = false;
    this.srcObject = null;
    this.offsetParent = {};
    this._switchingSource = false;
    this.onclick = null;
    this.textContent = '';
  }

  getAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attrs, name) ? String(this.attrs[name]) : null;
  }

  setAttribute(name, value) {
    this.attrs[name] = String(value);
  }

  removeAttribute(name) {
    delete this.attrs[name];
  }

  getClientRects() {
    return [{}];
  }

  click() {
    if (typeof this.onclick === 'function') {
      this.onclick();
    }
  }

  addEventListener() { /* not used by the bridge on controls */ }
}

function createDocument() {
  const nodes = new Map();
  const listeners = {};

  const audio = new Element('AUDIO', { id: 'audio' });
  nodes.set('audio', audio);

  // The site's own now-playing labels (Main.html: #song-title / #artist-name).
  const songTitle = new Element('H1', { id: 'song-title' });
  const artistName = new Element('P', { id: 'artist-name' });
  songTitle.textContent = 'No record loaded';
  artistName.textContent = 'Tap + Add Music';
  nodes.set('song-title', songTitle);
  nodes.set('artist-name', artistName);

  /* Media element semantics: play() on an element with no source rejects (as
     browsers do, NotSupportedError), and play/pause bubble to the document's
     capturing listeners the way media events do in Chromium. */
  audio.play = function play() {
    if (!audio.getAttribute('src')) {
      return Promise.reject(new Error('NotSupportedError: no supported source'));
    }
    if (audio.paused) {
      audio.paused = false;
      audio.ended = false;
      doc.fire('play', audio);
      doc.fire('playing', audio);
    }
    return Promise.resolve();
  };

  audio.pause = function pause() {
    if (!audio.paused) {
      audio.paused = true;
      doc.fire('pause', audio);
    }
  };

  const doc = {
    title: 'Chiroot',
    readyState: 'complete',
    visibilityState: 'visible',
    hidden: false,
    documentElement: new Element('HTML'),
    body: new Element('BODY'),

    querySelectorAll(selector) {
      const found = [];
      String(selector).split(',').forEach((part) => {
        const tag = part.trim().toUpperCase();
        if (tag === 'AUDIO') found.push(audio);
      });
      return found;
    },

    getElementById(id) {
      return nodes.get(id) || null;
    },

    addEventListener(type, fn) {
      (listeners[type] = listeners[type] || []).push(fn);
    },

    /* Capturing listeners on document receive media events from descendants,
       which is how the bridge listens (no-bubble media events). */
    fire(type, target) {
      (listeners[type] || []).forEach((fn) => fn({ type, target }));
    },
  };

  return { doc, audio, nodes, songTitle, artistName };
}

/* ------------------------------------------------------- site model -------- */

function createSite(doc, audio, native, labels, navigator) {
  const tracks = [
    { id: 'day-1', title: 'Day 1', artist: 'Honne', duration: 214.5 },
    { id: 'hymn-for-the-weekend', title: 'Hymn for the Weekend', artist: 'Coldplay', duration: 258.0 },
  ];
  const state = { index: 0, isPlaying: false, toast: '', loads: 0 };

  const buttons = {};
  ['btn-play', 'btn-next', 'btn-prev', 'btn-stop'].forEach((id) => {
    buttons[id] = new Element('BUTTON', { id });
    buttons[id].offsetParent = {};
  });

  function setAudioSource(src) {
    audio._switchingSource = true;
    audio.pause();
    audio.setAttribute('src', src);
    audio.currentTime = 0;
    Promise.resolve().then(() => setTimeout(() => { audio._switchingSource = false; }, 60));
  }

  /* Main.html updates #song-title / #artist-name and navigator.mediaSession
     .metadata when a track is loaded - the bridge reads exactly these. */
  function publishTrackInfo(track) {
    labels.songTitle.textContent = track.title;
    labels.artistName.textContent = track.artist;
    audio.duration = track.duration;
    if (navigator) {
      navigator.mediaSession.metadata = { title: track.title, artist: track.artist, album: 'Chiroot' };
    }
  }

  function play() {
    if (!tracks.length) {
      state.toast = 'Crate kosong - Add Music dulu ya!';
      return;
    }
    state.isPlaying = true;
    const promise = audio.play();
    if (promise && typeof promise.catch === 'function') {
      promise.catch(() => {
        state.isPlaying = false;
        state.toast = 'Lost connection, pls try again later';
      });
    }
  }

  function pause() {
    audio.pause();
    state.isPlaying = false;
  }

  function loadTrack(index, autoPlay) {
    state.index = ((index % tracks.length) + tracks.length) % tracks.length;
    state.loads++;
    const track = tracks[state.index];
    setAudioSource('https://www.chiroot.my.id/audio/' + track.id + '.mp3');
    publishTrackInfo(track);
    // Main.html keeps document.title static ("Chiroot") - it is never the track.
    doc.title = 'Chiroot';
    if (autoPlay) {
      play();
    }
  }

  const nextTrack = () => loadTrack(state.index + 1, true);
  const prevTrack = () => loadTrack(state.index - 1, true);

  // Main.html: safeOn(playBtn,'click', () => isPlaying ? pause() : play())
  buttons['btn-play'].onclick = () => (state.isPlaying ? pause() : play());
  buttons['btn-next'].onclick = nextTrack;
  buttons['btn-prev'].onclick = prevTrack;
  buttons['btn-stop'].onclick = pause;

  const window = {
    ChirootNative: {
      mediaState: (playing, title, artist, positionMs, durationMs) =>
        native.push({ playing, title, artist, positionMs, durationMs }),
    },
    __chirootPlayerNav: {
      next: nextTrack,
      prev: prevTrack,
      togglePlay: () => (state.isPlaying ? pause() : play()),
      unlock: () => {},
    },
    addEventListener() {},
    dispatchEvent() {},
  };

  /** Registers the site's controls on the shared document node map. */
  function installControls(nodeMap) {
    Object.keys(buttons).forEach((id) => nodeMap.set(id, buttons[id]));
  }

  return { state, buttons, tracks, loadTrack, play, pause, window, installControls };
}

/* ------------------------------------------------------------- bridge ------ */

function loadBridge() {
  const source = fs.readFileSync(BRIDGE_PATH, 'utf8');
  if (!source.includes('__chirootBridgeInstalled')) {
    throw new Error('mediabridge.js does not look like the Chiroot bridge');
  }
  return source;
}

function boot(options) {
  const { doc, audio, nodes, songTitle, artistName } = createDocument();
  const reports = [];
  const navigator = { mediaSession: { metadata: null } };
  const site = createSite(doc, audio, reports, { songTitle, artistName }, navigator);
  site.installControls(nodes);

  const sandbox = {
    window: site.window,
    document: doc,
    navigator,
    setTimeout,
    clearTimeout,
    KeyboardEvent: function KeyboardEvent(type, init) {
      this.type = type;
      this.key = (init && init.key) || '';
      this.bubbles = !!(init && init.bubbles);
      this.preventDefault = () => {};
    },
    console,
  };

  const runner = new Function(
    'window', 'document', 'navigator', 'setTimeout', 'clearTimeout', 'KeyboardEvent', 'console',
    loadBridge() + '\n//# sourceURL=mediabridge.js'
  );
  runner(sandbox.window, sandbox.document, sandbox.navigator,
    sandbox.setTimeout, sandbox.clearTimeout, sandbox.KeyboardEvent, console);

  return { doc, audio, site, reports, control: site.window.__chirootControl };
}

/* ----------------------------------------------------------- scenarios ---- */

async function scenarioForegroundStart() {
  console.log('\n1) Play while the app is open (foreground)');
  const t = boot();
  await sleep(50);              // initial report after injection
  t.site.loadTrack(0, false);   // page boot: a track is loaded, not playing yet
  await sleep(100);

  ok(t.audio.paused === true, 'track loaded but paused before the user presses Play');

  t.control('play');            // notification/lock-screen Play, or app-driven play
  await sleep(300);

  ok(t.audio.paused === false, 'the page <audio> element is actually playing',
    'audio.paused=' + t.audio.paused + ' toast=' + JSON.stringify(t.site.state.toast));
  ok(t.site.state.isPlaying === true, "the page's own isPlaying flag is true (UI in sync)");
  const last = t.reports[t.reports.length - 1];
  ok(last && last.playing === true, 'native service was told playing=true', JSON.stringify(last));

  console.log('\n2) Play while the page never loaded a source (fresh boot)');
  const t2 = boot();
  await sleep(50);
  t2.control('play');           // site loads tracks on boot; here nothing is loaded yet
  await sleep(300);
  ok(t2.site.state.toast !== '' || t2.audio.paused === false,
    'Play without a source does something visible instead of failing silently',
    'toast=' + JSON.stringify(t2.site.state.toast) + ' paused=' + t2.audio.paused);
}

async function scenarioPauseKeepsSiteStateInSync() {
  console.log('\n3) Native pause, then the user taps the page\'s own Play button');
  const t = boot();
  await sleep(50);
  t.site.loadTrack(0, true);    // user pressed Play in the page
  await sleep(200);
  ok(t.audio.paused === false, 'page playback started');

  t.control('pause');           // e.g. lock-screen pause
  await sleep(250);
  ok(t.audio.paused === true, 'native pause stopped the audio');
  ok(t.site.state.isPlaying === false,
    "the page's isPlaying flag was reset (raw element pause used to leave it true)");

  t.site.buttons['btn-play'].click();   // the user taps the page's Play button again
  await sleep(300);
  ok(t.audio.paused === false, 'the very first page Play tap starts music again',
    'the page toggle paused itself instead of playing (stale isPlaying flag)');
  ok(t.site.state.isPlaying === true, 'page is playing and its UI agrees');

  console.log('\n4) REPRODUCTION of the legacy behaviour (raw element pause)');
  const legacy = boot();
  await sleep(50);
  legacy.site.loadTrack(0, true);
  await sleep(200);
  legacy.audio.pause();                 // what the old bridge did on a native pause
  await sleep(100);
  ok(legacy.site.state.isPlaying === true,
    'legacy raw pause leaves the page flag stale (this is the bug that was fixed)');
  legacy.site.buttons['btn-play'].click();
  await sleep(200);
  ok(legacy.audio.paused === true,
    'legacy path: the page Play tap does nothing (music stays paused)');
}

async function scenarioBackground() {
  console.log('\n5) Screen off / app backgrounded while playing');
  const t = boot();
  await sleep(50);
  t.site.loadTrack(0, true);
  await sleep(200);
  ok(t.audio.paused === false, 'playing in the foreground');

  t.site.window.__chirootSetBackground(true);   // app goes to background, screen off
  await sleep(100);
  ok(t.audio.paused === false, 'audio keeps playing when the app leaves the foreground');
  const beforeBackgroundPause = t.reports.length;
  ok(t.reports.slice(-3).every((r) => r.playing === true),
    'native service still sees playing=true while backgrounded');

  // The site (or the system) pauses while hidden without the user asking.
  t.site.pause();
  await sleep(1500);
  ok(t.audio.paused === false, 'hidden pause was auto-resumed (screen-off playback continues)',
    'reports after pause: ' + JSON.stringify(t.reports.slice(beforeBackgroundPause)));
  ok(t.site.state.isPlaying === true, "auto-resume went through the page player (flag in sync)");
  const lastAfterResume = t.reports[t.reports.length - 1];
  ok(lastAfterResume && lastAfterResume.playing === true,
    'native service was never told "paused" during the hidden pause');

  console.log('\n6) Native pause while hidden must be respected');
  t.control('pause');
  await sleep(2000);
  ok(t.audio.paused === true, 'audio stays paused after a user-initiated pause');
  ok(t.site.state.isPlaying === false, 'page state agrees it is paused');
  const last = t.reports[t.reports.length - 1];
  ok(last && last.playing === false, 'native service was told playing=false', JSON.stringify(last));
}

async function scenarioIdempotentCommands() {
  console.log('\n8) Duplicate transport commands must not flip playback');
  const t = boot();
  await sleep(50);
  t.site.loadTrack(0, false);      // loaded, paused
  await sleep(100);

  t.control('pause');              // e.g. a second Pause tap on the lock screen
  await sleep(300);
  ok(t.audio.paused === true, 'pause on an already-paused page keeps it paused',
    'the page toggle started music instead');
  ok(t.site.state.isPlaying === false, "page isPlaying stayed false");

  t.control('play');
  await sleep(300);
  t.control('play');               // duplicate Play while already playing
  await sleep(300);
  ok(t.audio.paused === false, 'play on an already-playing page keeps playing');
  const last = t.reports[t.reports.length - 1];
  ok(last && last.playing === true, 'native service still sees playing=true');
}

async function scenarioVisibleUserPause() {
  console.log('\n7) User pauses from the page while the app is open');
  const t = boot();
  await sleep(50);
  t.site.loadTrack(0, true);
  await sleep(200);
  t.site.pause();              // the page's own pause button
  await sleep(300);
  const last = t.reports[t.reports.length - 1];
  ok(last && last.playing === false, 'pause is reported to the native service', JSON.stringify(last));
  ok(t.audio.paused === true, 'audio paused');
}

async function scenarioTransport() {
  console.log('\n9) Next / previous from the notification');
  const t = boot();
  await sleep(50);
  t.site.loadTrack(0, true);
  await sleep(200);
  const firstIndex = t.site.state.index;

  t.control('next');
  await sleep(400);
  ok(t.site.state.index === (firstIndex + 1) % t.site.tracks.length,
    'next advanced the site playlist', 'index=' + t.site.state.index);
  ok(t.audio.paused === false, 'playback continues on the new track');

  t.control('prev');
  await sleep(400);
  ok(t.site.state.index === firstIndex, 'previous went back', 'index=' + t.site.state.index);
}

async function scenarioTrackMetadata() {
  console.log('\n10) Track metadata and progress reach the notification');
  const t = boot();
  await sleep(50);
  t.site.loadTrack(1, true);
  await sleep(300);

  const last = t.reports[t.reports.length - 1];
  ok(last && last.title === 'Hymn for the Weekend',
    'native service received the track title', JSON.stringify(last));
  ok(last && last.artist === 'Coldplay',
    'native service received the artist', JSON.stringify(last));
  ok(last && last.durationMs === 258000,
    'native service received the track duration (lock-screen seek bar)',
    JSON.stringify(last));
  ok(last && last.title !== 'Chiroot',
    'the static document.title is never used as the track title');

  console.log('\n11) Progress ticks keep the seek bar moving, without flooding');
  t.audio.currentTime = 10;
  t.doc.fire('timeupdate', t.audio);
  await sleep(30);
  const afterSeek = t.reports[t.reports.length - 1];
  ok(afterSeek && afterSeek.positionMs === 10000,
    'position is reported while playing', JSON.stringify(afterSeek));

  const before = t.reports.length;
  for (let i = 1; i <= 6; i++) {          // 6 ticks inside one second
    t.audio.currentTime = 10 + i * 0.1;
    t.doc.fire('timeupdate', t.audio);
  }
  await sleep(50);
  ok(t.reports.length - before <= 1,
    'rapid ticks are throttled to at most one report',
    (t.reports.length - before) + ' reports');

  await sleep(1100);
  t.audio.currentTime = 30;
  t.doc.fire('timeupdate', t.audio);
  await sleep(50);
  const later = t.reports[t.reports.length - 1];
  ok(later && later.positionMs === 30000,
    'a later tick reports the new position', JSON.stringify(later));

  console.log('\n12) Nothing loaded: no placeholder metadata');
  const empty = boot();
  await sleep(80);
  const idle = empty.reports[empty.reports.length - 1];
  ok(idle && idle.title === '' && idle.artist === '',
    'placeholder labels ("No record loaded") are not sent as metadata',
    JSON.stringify(idle));
  ok(idle && idle.durationMs === 0, 'unknown duration is reported as 0');
}

/* --------------------------------------------------------------- main ----- */

(async function main() {
  console.log('Chiroot media bridge harness');
  console.log('bridge: ' + path.relative(process.cwd(), BRIDGE_PATH));

  await scenarioForegroundStart();
  await scenarioPauseKeepsSiteStateInSync();
  await scenarioBackground();
  await scenarioVisibleUserPause();
  await scenarioIdempotentCommands();
  await scenarioTransport();
  await scenarioTrackMetadata();

  console.log('\n' + (checks - failures) + '/' + checks + ' checks passed');
  if (VERBOSE) {
    note('done');
  }
  process.exit(failures === 0 ? 0 : 1);
})().catch((error) => {
  console.error('\nharness error:', error);
  process.exit(2);
});
