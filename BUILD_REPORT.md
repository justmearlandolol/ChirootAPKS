# BUILD REPORT — Chiroot Personal APK

- **Repository:** justmearlandolol/ChirootAPKS
- **Branch:** `arena/546f0e45-chirootapks`
- **Report date:** 2026-12-15
- **Package:** `com.chiroot.personal` · minSdk 26 · targetSdk/compileSdk 35
- **Stack:** Java only, Android Views/XML, WebView, Gradle (AGP 8.7.3, Gradle 8.9, JDK 17)

## What was built

| Area | Implementation |
|---|---|
| WebView shell | `MainActivity.java` — JS, DOM storage, database storage, persistent cookies (first-party + third-party for Supabase auth), HTTPS-only with HTTP→HTTPS upgrade for Chiroot hosts, trusted-origin navigation allowlist, loading/offline/auth-error states with retry, file-upload chooser, WebView state save/restore, double-back exit |
| Session persistence | No clearing of cookies/localStorage/IndexedDB at startup; `CookieManager.flush()` on page-finish/pause; Supabase session remains in WebView DOM storage as the site designed it; no native password/token storage; no JS bridge carrying credentials |
| Background playback | `PlaybackService.java` — `mediaPlayback` foreground service, MediaStyle notification (play/pause/next/prev + tap-to-open), `MediaSession` transport callbacks, audio-focus management (pause on transient loss/call, auto-resume on gain, abandon on pause), partial wake lock held **only** while audio is actively playing, service shutdown when the activity unbinds |
| Media bridge | `assets/mediabridge.js` injected only into allowlisted pages — reports `<audio>/<video>` state + public titles; executes play/pause/next/prev for notification/headset buttons. Never reads or sends tokens/cookies |
| Branding | Exact supplied `favicon.png` (sha256 `fd6ac13a…`, 64×64 RGBA) kept in `branding/`; legacy mipmap PNGs 48/72/96/144/192 px with transparent corners; adaptive icon (background `#D7ED86` sampled from the logo + centered 285 px logo on a 432 px canvas, inside the 66 % safe zone); app label **Chiroot** |
| CI/CD | `.github/workflows/android.yml` — JDK 17, Android SDK 35, Gradle 8.9, unit tests, debug + release APKs, artifacts (APKs + test reports + build logs), GitHub Release publish on pushes to `main`, conditional signing via `KEYSTORE_BASE64` secret with ephemeral-CI-key fallback (no committed credentials) |

## Automated tests (performed)

