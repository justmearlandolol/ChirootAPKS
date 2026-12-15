/*
 * Chiroot media bridge — injected into trusted pages only.
 *
 * Reports <audio>/<video> playback state to the native app so it can drive the
 * foreground-service media notification, and exposes a tiny control function the
 * native side calls for notification / headset buttons.
 *
 * Background-playback hardening:
 *  - "playing" is derived only from the element's paused/ended flags (never
 *    readyState), so a momentary buffer underrun while the screen is off can
 *    not be misreported as paused (which would release the wake lock).
 *  - If the page (or anything else) pauses media while the document is hidden
 *    and the user was listening, playback is resumed automatically. A pause
 *    requested from the app's own notification/lock-screen controls sets a
 *    suppression flag first and is always respected.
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

  var intendedPlaying = false;    // the user wants music to be playing
  var nativePauseActive = false;  // pause issued from the app's own controls
  var resumeAttempts = 0;
  var resumeTimer = null;
  var attachedDocs = [];

  function getNative() {
    return window.ChirootNative;
  }

  function isMedia(node) {
    return !!node && (node.tagName === 'AUDIO' || node.tagName === 'VIDEO');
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

  function findMedia() {
    var docs = mediaDocs();
    var di, i, el, els;
    var pausedFallback = null;
    for (di = 0; di < docs.length; di++) {
      els = docs[di].querySelectorAll('audio, video');
      for (i = 0; i < els.length; i++) {
        el = els[i];
        if (!el.paused && !el.ended) {
          return el;
        }
        if (!pausedFallback && el.currentTime > 0) {
          pausedFallback = el;
        }
      }
    }
    for (di = 0; di < docs.length; di++) {
      el = docs[di].querySelector('audio, video');
      if (el) {
        return el;
      }
    }
    return pausedFallback;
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
      var playing = !!el && !el.paused && !el.ended;
      var title = document.title || '';
      var artist = '';
      try {
        if (navigator.mediaSession && navigator.mediaSession.metadata) {
          var md = navigator.mediaSession.metadata;
          if (md.title) {
            title = String(md.title);
          }
          if (md.artist) {
            artist = String(md.artist);
          }
        }
      } catch (e1) { /* ignore */ }
      if (!artist && el) {
        var label = el.getAttribute('title') || el.getAttribute('aria-label');
        if (label) {
          artist = String(label);
        }
      }
      native.mediaState(playing, String(title || ''), String(artist || ''));
    } catch (e2) { /* ignore */ }
  }

  function clickByLabel(pattern) {
    try {
      var nodes = document.querySelectorAll('button, [role="button"], a');
      for (var i = 0; i < nodes.length; i++) {
        var n = nodes[i];
        if (n.offsetParent === null && n.getClientRects().length === 0) {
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

  function tryPlay() {
    var el = findMedia();
    if (el && el.paused) {
      try {
        var p = el.play();
        if (p && p.catch) {
          p.catch(function () {});
        }
      } catch (e) { /* ignore */ }
      return true;
    }
    if (!el) {
      clickByLabel(/^(play|putar|mainkan|\u25b6)/i);
      return true;
    }
    return false;
  }

  function clearResumeTimer() {
    if (resumeTimer) {
      clearTimeout(resumeTimer);
      resumeTimer = null;
    }
  }

  function scheduleResume() {
    if (resumeTimer || resumeAttempts >= 8) {
      return;
    }
    resumeAttempts++;
    var delay = 250 * Math.min(resumeAttempts, 4); // 250/500/750/1000…
    resumeTimer = setTimeout(function () {
      resumeTimer = null;
      if (intendedPlaying && !nativePauseActive) {
        tryPlay();
      }
      setTimeout(report, 200);
      // Keep trying for a while if we are still hidden and still should play.
      if (intendedPlaying && !nativePauseActive &&
          document.visibilityState !== 'visible') {
        scheduleResume();
      }
    }, delay);
  }

  function shouldAutoResume() {
    return intendedPlaying && !nativePauseActive &&
        document.visibilityState !== 'visible';
  }

  function onPlayEvent(target) {
    if (!isMedia(target)) {
      return;
    }
    intendedPlaying = true;
    nativePauseActive = false;
    resumeAttempts = 0;
    clearResumeTimer();
    report();
  }

  function onPauseEvent(target) {
    if (!isMedia(target)) {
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
    } else if (document.visibilityState === 'visible') {
      // Pause the user can see: intentional.
      intendedPlaying = false;
      resumeAttempts = 0;
      clearResumeTimer();
    }
    report();
  }

  function onEndedEvent(target) {
    if (!isMedia(target)) {
      return;
    }
    // Natural end of track. If the site auto-advances it will fire "play".
    intendedPlaying = false;
    resumeAttempts = 0;
    clearResumeTimer();
    report();
  }

  function attachDoc(doc) {
    if (!doc || attachedDocs.indexOf(doc) !== -1) {
      return;
    }
    attachedDocs.push(doc);
    doc.addEventListener('play', function (ev) { onPlayEvent(ev.target); }, true);
    doc.addEventListener('pause', function (ev) { onPauseEvent(ev.target); }, true);
    doc.addEventListener('ended', function (ev) { onEndedEvent(ev.target); }, true);
  }

  function attachAllDocs() {
    var docs = mediaDocs();
    for (var i = 0; i < docs.length; i++) {
      attachDoc(docs[i]);
    }
  }

  attachAllDocs();
  // Late-loading same-origin iframes: retry a few times after injection.
  [1000, 3000, 8000, 15000].forEach(function (t) {
    setTimeout(attachAllDocs, t);
  });

  document.addEventListener('visibilitychange', function () {
    attachAllDocs();
    if (document.visibilityState === 'visible') {
      resumeAttempts = 0;
      if (intendedPlaying && !nativePauseActive) {
        tryPlay();
      }
      report();
    } else {
      resumeAttempts = 0;
      var el = findMedia();
      if (shouldAutoResume() && el && el.paused) {
        scheduleResume();
      } else {
        report();
      }
    }
  }, true);

  window.__chirootControl = function (cmd) {
    try {
      var el;
      if (cmd === 'play') {
        nativePauseActive = false;
        intendedPlaying = true;
        resumeAttempts = 0;
        clearResumeTimer();
        tryPlay();
      } else if (cmd === 'pause') {
        // Flag first so our own pause handler treats this as intentional.
        nativePauseActive = true;
        intendedPlaying = false;
        clearResumeTimer();
        el = findMedia();
        if (el && !el.paused) {
          el.pause();
        } else {
          clickByLabel(/^(pause|jeda|berhenti|\u23f8)/i);
        }
      } else if (cmd === 'toggle') {
        el = findMedia();
        if (el && !el.paused && !el.ended) {
          nativePauseActive = true;
          intendedPlaying = false;
          clearResumeTimer();
          el.pause();
        } else {
          nativePauseActive = false;
          intendedPlaying = true;
          resumeAttempts = 0;
          clearResumeTimer();
          tryPlay();
        }
      } else if (cmd === 'next') {
        simulateMediaKey(175, 'MediaNextTrack');
        clickByLabel(/^(next|berikut|selanjut|lanjut|forward)/i);
      } else if (cmd === 'prev') {
        simulateMediaKey(176, 'MediaPrevTrack');
        clickByLabel(/^(prev|previous|sebelum|kembali|back)/i);
      } else if (cmd === 'query') {
        attachAllDocs();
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
