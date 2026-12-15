# KNOWN LIMITATIONS

Honest list of what this personal build does **not** do or has **not** proven.

1. **No physical-device verification yet.** Everything runtime-side
   (authentication, session persistence, playback, background/locked-screen
   playback, icon rendering under launcher masks) is implemented and
   code-reviewed but **NOT TESTED** on a device. See `BUILD_REPORT.md`.

2. **Swiping the app from Recents stops playback.** The audio is rendered by
   the website inside the WebView; destroying the activity destroys the WebView
   and therefore the audio. The service shuts down ~3 s after the activity
   unbinds. Background and locked-screen playback work while the activity
   still exists (app minimized, other app in front, screen off) — the normal
   listening scenario. A WebView-in-service architecture would be required to
   survive Recents-swipe; deliberately not built (spec: no duplicate/over-
   engineered architecture).

3. **Notification next/previous are best-effort.** Play/pause acts directly on
   the page’s `<audio>`/`<video>` element (always reliable). Next/prev first
   dispatch the standard media-key events, then look for a visible control
   labelled next/berikut/selanjut/lanjut (or prev/sebelum/…). If the Chiroot
   player exposes neither, those two buttons do nothing.

4. **Email confirmation links open outside the APK.** New-account confirmation
   emails are opened in the mail app/browser, so the confirmation completes in
   that browser’s cookie jar. After confirming, sign in once inside the APK;
   the session then persists in the WebView.

5. **APK signing.** `app/build.gradle` declares no `signingConfig`, so CI's
   `app-release-unsigned.apk` is **not signed and not installable as-is**. The
   downloadable **`Chiroot-debug.apk`** is the installable build: it is signed
   with the standard Android debug key, which is stable across builds, so it
   installs over earlier debug builds. (The `Configure APK signing` CI step only
   exports keystore environment variables; wiring them into a `signingConfig` is
   still to do.)

6. **Third-party cookies are enabled.** Required for the Supabase auth
   iframe/callback flow; broader than a strict first-party-only configuration.

7. **Audio focus belongs to the WebView, not to the app.** The page's audio is
   rendered by Chromium, which owns system audio focus for it and implements
   pause-on-call, ducking and post-call resume itself. The app deliberately does
   **not** request focus (doing so stole it from Chromium, which paused the page
   - see `PLAYBACK_FIX.md`). Do not reintroduce a focus request in
   `PlaybackService`; `PlaybackRegressionGuardTest` fails if one appears.

8. **No download manager.** The site has no observed download flows; file
   uploads (chooser) are supported, downloads are not.

8a. **Playback automation covers the bridge, not a device.** `tools/bridge-harness/run.js`
   runs the real `mediabridge.js` against a model of the site player and is run in
   CI, but audible output, screen-off playback and lock-screen buttons are still
   only verifiable on a phone. See `PLAYBACK_FIX.md` section 6.

9. **Notification title freshness.** Track titles update when the page reports
   state (play/pause/track events, app resume). Aggressive background timer
   throttling by the WebView may delay cosmetic title updates; audio itself is
   unaffected.

9a. **Screen-off pause auto-resume is best-effort.** If the site (or anything
   else) pauses the player while the screen is off, the bridge resumes it
   automatically (bounded retries). Pauses issued from the app's own
   notification/lock-screen controls are suppressed from auto-resume and are
   always respected. If the site intentionally implements "pause when app
   hidden" logic that fights back, audio may still stop — report this if seen.

10. **Cleartext HTTP is blocked app-wide** (`usesCleartextTraffic=false`); any
    non-HTTPS navigation is upgraded (Chiroot hosts) or opened outside the
    WebView.
