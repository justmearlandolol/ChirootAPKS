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

5. **Release APK signing key.** CI signs with an ephemeral key unless the
   repository secret `KEYSTORE_BASE64` (+ `KEYSTORE_PASSWORD`, `KEY_ALIAS`,
   `KEY_PASSWORD`) is configured. With the ephemeral key, installing a future
   build over an old one requires uninstall/reinstall (signature mismatch).
   Set the secret keystore for stable update-in-place.

6. **Third-party cookies are enabled.** Required for the Supabase auth
   iframe/callback flow; broader than a strict first-party-only configuration.

7. **No audio ducking.** Transient focus loss (calls, other apps) pauses
   playback and resumes automatically after focus gain instead of lowering
   volume.

8. **No download manager.** The site has no observed download flows; file
   uploads (chooser) are supported, downloads are not.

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
