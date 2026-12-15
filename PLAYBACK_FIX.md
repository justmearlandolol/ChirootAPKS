# Playback won't start — root cause and fix

Status: **fixed in code, verified by automated tests, NOT yet verified on a real
device** (see [Verification](#verification) and [What is still unverified](#what-is-still-unverified)).

---

## 1. The playback path, end to end

| # | Component | Role |
|---|-----------|------|
| 1 | `MainActivity` | Loads `https://www.chiroot.my.id/Main.html` in `BackgroundAudioWebView`, JS + DOM storage + cookies enabled, `setMediaPlaybackRequiresUserGesture(false)` |
| 2 | The website (the actual audio engine) | One `<audio id="audio">` element owned by `Main.html`: `play()`, `pause()`, `loadTrack()`, `#btn-play` (a **toggle**: `isPlaying ? pause() : play()`), `#btn-next`, `#btn-prev`, and the stable hook `window.__chirootPlayerNav = { next, prev, togglePlay, unlock }` |
| 3 | `assets/mediabridge.js` | Injected into the page. Reports `playing` + title/artist to `ChirootNative.mediaState(...)`, exposes `window.__chirootControl('play'\|'pause'\|'toggle'\|'next'\|'prev'\|'query')`, and keeps making noise playback survive the screen turning off |
| 4 | `PlaybackService` | `mediaPlayback` foreground service: MediaStyle notification + `MediaSession`, partial wake lock + high-performance WiFi lock **only while playing**, pause on `ACTION_AUDIO_BECOMING_NOISY` |
| 5 | `PlaybackStateTracker` | Decides from each bridge report whether to take/release locks, promote the foreground service, and refresh the notification |

Flows that were broken:

* **User presses Play in the page** → page `play()` → `<audio>` plays → bridge reports `playing=true` → service goes foreground, takes locks, shows the notification.
* **Notification / lock screen / headset** → `PlaybackService` → `MainActivity.onMediaCommand` → `window.__chirootControl(...)` → page.

---

## 2. Root cause 1 — the app took audio focus away from its own WebView

`PlaybackService` requested `AUDIOFOCUS_GAIN` (with `setWillPauseWhenDucked(true)`)
every time the page started playing, and abandoned it on pause.

But the sound is produced by **Chromium inside the WebView**, which already owns
system audio focus for the page's `<audio>` element
(`org.chromium.content.browser.AudioFocusDelegate`). Audio focus is device-wide
and *last request wins*, so the service's request revoked focus from the WebView,
and **Chromium answers a focus loss by pausing the page's media**. The resulting
loop:

```
user presses Play
  -> page <audio> plays, Chromium holds audio focus
  -> bridge reports playing=true
  -> PlaybackService requests AUDIOFOCUS_GAIN          (steals focus from Chromium)
  -> Chromium gets AUDIOFOCUS_LOSS -> pauses the page audio
  -> bridge reports playing=false
  -> service releases locks, abandons focus
  -> Chromium regains focus, but the page stays paused
```

…and the app's own focus-loss handler also pushed a `pause` command into the page.
Net effect: **every Play press stopped itself a fraction of a second later**
("pressing Play does nothing"), and the same loop killed playback the moment the
screen went off.

## 3. Root cause 2 — a native pause left the page's `isPlaying` flag stale

The old bridge implemented the `pause` command as `audio.pause()` on the element.
The page never noticed, so its own `isPlaying` flag stayed `true` while its
`#btn-play` handler is `isPlaying ? pause() : play()`. The user's next tap on the
page's Play button therefore **paused** instead of playing — a second, independent
way for "Start/Play does nothing" to happen (and it is exactly what a
focus-induced pause from root cause 1 left behind).

The bridge also called `el.play()` even when no track had ever been loaded, which
is a no-op rejection; the notification's Play button did nothing on a fresh page.

---

## 4. What changed

### `PlaybackService.java`
* **Removed the whole audio-focus subsystem** (`AudioFocusRequest`,
  `OnAudioFocusChangeListener`, `requestAudioFocus`, `abandonAudioFocus`,
  `onAudioFocusChange`, `setWillPauseWhenDucked`). Focus now stays with Chromium,
  which already implements pause-on-call, ducking and post-call resume for page
  media. Nothing else about the service changed: foreground service, MediaStyle
  notification, MediaSession, wake/WiFi locks, becoming-noisy pause are untouched.
* Added `mediaSession.setPlaybackToLocal(STREAM_MUSIC)` so media-session volume
  keys address the music stream.
* Command dispatch is logged (`command -> page: …`, and a warning when no activity
  is bound) so a future field report can be diagnosed from logcat.

### `PlaybackStateTracker.java`
* Focus coordination removed with the focus subsystem; the state machine now only
  decides locks / foreground promotion / notification refreshes. Dedupe and the
  "retry the foreground promotion while playing" behaviour are unchanged.

### `mediabridge.js`
* New `requestSitePlay()` / `requestSitePause()` drive the page's **own** player
  (`window.__chirootPlayerNav.togglePlay()`), so `isPlaying`, the play/pause icon,
  the page's own media metadata and its presence update stay in sync.
* Fallbacks: element `play()` when a source is loaded, else the page's real
  controls `#btn-play` / `#persistent-play`; next/prev prefer
  `__chirootPlayerNav.next/prev`, then `#btn-next` / `#persistent-next` /
  `#cmp-btn-next`, then media keys and label matching.
* Auto-resume after a hidden pause (screen off) uses the same site-aware path.

### `MainActivity.java`
* Logs transport commands coming from the service.
* Logs an explicit error if `mediabridge.js` is missing from the APK assets
  (without it there is no state reporting, no foreground service, no wake lock).

### Tests
* `PlaybackStateTrackerTest` — rewritten for the focus-free state machine.
* `PlaybackRegressionGuardTest` — source-level guards that pin both root causes
  (the service must never request/abandon focus or register a focus listener; the
  bridge must drive `__chirootPlayerNav` and know the site's real control ids).
* `tools/bridge-harness/run.js` — runs the **real** `mediabridge.js` against a
  model of the site player and asserts what the app is told and what the page
  does, for foreground play, native pause, page play after a native pause,
  background pause + auto-resume, user pause, next/prev and metadata. Runs in CI.

---

## 5. Verification

### Performed here (reproducible)

```
$ node tools/bridge-harness/run.js
31/31 checks passed

# the same harness against the pre-fix bridge (git show <pre-fix>:…/mediabridge.js):
$ CHIROOT_BRIDGE=/tmp/mediabridge-before.js node tools/bridge-harness/run.js
21/27 checks passed        # 6 regressions, incl.:
  FAIL  the page's own isPlaying flag is true (UI in sync)
  FAIL  Play without a source does something visible instead of failing silently
  FAIL  the page's isPlaying flag was reset (raw element pause used to leave it true)
  FAIL  the very first page Play tap starts music again
  FAIL  page is playing and its UI agrees
  FAIL  auto-resume went through the page player (flag in sync)
```

The four harness cases that fail on the old bridge are the user-visible bugs:
"Play does nothing", "Play again after a pause does nothing", and background
auto-resume leaving the page confused.

### Performed in CI (GitHub Actions, `Android CI`)

Run [`49661193638`](https://github.com/justmearlandolol/ChirootAPKS/actions/runs/49661193638)
on `arena/78df30cc-chirootapks` — conclusion **success**:

| Step | Result |
|---|---|
| `gradle :app:testDebugUnitTest` (tracker, regression guards, trusted origins) | **PASS** |
| `node tools/bridge-harness/run.js` | **PASS** |
| `gradle :app:assembleDebug` | **PASS** (`Chiroot-debug` artifact) |
| `gradle :app:assembleRelease` | **PASS** (`Chiroot-release` artifact) |

Earlier runs of this branch caught two real problems before merge - a wrong
`MediaSession.setPlaybackToLocal` signature (compile) and one wrong tracker-test
expectation - both fixed and re-run green.

---

## 6. What is still unverified

**No real device or emulator was available in this environment**, so actual sound
output on a phone, screen-off playback and the notification transport buttons are
**not** proven by this change. Audible playback and lock-screen behaviour must be
confirmed on the device:

1. Install the debug APK from the CI artifact (`Chiroot-debug`).
2. Open a track and press Play → music must start immediately and keep playing
   (before the fix it stopped within a fraction of a second).
3. Pause from the notification, then press Play in the page → the first tap must
   start music.
4. Turn the screen off / press Home while playing → music must continue; pause
   and resume from the lock screen.
5. Next / previous from the notification.
6. Unplug headphones while playing → playback pauses.

Logcat (tag `Chiroot` and `ChirootPlayback`) shows the full chain:

```
Chiroot          mediaState playing=true
ChirootPlayback  foreground service active (mediaPlayback notification)
ChirootPlayback  command -> page: pause
Chiroot          media command from service: pause
```

If playback still misbehaves, these lines say exactly which hop broke (page →
bridge → service, or service → activity → page).
