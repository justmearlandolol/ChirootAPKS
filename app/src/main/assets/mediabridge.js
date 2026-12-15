/*
 * Chiroot media bridge — injected into trusted pages only.
 *
 * Reports <audio>/<video> playback state to the native app so it can drive the
 * foreground-service media notification, and exposes tiny control hooks the
 * native side calls for notification / headset buttons and real lifecycle state.
 *
 * Background-playback hardening:
 *  - "playing" is derived only from the element's paused/ended flags (never
 *    readyState), so a momentary buffer underrun while the screen is off can
 *    not be misreported as paused (which would release the wake lock).
 *  - Prefers <audio> elements over <video> and ignores muted camera streams
 *    (e.g. #qr-video), so the QR scanner cannot hijack media state.
 *  - Ignores transient pauses caused by track source switching
 *    (el._switchingSource) and keeps a brief grace period after "ended" (and
 *    during the subsequent "loadstart") so auto-advance between tracks does not
 *    drop WakeLock/WifiLock/AudioFocus while the screen is off.
 *  - Tracks the real Activity background state passed via
 *    window.__chirootSetBackground(boolean), because BackgroundAudioWebView
 *    keeps Chromium's window visibility at VISIBLE during active playback.
 *  - Resumes window.__ChirootAudioContext if Web Audio (reverb) gets suspended.
 *  - Drives Chiroot's own player API (window.__chirootPlayerNav) instead of
 *    poking the <audio> element behind the page's back: the site keeps its own
 *    isPlaying flag and its Play button is a toggle (isPlaying ? pause() : play()),
 *    so a raw element pause left that flag stale and the next Play tap on the
 *    page paused instead of played - i.e. "pressing Play does nothing".
 *  - Targets Chiroot's actual next/previous controls with media-key and label
 *    fallbacks.
 *  - Same-origin iframes are scanned too, in case the player is embedded.
 *
 * Security: this script never reads or transmits cookies, tokens, passwords or
 * any other sensitive data. It only reports playing state plus public page
 * metadata (titles), and performs clicks/play calls the user could perform
 * manually in the page.
 */
