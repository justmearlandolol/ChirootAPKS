# ChirootAPKS

Personal Android APK for the Chiroot music site: a Java WebView shell
(`com.chiroot.personal`) with session persistence, a `mediaPlayback` foreground
service and background / locked-screen playback.

* **`PLAYBACK_FIX.md`** — how playback works end to end, the two root causes of
  "pressing Play does nothing", what was fixed, and what still needs a device.
* **`MEDIA_WIDGET_FIX.md`** — the lock-screen/notification widget: metadata,
  duration, controls and the official logo artwork.
* **`BUILD_REPORT.md`** — build/test status (automated vs. verified on a phone).
* **`KNOWN_LIMITATIONS.md`** — honest list of what this build does not do.
* **`tools/bridge-harness/run.js`** — runs the real `mediabridge.js` against a
  model of the site player (`node tools/bridge-harness/run.js`); also runs in CI.

Build: GitHub Actions (`Android CI`) produces `Chiroot-debug.apk` and
`Chiroot-release.apk` artifacts.