Runner: **GitHub Actions** — run [`49595255075`](https://github.com/justmearlandolol/ChirootAPKS/actions/runs/49595255075), conclusion **success** (head `c969061`).

| Check | Result |
|---|---|
| `gradle :app:testDebugUnitTest` — `TrustedOriginsTest` | **PASS — 15/15 tests** (trusted hosts, OAuth/Supabase hosts, lookalike-domain rejection, scheme rejection, HTTP→HTTPS upgrade, case/trailing-dot normalization) |
| `gradle :app:assembleDebug` | **PASS** → `Chiroot-debug.apk` (139,312 bytes) |
| `gradle :app:assembleRelease` | **PASS** → `app-release-unsigned.apk` (**unsigned**: Gradle declares no `signingConfig`; use `Chiroot-debug.apk` to install) |
| Secret scan of repo (JWT/OAuth secrets/private keys) | **PASS — none found** |
| Icon asset verification (scripted) | **PASS — all densities correct size/RGBA/transparent corners, adaptive foreground pixel-identical to a clean composite of the source logo, source file unchanged** |

Artifacts retained on the run: `Chiroot-debug`, `Chiroot-release`, `test-reports`, `build-logs`.

Note: an earlier run failed at the test step with no retrievable logs (GitHub log endpoint unreachable from the sandbox); the two most recent runs are consecutively green.

## Manual / physical-device tests (NOT performed)

**NOT TESTED** — no Android device or emulator was available in this environment. Per the project rules these must be genuinely performed before merging:

### Authentication
- [ ] NOT TESTED — email/password login
- [ ] NOT TESTED — Google OAuth login
- [ ] NOT TESTED — session restoration after app restart
- [ ] NOT TESTED — session restoration after WebView recreation
- [ ] NOT TESTED — expired session handling (refresh flow → login screen)
- [ ] NOT TESTED — logout then login again
- [ ] NOT TESTED — network disconnect/reconnect

### Playback
- [ ] NOT TESTED — start / pause / resume
- [ ] NOT TESTED — next / previous
- [ ] NOT TESTED — switch to another app while playing
- [ ] NOT TESTED — lock and unlock screen while playing
- [ ] NOT TESTED — audio-focus interruption (incoming call)
- [ ] NOT TESTED — network loss during playback

### Application & branding
- [ ] NOT TESTED — clean installation
- [ ] NOT TESTED — launcher icon appears correctly (circular/rounded/squircle masks)
- [ ] NOT TESTED — app name shows as “Chiroot”
- [ ] NOT TESTED — app restart, back navigation, offline loading
- [ ] NOT TESTED — release APK installation

## Final status report

## Build: Pass
## Authentication: Not Verified
## Session Persistence: Not Verified
## Google Oauth: Not Verified
## Playback: Not Verified
## Background Playback: Not Verified
## Locked-Screen Playback: Not Verified
## Chiroot Icon: Pass  *(asset/config level verified; on-device rendering NOT TESTED)*
## Physical Device Test: Not Tested
## Main Merge: Blocked  *(required manual device tests not yet performed)*
## Release Apk: Available  *(GitHub Actions artifacts `Chiroot-debug` / `Chiroot-release`; GitHub Release publishes automatically once merged to `main`)*

## Changelog

- **v4 — media notification / lock-screen widget (field report: "Tidak ada lagu
  diputar", 00:00, generic star icon, controls out of sync):**
  1. The bridge now reports position and duration as well, and takes the track
     title/artist from the site's own now-playing metadata
     (`navigator.mediaSession.metadata`, `#song-title`/`#artist-name`) instead of
     the static `document.title`.
  2. `MediaSession` metadata carries `METADATA_KEY_DURATION` + artwork, and
     `PlaybackState` carries the real position, so the lock screen shows the real
     length and a moving seek bar instead of 00:00.
  3. Progress ticks are throttled to one report/second and do not rebuild the
     notification; duration/track changes update it immediately.
  4. "Tidak ada lagu diputar" is only used when nothing is loaded, never as the
     artist fallback.
  5. The generic 8-point star is replaced by the official Chiroot mark
     (`drawable-*/ic_notification.png`, generated from `branding/favicon.png`)
     and the official logo is used as notification large icon / session artwork
     (`drawable-nodpi/ic_media_art.png`).
  - Details and the device checklist: `MEDIA_WIDGET_FIX.md`. Status: automated
    checks only — the rendered widget still needs a device run.

- **v3 — "playback won't start" fix (field report: pressing Play does nothing,
  background playback dead):**
  1. `PlaybackService` no longer requests/abandons Android audio focus. The page's
     audio is rendered by Chromium in the WebView, which owns focus; the service's
     own `AUDIOFOCUS_GAIN` request revoked focus from Chromium, which pauses page
     media on focus loss - so every Play press paused itself a fraction of a
     second later (`PLAYBACK_FIX.md`).
  2. `mediabridge.js` now drives the site's own player API
     (`window.__chirootPlayerNav`) instead of pausing the `<audio>` element behind
     the page's back. A raw element pause left the page's `isPlaying` flag stale,
     and `#btn-play` toggles on that flag - so the next Play tap on the page
     paused instead of playing.
  3. Notification Play now works on a page where no track has been loaded yet
     (falls back to the page's real Play control instead of a no-op `play()`).
  4. Verification added: `tools/bridge-harness/run.js` (31 checks, run in CI, fails
     on the pre-fix bridge), rewritten `PlaybackStateTrackerTest`, and
     `PlaybackRegressionGuardTest` pinning both root causes.
  - Status of this fix: **automated checks only** - audible playback, screen-off
    playback and lock-screen controls still need a device run.

- **v2 — background playback hardening (after field report: “audio stops when
  the screen is off, cannot resume while off”):**
  1. `mediabridge.js` no longer treats a low `readyState` (buffer underrun
     while screen off) as “paused” — that false report used to release the wake
     lock and cascade into a forced stop.
  2. Auto-resume when media gets paused while the document is hidden (site
     visibility handlers); pauses from the app’s own notification/lock-screen
     controls set a suppression flag and are always respected.
  3. `WifiLock` (high-performance mode) held only during playback so WiFi
     power-save cannot starve the stream after screen-off.
  4. Same-origin iframe scanning for embedded players; state reports deduped;
     foreground-service start retried on every report until it succeeds;
     `onStop()` re-syncs playback state before the screen goes off.
  - Status of these fixes: **NOT VERIFIED on device yet** — awaiting retest.

## Merge decision

**BLOCKED.** All automated checks pass and the code review of the diff shows only project-related changes with no secrets, but the project rules forbid merging until the manual device test list above is genuinely verified. The pull request stays open on `arena/546f0e45-chirootapks` awaiting device testing.