(function () {
  if (window.__chirootBridgeInstalled) {
    return;
  }
  window.__chirootBridgeInstalled = true;

  var ENDED_GRACE_MS = 2000;
  var SWITCH_GRACE_MS = 8000;

  var intendedPlaying = false;    // the user wants music to be playing
  var nativePauseActive = false;  // pause issued from the app's own controls
  var appInBackground = false;    // real Android Activity background state
  var resumeAttempts = 0;
  var resumeTimer = null;
  var endedGraceTimer = null;
  var attachedDocs = [];

  function getNative() {
    return window.ChirootNative;
  }

  function isHidden() {
    return appInBackground || document.visibilityState !== 'visible';
  }

  function isMedia(node) {
    return !!node && (node.tagName === 'AUDIO' || node.tagName === 'VIDEO');
  }

  function isIgnoredVideo(el) {
    return !!el && el.tagName === 'VIDEO' && !!el.muted && !!el.srcObject;
  }

  function mediaDocs() {
    var docs = [document];
    try {
      var frames = document.querySelectorAll('iframe');
      for (var i = 0; i < frames.length; i++) {
        try {
          var d = frames[i].contentDocument;
          if (d && docs.indexOf(d) === -1) {
            docs.push(d);
          }
        } catch (e1) { /* cross-origin: skip */ }
      }
    } catch (e2) { /* ignore */ }
    return docs;
  }

  function findFirstByTag(docs, tag, skipIgnoredVideo) {
    var di, i, el, els;
    var switching = null;
    var pausedFallback = null;
    var first = null;
    for (di = 0; di < docs.length; di++) {
      els = docs[di].querySelectorAll(tag);
      for (i = 0; i < els.length; i++) {
        el = els[i];
        if (skipIgnoredVideo && isIgnoredVideo(el)) {
          continue;
        }
        if (!first) {
          first = el;
        }
        if (!el.paused && !el.ended) {
          return el;
        }
        if (!switching && el._switchingSource) {
          switching = el;
        }
        if (!pausedFallback && el.currentTime > 0) {
          pausedFallback = el;
        }
      }
    }
    return switching || pausedFallback || first;
  }

  function findMedia() {
    var docs = mediaDocs();
    var audio = findFirstByTag(docs, 'audio', false);
    if (audio) {
      return audio;
    }
    return findFirstByTag(docs, 'video', true);
  }

  function isTrackedMedia(target) {
    if (!isMedia(target)) {
      return false;
    }
    if (target.tagName === 'VIDEO') {
      if (isIgnoredVideo(target)) {
        return false;
      }
      if (findFirstByTag(mediaDocs(), 'audio', false)) {
        return false;
      }
    }
    return true;
  }

  function observeAudioContext() {
    try {
      var ctx = window.__ChirootAudioContext;
      if (!ctx || ctx.__chirootObserved || typeof ctx.addEventListener !== 'function') {
        return;
      }
      ctx.__chirootObserved = true;
      ctx.addEventListener('statechange', function () {
        if (ctx.state === 'suspended' && intendedPlaying && !nativePauseActive) {
          resumeAudioContext();
        }
      });
    } catch (e) { /* ignore */ }
  }

  function resumeAudioContext() {
    try {
      var ctx = window.__ChirootAudioContext;
      if (ctx) {
        observeAudioContext();
        if (ctx.state === 'suspended' && typeof ctx.resume === 'function') {
          var p = ctx.resume();
          if (p && p.catch) {
            p.catch(function () {});
          }
        }
      }
    } catch (e) { /* ignore */ }
  }

  function clearEndedGraceTimer() {
    if (endedGraceTimer) {
      clearTimeout(endedGraceTimer);
      endedGraceTimer = null;
    }
  }

  function startEndedGraceTimer(delayMs) {
    clearEndedGraceTimer();
    endedGraceTimer = setTimeout(function () {
      endedGraceTimer = null;
      var el = findMedia();
      if (!el || el.paused || el.ended) {
        if (!el || !el._switchingSource) {
          intendedPlaying = false;
        }
      }
      report();
    }, delayMs);
  }

  /* The site renders the now-playing labels in #song-title / #artist-name and
   * also mirrors them into navigator.mediaSession.metadata. Prefer the
   * structured metadata, fall back to the visible labels, and only then to
   * document.title (which is just "Chiroot" on most pages). */
  function readTextById(id) {
    try {
      var node = document.getElementById(id);
      if (!node) {
        return '';
      }
      return String(node.textContent || '').replace(/\s+/g, ' ').trim();
    } catch (e) {
      return '';
    }
  }

  function trackInfo(el) {
    if (el && !hasSource(el)) {
      // Nothing is loaded yet: the site's labels show placeholders
      // ("No record loaded" / "Tap + Add Music"), which must never become
      // track metadata in the notification.
      return { title: '', artist: '' };
    }
    var title = '';
    var artist = '';
    try {
      var md = navigator.mediaSession && navigator.mediaSession.metadata;
      if (md) {
        if (md.title) {
          title = String(md.title);
        }
        if (md.artist) {
          artist = String(md.artist);
        }
      }
    } catch (e1) { /* ignore */ }
    if (!title) {
      title = readTextById('song-title');
    }
    if (!artist) {
      artist = readTextById('artist-name');
    }
    if (!title) {
      title = String(document.title || '');
    }
    if (!artist && el) {
      var label = el.getAttribute('title') || el.getAttribute('aria-label');
      if (label) {
        artist = String(label);
      }
    }
    return { title: title, artist: artist };
  }

  function secondsToMs(value) {
    var n = Number(value);
    if (!isFinite(n) || n <= 0) {
      return 0;
    }
    return Math.round(n * 1000);
  }

  function report() {
    var native = getNative();
    if (!native) {
      return;
    }
    try {
      var el = findMedia();
      // NOTE: deliberately NOT checking readyState here — a stalled buffer
      // while the screen is off must never look like "paused" to the app.
      var activelyPlaying = !!el && !el.paused && !el.ended;
      var transitioning = !!el && !!el._switchingSource && intendedPlaying && !nativePauseActive;
      var awaitingAutoAdvance = !!endedGraceTimer && intendedPlaying && !nativePauseActive;
      var playing = activelyPlaying || transitioning || awaitingAutoAdvance;
      var info = trackInfo(el);
      // Position/duration drive the lock-screen seek bar and the notification
      // progress; 0 means "unknown" (no source loaded yet).
      var positionMs = el ? secondsToMs(el.currentTime) : 0;
      var durationMs = el ? secondsToMs(el.duration) : 0;
      native.mediaState(playing, String(info.title || ''), String(info.artist || ''),
          positionMs, durationMs);
    } catch (e2) { /* ignore */ }
  }

  /* Progress ticks (timeupdate is the only steady source of position) must not
   * flood the native side; one update a second is plenty for a seek bar. */
  var PROGRESS_REPORT_INTERVAL_MS = 1000;
  var lastProgressReportAt = 0;

  function reportProgress() {
    var now = Date.now();
    if (now - lastProgressReportAt < PROGRESS_REPORT_INTERVAL_MS) {
      return;
    }
    lastProgressReportAt = now;
    report();
  }

  function isVisibleNode(n) {
    try {
      return n.offsetParent !== null || n.getClientRects().length > 0;
    } catch (e) {
      return false;
    }
  }

  function clickByLabel(pattern) {
    try {
      var nodes = document.querySelectorAll('button, [role="button"], a');
      for (var i = 0; i < nodes.length; i++) {
        var n = nodes[i];
        if (!isVisibleNode(n)) {
          continue;
        }
        var label = n.getAttribute('aria-label') || n.getAttribute('title') || (n.textContent || '');
        label = String(label).trim();
        if (label && pattern.test(label)) {
          n.click();
          return true;
        }
      }
    } catch (e) { /* ignore */ }
    return false;
  }

  function simulateMediaKey(keyCode, keyName) {
    try {
      var ev = new KeyboardEvent('keydown', {
        key: keyName,
        code: keyName,
        bubbles: true,
        cancelable: true
      });
      try {
        Object.defineProperty(ev, 'keyCode', { get: function () { return keyCode; } });
        Object.defineProperty(ev, 'which', { get: function () { return keyCode; } });
      } catch (e1) { /* ignore */ }
      document.dispatchEvent(ev);
      window.dispatchEvent(ev);
    } catch (e2) { /* ignore */ }
  }

  /* Chiroot's own player API (Main.html: window.__chirootPlayerNav = {next, prev,
   * togglePlay, unlock}). Using it keeps the page's isPlaying flag, the
   * play/pause icon, mediaSession metadata and the RPC presence in sync. */
  function sitePlayerNav() {
    try {
      var nav = window.__chirootPlayerNav;
      if (nav && typeof nav.togglePlay === 'function') {
        return nav;
      }
    } catch (e) { /* ignore */ }
    return null;
  }

  function hasSource(el) {
    try {
      return !!(el && (el.currentSrc || el.getAttribute('src')));
    } catch (e) {
      return false;
    }
  }

  function clickElementById(id) {
    try {
      var node = document.getElementById(id);
      if (!node) {
        return false;
      }
      node.click();
      return true;
    } catch (e) {
      return false;
    }
  }

  /* Starts playback through the page's player so both stay in sync. */
  function requestSitePlay(el) {
    var nav = sitePlayerNav();
    if (nav) {
      try {
        nav.togglePlay();   // element is paused here, so this plays
        return true;
      } catch (e) { /* fall through */ }
    }
    if (hasSource(el)) {
      try {
        var p = el.play();
        if (p && p.catch) {
          p.catch(function () {});
        }
        return true;
      } catch (e2) { /* fall through */ }
    }
    // Nothing loaded yet (or no element): use the page's real Play control.
    if (clickElementById('btn-play') || clickElementById('persistent-play')) {
      return true;
    }
    return clickByLabel(/(play|putar|mainkan|\u25b6)/i);
  }

  /* Pauses through the page's player so its isPlaying flag flips too.
   * Never toggles a player that is already stopped - the page's control is a
   * toggle, so an unconditional toggle would START music on a duplicate pause. */
  function requestSitePause(el) {
    if (!el) {
      return false;            // no media element: caller may try a label click
    }
    if (el.paused || el.ended) {
      return true;             // already paused: nothing to do, do not toggle
    }
    var nav = sitePlayerNav();
    if (nav) {
      try {
        nav.togglePlay();      // element is playing here, so this pauses
        return true;
      } catch (e) { /* fall through */ }
    }
    try {
      el.pause();
      return true;
    } catch (e2) {
      return false;
    }
  }

  function tryPlay() {
    resumeAudioContext();
    var el = findMedia();
    if (el && el._switchingSource) {
      return true;
    }
    if (el && !el.paused && !el.ended) {
      return false;   // already playing
    }
    return requestSitePlay(el);
  }

  function clearResumeTimer() {
    if (resumeTimer) {
      clearTimeout(resumeTimer);
      resumeTimer = null;
    }
  }

  function shouldAutoResume() {
    return intendedPlaying && !nativePauseActive && isHidden();
  }

  function scheduleResume() {
    if (resumeTimer || resumeAttempts >= 8) {
      return;
    }
    resumeAttempts++;
    var delay = 250 * Math.min(resumeAttempts, 4); // 250/500/750/1000…
    resumeTimer = setTimeout(function () {
      resumeTimer = null;
      var el = findMedia();
      if (!intendedPlaying || nativePauseActive) {
        return;
      }
      if (el && !el.paused && !el.ended) {
        resumeAttempts = 0;
        resumeAudioContext();
        report();
        return;
      }
      tryPlay();
      setTimeout(report, 200);
      // Keep trying for a while if we are still hidden and still should play.
      if (shouldAutoResume()) {
        scheduleResume();
      }
    }, delay);
  }

  function onPlayEvent(target) {
    if (!isTrackedMedia(target)) {
      return;
    }
    intendedPlaying = true;
    nativePauseActive = false;
    resumeAttempts = 0;
    clearResumeTimer();
    clearEndedGraceTimer();
    resumeAudioContext();
    report();
  }

  function onLoadStartEvent(target) {
    if (!isTrackedMedia(target)) {
      return;
    }
    // Track switch or auto-advance started loading while we were holding grace:
    // extend briefly so slow mobile networks keep WakeLock/WifiLock held.
    if (endedGraceTimer && intendedPlaying && !nativePauseActive) {
      startEndedGraceTimer(SWITCH_GRACE_MS);
    }
  }

  function onPauseEvent(target) {
    if (!isTrackedMedia(target)) {
      return;
    }
    if (target._switchingSource) {
      // Player paused internally while swapping track source; do not drop locks.
      return;
    }
    if (endedGraceTimer && intendedPlaying && !nativePauseActive) {
      return;
    }
    if (shouldAutoResume()) {
      // Paused while hidden without us asking (site visibility handler or
      // system). Don't report "paused" to the app (it would drop the wake
      // lock); resume instead and report the outcome.
      scheduleResume();
      return;
    }
    if (nativePauseActive) {
      intendedPlaying = false;
      clearResumeTimer();
      clearEndedGraceTimer();
    } else if (!isHidden()) {
      // Pause the user can see: intentional.
      intendedPlaying = false;
      resumeAttempts = 0;
      clearResumeTimer();
      clearEndedGraceTimer();
    }
    report();
  }

  function onEndedEvent(target) {
    if (!isTrackedMedia(target)) {
      return;
    }
    clearResumeTimer();
    resumeAttempts = 0;
    if (nativePauseActive) {
      intendedPlaying = false;
      clearEndedGraceTimer();
      report();
      return;
    }
    // Hold playing state briefly so auto-advance / loop can load the next track
    // without releasing WakeLock, WifiLock, or AudioFocus across the gap.
    if (intendedPlaying) {
      startEndedGraceTimer(ENDED_GRACE_MS);
      return;
    }
    report();
  }

  function attachDoc(doc) {
    if (!doc || attachedDocs.indexOf(doc) !== -1) {
      return;
    }
    attachedDocs.push(doc);
    doc.addEventListener('play', function (ev) { onPlayEvent(ev.target); }, true);
    doc.addEventListener('playing', function (ev) { onPlayEvent(ev.target); }, true);
    doc.addEventListener('loadedmetadata', function (ev) {
      if (isTrackedMedia(ev.target)) {
        report();
      }
    }, true);
    doc.addEventListener('loadstart', function (ev) { onLoadStartEvent(ev.target); }, true);
    // Position/duration changes -> keep the lock-screen seek bar in sync.
    doc.addEventListener('timeupdate', function (ev) {
      if (isTrackedMedia(ev.target)) {
        reportProgress();
      }
    }, true);
    doc.addEventListener('durationchange', function (ev) {
      if (isTrackedMedia(ev.target)) {
        report();
      }
    }, true);
    doc.addEventListener('seeked', function (ev) {
      if (isTrackedMedia(ev.target)) {
        report();
      }
    }, true);
    doc.addEventListener('pause', function (ev) { onPauseEvent(ev.target); }, true);
    doc.addEventListener('ended', function (ev) { onEndedEvent(ev.target); }, true);
  }

  function attachAllDocs() {
    var docs = mediaDocs();
    for (var i = 0; i < docs.length; i++) {
      attachDoc(docs[i]);
    }
    observeAudioContext();
  }

  function handleVisibilityChange() {
    attachAllDocs();
    if (!isHidden()) {
      resumeAttempts = 0;
      if (intendedPlaying && !nativePauseActive) {
        tryPlay();
      }
      report();
    } else {
      resumeAttempts = 0;
      var el = findMedia();
      if (shouldAutoResume() && el && el.paused && !el._switchingSource) {
        // Screen off / app in background: the site (or the system) paused
        // without us asking. Resume through the page's player so its isPlaying
        // flag and UI stay correct, then report the outcome.
        scheduleResume();
      } else {
        report();
      }
    }
  }

  attachAllDocs();
  // Late-loading same-origin iframes or Web Audio contexts: retry briefly.
  [1000, 3000, 8000, 15000].forEach(function (t) {
    setTimeout(attachAllDocs, t);
  });

  document.addEventListener('visibilitychange', handleVisibilityChange, true);

  window.__chirootSetBackground = function (inBackground) {
    var next = !!inBackground;
    if (next === appInBackground) {
      return;
    }
    appInBackground = next;
    handleVisibilityChange();
  };

  window.__chirootControl = function (cmd) {
    try {
      var el;
      if (cmd === 'play') {
        nativePauseActive = false;
        intendedPlaying = true;
        resumeAttempts = 0;
        clearResumeTimer();
        clearEndedGraceTimer();
        tryPlay();
      } else if (cmd === 'pause') {
        // Flag first so our own pause handler treats this as intentional.
        nativePauseActive = true;
        intendedPlaying = false;
        resumeAttempts = 0;
        clearResumeTimer();
        clearEndedGraceTimer();
        el = findMedia();
        if (!requestSitePause(el)) {
          clickByLabel(/(pause|jeda|berhenti|\u23f8)/i);
        }
      } else if (cmd === 'toggle') {
        el = findMedia();
        if (el && !el.paused && !el.ended) {
          nativePauseActive = true;
          intendedPlaying = false;
          resumeAttempts = 0;
          clearResumeTimer();
          clearEndedGraceTimer();
          requestSitePause(el);
        } else {
          nativePauseActive = false;
          intendedPlaying = true;
          resumeAttempts = 0;
          clearResumeTimer();
          clearEndedGraceTimer();
          tryPlay();
        }
      } else if (cmd === 'next') {
        nativePauseActive = false;
        intendedPlaying = true;
        resumeAttempts = 0;
        clearResumeTimer();
        clearEndedGraceTimer();
        resumeAudioContext();
        var navNext = sitePlayerNav();
        if (navNext && typeof navNext.next === 'function') {
          navNext.next();
        } else if (!clickElementById('btn-next')
            && !clickElementById('persistent-next')
            && !clickElementById('cmp-btn-next')) {
          simulateMediaKey(176, 'MediaTrackNext');
          clickByLabel(/(next|berikut|selanjut|lanjut|forward)/i);
        }
      } else if (cmd === 'prev') {
        nativePauseActive = false;
        intendedPlaying = true;
        resumeAttempts = 0;
        clearResumeTimer();
        clearEndedGraceTimer();
        resumeAudioContext();
        var navPrev = sitePlayerNav();
        if (navPrev && typeof navPrev.prev === 'function') {
          navPrev.prev();
        } else if (!clickElementById('btn-prev')
            && !clickElementById('persistent-prev')
            && !clickElementById('cmp-btn-prev')) {
          simulateMediaKey(177, 'MediaTrackPrevious');
          clickByLabel(/(prev|previous|sebelum|kembali|back)/i);
        }
      } else if (cmd === 'query') {
        attachAllDocs();
        report();
        return;
      }
      setTimeout(report, 150);
      setTimeout(report, 600);
    } catch (e) { /* ignore */ }
  };

  // Initial report once the DOM is ready enough to have media elements.
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () {
      attachAllDocs();
      report();
    }, true);
  } else {
    setTimeout(report, 0);
  }
})();
