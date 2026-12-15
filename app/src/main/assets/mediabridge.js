/*
 * Chiroot media bridge — injected into trusted pages only.
 *
 * Reports <audio>/<video> playback state to the native app so it can drive the
 * foreground-service media notification, and exposes a tiny control function the
 * native side calls for notification / headset buttons.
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

  var native = window.ChirootNative;

  function findMedia() {
    var els = document.querySelectorAll('audio, video');
    var i;
    var fallback = null;
    for (i = 0; i < els.length; i++) {
      var el = els[i];
      if (!el.paused && !el.ended) {
        return el;
      }
      if (!fallback && (el.currentTime > 0 || el.readyState > 0)) {
        fallback = el;
      }
    }
    return fallback || els[0] || null;
  }

  function report() {
    if (!native) {
      return;
    }
    try {
      var el = findMedia();
      var playing = !!el && !el.paused && !el.ended && el.readyState > 2;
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

  ['play', 'pause', 'ended', 'loadedmetadata'].forEach(function (type) {
    document.addEventListener(type, function (ev) {
      var t = ev.target;
      if (t && (t.tagName === 'AUDIO' || t.tagName === 'VIDEO')) {
        report();
      }
    }, true);
  });

  document.addEventListener('visibilitychange', report, true);

  window.__chirootControl = function (cmd) {
    try {
      var el = findMedia();
      if (cmd === 'play') {
        if (el && el.paused) {
          var p = el.play();
          if (p && p.catch) {
            p.catch(function () {});
          }
        } else if (!el) {
          clickByLabel(/^(play|putar|mainkan|\u25b6)/i);
        }
      } else if (cmd === 'pause') {
        if (el && !el.paused) {
          el.pause();
        } else {
          clickByLabel(/^(pause|jeda|berhenti|\u23f8)/i);
        }
      } else if (cmd === 'toggle') {
        if (!el) {
          clickByLabel(/^(play|putar|mainkan|\u25b6)/i);
        } else if (el.paused) {
          var t = el.play();
          if (t && t.catch) {
            t.catch(function () {});
          }
        } else {
          el.pause();
        }
      } else if (cmd === 'next') {
        simulateMediaKey(175, 'MediaNextTrack');
        clickByLabel(/^(next|berikut|selanjut|lanjut|forward)/i);
      } else if (cmd === 'prev') {
        simulateMediaKey(176, 'MediaPrevTrack');
        clickByLabel(/^(prev|previous|sebelum|kembali|back)/i);
      }
      setTimeout(report, 150);
      setTimeout(report, 600);
    } catch (e) { /* ignore */ }
  };

  // Initial report once the DOM is ready enough to have media elements.
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', report, true);
  } else {
    setTimeout(report, 0);
  }
})();
