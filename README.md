# ChirootAPKS

Personal Android APK for **Chiroot** (https://www.chiroot.my.id/Main.html) —
a temporary, personal-use WebView shell built for listening to music during
the Yogyakarta trip.

## Features

- **Native Java WebView shell** — loads the existing Chiroot website; the site
  keeps full ownership of its UI and player. No Kotlin, no Compose, no
  cross-platform frameworks.
- **Persistent login sessions** — DOM storage + persistent (and third-party)
  cookies so Supabase email/password and Google OAuth sessions survive app
  restarts. Nothing is ever cleared at startup; no tokens/passwords are stored
  natively.
- **Background & locked-screen playback** — mediaPlayback foreground service
  with a MediaStyle notification (play/pause/next/prev, tap to open), audio
  focus handling (pause on call, auto-resume after), and a partial wake lock
  held only while audio is actually playing.
- **Official Chiroot launcher icon** — the supplied `favicon.png` (kept in
  `branding/`) is used unchanged: legacy mipmap PNGs for API 26–32 and an
  adaptive icon (brand-green background + original logo foreground) for API 33+.
- **Trusted-origin navigation** — only `chiroot.my.id` (and subdomains),
  `accounts.google.com`, and the Chiroot Supabase auth host are loadable in the
  WebView; cleartext HTTP is disabled and upgraded for Chiroot hosts.

## Project layout

```
app/src/main/java/com/chiroot/personal/
  MainActivity.java        # WebView shell, states, file upload, JS bridge
  PlaybackService.java     # foreground service + media notification + focus
  TrustedOrigins.java      # navigation allowlist (unit-tested)
app/src/main/assets/mediabridge.js   # injected media state/control bridge
app/src/main/res/                    # layout, themes, icons
branding/favicon.png                 # original supplied logo (source of truth)
.github/workflows/android.yml        # CI: tests + debug/release APKs + release
```

## Build

Requirements: JDK 17, Android SDK 35, Gradle 8.9+ (AGP 8.7.3).

```bash
gradle :app:testDebugUnitTest      # unit tests
gradle :app:assembleDebug          # debug APK  -> app/build/outputs/apk/debug/
gradle :app:assembleRelease        # release APK -> app/build/outputs/apk/release/
```

Signing: set `CHIROOT_KEYSTORE_PATH`, `CHIROOT_KEYSTORE_PASSWORD`,
`CHIROOT_KEY_ALIAS`, `CHIROOT_KEY_PASSWORD` environment variables (GitHub
Actions populates these from the `KEYSTORE_BASE64` secret when present, or an
ephemeral CI key otherwise) to produce a signed release APK.

## CI/CD

`.github/workflows/android.yml` runs on pushes and PRs:

1. JDK 17 + Android SDK 35 + Gradle 8.9
2. Unit tests (`testDebugUnitTest`)
3. Debug + release APK builds
4. Uploads APKs and test reports as artifacts
5. On pushes to `main`: publishes/updates the `chiroot-v1.0` GitHub Release
   with both APKs

## Docs

- `BUILD_REPORT.md` — build/test results and final status report
- `KNOWN_LIMITATIONS.md` — honest list of what is and is not verified
