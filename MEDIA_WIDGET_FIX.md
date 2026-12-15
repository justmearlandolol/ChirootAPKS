# Media notification / lock-screen widget — root cause and fix

Symptom (from the screenshot): the media widget showed **"Tidak ada lagu diputar"**,
**00:00**, a **generic star** instead of the Chiroot logo, and controls that did
not match the player.

Everything below is a targeted change to the notification/metadata path. The
playback architecture, the foreground service, authentication, the queue and the
Supabase integration are untouched.

---

## 1. What the widget actually renders

| Widget part | Source | Was wrong because |
|---|---|---|
| Title / artist | `MediaMetadata` (`METADATA_KEY_TITLE` / `_ARTIST`) | the bridge sent `document.title` (a static `"Chiroot"`) as the **title**, never the track; the artist was empty, so the notification fell back to `R.string.notification_idle` = **"Tidak ada lagu diputar"** |
| 00:00 / seek bar | `PlaybackState.setState(position, speed)` + `METADATA_KEY_DURATION` | position was hard-coded to `PLAYBACK_POSITION_UNKNOWN` and no duration was ever published, so the system had nothing to draw |
| Play/Pause icon | `PlaybackState` + `stateTracker.isPlaying()` | correct, but it followed the stale state described above |
| Action buttons | `Notification.MediaStyle` actions + `MediaSession` callbacks | already wired (play/pause/prev/next); they act through the bridge fixed in `PLAYBACK_FIX.md` |
| Icon | `setSmallIcon(R.drawable.ic_notification)` | the drawable was a **generic 8-point star vector** with no eyes — not the Chiroot mark |
| Artwork | `MediaMetadata.METADATA_KEY_ART` | never set, so the system fell back to the launcher icon/placeholder |

The page itself was already publishing everything needed: `#song-title` /
`#artist-name`, `navigator.mediaSession.metadata` (`title`/`artist`/`album`) and
`<audio id="audio">` with `currentTime` / `duration`.

## 2. Changes

### `app/src/main/assets/mediabridge.js`
* `report()` now sends **five** values: `mediaState(playing, title, artist, positionMs, durationMs)`.
* Title/artist order: `navigator.mediaSession.metadata` → `#song-title` /
  `#artist-name` → `document.title` (last resort only). Placeholder labels
  ("No record loaded" / "Tap + Add Music", shown when nothing is loaded) are
  never sent: with no source the report carries empty metadata.
* Position/duration come from the media element (`currentTime`, `duration`).
* New listeners: `timeupdate` (throttled to **1 report/second**), `durationchange`
  and `seeked` (immediate) so the seek bar follows the page.

### `MainActivity.java`
* JS interface is `mediaState(boolean, String, String, double, double)`; values are
  clamped (`sanitizeMillis`: NaN/∞/negative → 0, max 24 h) and cached so a service
  rebind re-pushes the full state.
* Logs only real state changes (not every progress tick).

### `PlaybackStateTracker.java`
* Carries `positionMs` / `durationMs`; a **pure progress tick** is applied to the
  session but does not rebuild the notification, while a **duration change** is
  metadata and does rebuild it. Paused position ticks are ignored; track changes
  while paused still refresh the metadata.

### `PlaybackService.java`
* `MediaSession` metadata now includes `METADATA_KEY_DURATION`, `METADATA_KEY_ART`,
  `METADATA_KEY_ALBUM_ART`, `METADATA_KEY_DISPLAY_ICON` and `METADATA_KEY_ALBUM`.
* `PlaybackState` is built from the reported position at speed 1 → the lock
  screen/Android 13 media player can draw the progress bar instead of 00:00.
* Notification: `setLargeIcon(artwork())`, and the idle text is only used when no
  track is loaded at all (never as the artist fallback).
* Artwork is `R.drawable.ic_media_art` — **a bitmap on purpose**: on API 26+
  `R.mipmap.ic_launcher` is an adaptive-icon XML that `BitmapFactory` cannot
  decode.

### Icons (official Chiroot logo)
* `drawable-{m,h,x,xx,xxx}dpi/ic_notification.png` — the Chiroot star **with the
  two eyes cut out**, generated from `branding/favicon.png` (the same file the
  user supplied), replacing the generic 8-point star vector.
* `drawable-nodpi/ic_media_art.png` — 384 px official logo, used as notification
  large icon and MediaSession/Bluetooth artwork.

## 3. Verification performed

* **Bridge harness** (`node tools/bridge-harness/run.js`) — now models the site's
  now-playing labels, `mediaSession.metadata`, element duration and progress
  ticks: **39/39 checks pass**, including
  * track title + artist + duration reach the native side,
  * the static `document.title` is never used as the track title,
  * position is reported while playing and rapid ticks are throttled,
  * placeholder labels are not sent as metadata.
* **Gradle unit tests** — `PlaybackStateTrackerTest` covers the new position/
  duration semantics (progress tick vs. duration change vs. paused tick vs.
  clamping); `PlaybackRegressionGuardTest` pins the logo artwork, the small-icon
  asset and the five-argument bridge report.
* **CI** (`Android CI`): unit tests, harness, debug + release APK — see the run
  attached to `arena/78df30cc-chirootapks`.

## 4. Not verified here (needs the device)

No Android device or emulator is available in this environment, so the rendered
notification is not proven by observation. On the phone, check:

1. Play a track → notification/lock screen shows **title + artist**, real
   duration and a moving seek bar (no 00:00, no "Tidak ada lagu diputar").
2. Notification artwork = Chiroot logo; status-bar small icon = Chiroot star.
3. Pause/Play/Next/Previous from the notification, lock screen and (if present)
   Bluetooth controls; the page and the widget stay in sync.
4. Track change (auto-advance or Next) updates the title immediately.
5. Screen off → controls and metadata still correct when waking.

Useful logcat (tag `Chiroot`): `mediaState playing=… position=… duration=… title=… artist=…`
is printed on state changes and now shows exactly what the widget should display.
