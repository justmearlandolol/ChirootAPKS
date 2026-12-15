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
| `gradle :app:assembleRelease` (signed) | **PASS** → `Chiroot-release.apk` (173,647 bytes) |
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
