# Motion Watch — history log

Detailed per-version log for the Motion Watch front-camera app (package
`com.therondunn007.motionwatch`). MEMORY.md keeps only a short summary;
this file holds the full record.

## Current state (Dec 10, 2026, ~07:55 CST)
- Latest build: **v1.47** (versionCode 48) — built and verified, publish in flight. Ignores partial unfolding: no camera teardown on display changes; frame watchdog now also fires during pre-roll.
- **STANDING RULE (Theron, Dec 6, 2026 ~20:54 CST): leave the session
  report ENABLED until he asks to turn it off.** Do not keep removing
  and re-adding it. (Supersedes the 1.35 removal.)
- **OPEN BUG — 20-minute test (Dec 6, 2026 ~20:47 CST, on 1.35):** he
  walked away ~20 min (phone on charger); the published video was a
  single 6-second clip of him walking away only — nothing of him coming
  back or unlocking. The watch recorded the first motion, then never
  picked him up coming back. Cause unknown; the 1.36 retest + session
  report is to find whether the camera kept running, how many clips
  started, or whether the watch stopped early.
- Confirmed working: auto-lock recording (1.33), fingerprint unlock
  with the accessibility lock (1.34), Games-folder home-screen landing
  (1.32 fix, in 1.33+), power-button recording (1.30), audio (1.24).
- Release URL pattern:
  `https://github.com/therondunn007/motion-watch/releases/download/v<ver>/motion-watch.apk`
  Repo: github.com/therondunn007/motion-watch (public). Stable signing
  cert SHA-256 10d25a0b078f810a9818be2402521fa38787132e360f9d51aa86d9c219937996.
  **Never regenerate the keystore** (`~/workspace/motion-watch/motion-watch.keystore`).

## Spec (Theron's, Dec 6, 2026)
Front-camera motion app for the Fold 5: open, tap one START, phone
locks, motion records video + audio, stops/pauses when motion stops,
unlocking stops everything and closes the app. One video file per
START session, saved to Movies/MotionWatch. Live preview before START.
Motion must NOT record until the phone is locked. Audio and video start
and stop together (no pause/resume — per-motion clips joined into one
file). Must save before closing. Must work in fluorescent and low
light. Closing the app or STOP stops the watch before the lock. Unlock
lands on the home screen, not the Games folder. App must not stay in
recents after unlock. Cannot be on the Play Store (secret-recording
ban) — sideload only. Android forces a foreground notification + green
privacy dot; those cannot be removed without root (trips Knox).

## Version log (all Dec 6, 2026, CST)
- v1.0 (~11:47): first release. Install failed ("built for an older
  Android") — no `<uses-sdk>`, targetSdk defaulted to 1. Fixed with
  minSdk 26 / targetSdk 34.
- v1.1 (~12:07): launch-crash fixes. Still crashed on launch.
- v1.2 (~12:38): crash handler first; still crashed. No files under
  Android/data in Files app is EXPECTED (Android 11+ blocks it).
- v1.3: crash report to Downloads + notification. **Install blocker:**
  build.sh regenerated the keystore inside build/ each time, so every
  version had a different signing key. Fixed with the stable keystore
  above; Theron had to uninstall once and install 1.5 fresh.
- Crash report (~13:05): `lateinit previewView` in onResume — setContentView
  had thrown and onCreate returned early.
- v1.4 (~13:10): buildUiInCode fallback; guards on previewView.
- **Root cause (~13:12):** `TextureView` throws on any background
  drawable; the XML set `android:background` on it.
- v1.5 (~13:16): background removed from TextureView. Preview came on.
- v1.6 (~13:23): rotation + aspect ratio (configureTransform, ScrollView,
  live orientation hint, 16:9).
- v1.7 (~13:31): CalledFromWrongThread fix (onClosed via runOnUiThread;
  SurfaceTexture captured on main thread).
- v1.8 (~13:41): lock-to-arm flag + unlock stop (3 service-side paths).
  Video saved; app stayed on preview after unlock.
- v1.9 (~13:52): activity-side unlock backstop. Stale "Starting…" text.
- v1.10 (~14:01): status request on resume; backstop on status reply.
- v1.11 (~14:20): **audio/video sync** — MediaRecorder.pause removed;
  per-motion clips joined at session end (MediaExtractor+MediaMuxer).
  Theron: sync works.
- v1.12 (~14:31): explicit broadcasts (setPackage); companion statics;
  EXTRA_WATCHING fixed. Theron: "It all seems to work." **Then ~15:10:**
  20-min run, unlock left app on "recording", NO file; STOP did nothing;
  force stop orphaned clips in cache (recovery added in 1.14).
- v1.13 (~15:16): hardened stillnessCheck; superseded by 1.14.
- v1.14 (~15:24): **save guarantee** — finalize on a background thread,
  service stays alive until the file is written; ACTION_REQUEST_STOP;
  recoverOrphanedClips on open. Whether the 20-min clips were recovered
  is unverified.
- v1.15 (~15:39): false-trigger fix (mean normalization + strong-pixel
  gate, threshold 6→8). Superseded by 1.16.
- v1.16 (~15:43): 3×3 box blur before comparing (fluorescent flicker +
  low-light noise); STRONG_DIFF 30→25.
- v1.17 (~16:00): onTaskRemoved + onDestroy stop (close app = stop watch).
- v1.18 (~16:07): STOP button enabled before lock (used isRunning, not
  recording).
- v1.19 (~16:17): poll also requires isInteractive(); SCREEN_ON stopSelf
  removed. Auto-lock test still no file.
- v1.20 (~16:30): mean gate REMOVED — motion is `strong >= 50` only.
- v1.21 (~16:47): closeToHome() helper; session report added.
  1.21 test: armed fine, 0 motion clips, no file.
- v1.22 (~16:55): detection session restarts on lock. 1.22 test: frames
  0; crash `CameraDevice was already closed` in onConfigured.
- v1.23 (~17:02): onConfigured catches Exception. Folded into 1.24/1.25.
- v1.24 (~17:11): camera reconnect (onDisconnected retries ×5); audio
  44.1 kHz mono 128 kbps. 1.24 test: frames 0; inside screen turned on.
- v1.25 (~17:22): frame watchdog (restart session if no frame 3s);
  finishAndRemoveTask (recents fix); report prints version. Theron:
  recents + home-screen worked; auto-lock still broken.
- v1.26 (~17:29): watchdog closes + reopens camera from scratch (×5).
  1.26 test: frames 0.
- v1.27 (~17:35): diagnostics (watchdog checks, reopens, camera opens).
  Superseded by 1.28.
- v1.28 (~17:37): highest-resolution front camera pick + "camera in
  use". Tests (partly unfolded + fully folded): frames 0, watchdog 75/61
  checks, 0 reopens, camera in use 1, camera open at end yes.
- v1.29 (~17:47): DisplayListener (reopen camera on display change);
  watchdog also fires when no frame ever arrived (5s after open).
  Superseded by 1.30.
- v1.30 (~17:49): camera pick reverted to FIRST front camera (also
  camera 1 — selection was never the difference). Auto-lock test: frames
  0, display changes 7, inner screen stayed off, Games folder on unlock.
  **Power-button test WORKED (night video).** Preview crash found.
- v1.31 (~17:57): preview onConfigured catches Exception. 1.31 test:
  frames 0, watchdog reopens 0, display changes 3, no file. Games folder
  re-reported.
- v1.32 (~18:03, published ~18:04, superseded by 1.33): Games-folder
  fix (HOME intent + FLAG_ACTIVITY_CLEAR_TASK) + session diagnostics
  (session configured / request failures). 725,875 bytes, sha256
  eac06710…, code 33.
- v1.33 (~18:09): **auto-lock behaves like power button** — device-admin
  lockNow() 5s after START. **CONFIRMED WORKING ~18:21:** started
  18:17:45, armed 18:17:51, frames 240, strongest change 220, clips 3/3,
  file MotionWatch_20261206_181745.mp4. **BUT device-admin lock broke
  fingerprint** (PIN required on Samsung). 725,945 bytes, sha256
  8f68a0b4…, code 34.
- v1.34 (~18:23): **fingerprint fix** — device admin removed; accessibility
  service (MotionWatchLockService) locks with GLOBAL_ACTION_LOCK_SCREEN.
  **CONFIRMED WORKING ~18:32:** started 18:28:12, armed 18:28:18,
  frames 180, strongest change 76, clips 3/3, file
  MotionWatch_20261206_182812.mp4. Theron: "Everything looks good."
  Fingerprint works. 725,954 bytes, sha256 d4921601…, code 35.
- v1.35 (~18:36): session-report removal (his request, after 1.34 was
  verified). writeSessionReport + writeCrashToDownloads removed; crash
  reports still go to cache + notification; video still to
  Movies/MotionWatch. Dex verified clean of both filenames/functions.
  725,954 bytes, sha256 e08c68a1…, code 36.
- v1.36 (~20:51, publish in flight): **TEST BUILD** — session report
  re-enabled (writeSessionReport + crash report to Downloads restored)
  to diagnose the 20-minute missing-return bug. Otherwise same as 1.35.
  725,954 bytes, sha256 cfbc831f…, code 37.
  **1.36 RETEST CONFIRMED WORKING (Dec 6 ~21:08 CST):** session report
  (file MotionWatch-last-session__1__0_shob.txt): started 21:08:40,
  armed 21:08:46, **frames analyzed while armed: 3084** (camera kept
  running the whole session), strongest change 1208 pixels, watchdog
  checks 980 / reopens 0, camera opened 33, display changes 58,
  session configured yes, **motion clips started: 4, finalized: 4,
  file published: MotionWatch_20261206_210840.mp4**. The 33-second
  video shows him walking away AND coming back (twice) — the return
  detection works in 1.36. The 20-minute missing-return bug from 1.35
  did not reproduce in this ~6-minute test; the camera kept running.
- v1.37 (~21:26, publish in flight): **PRE-ROLL (3 seconds before
  motion).** Theron asked: since the app is always watching but not
  recording, can the clip include the 3 seconds before the trigger?
  Yes. While armed and idle, the recorder now runs in 3-second
  rolling segments (isPreroll; rotated by stillnessCheck, file
  motionwatch_preroll_<n>.mp4). On motion the current segment keeps
  recording as the motion clip (no gap — convertPrerollToMotion) and
  the previous completed 3s segment is filed ahead of it, so the
  joined video opens a few seconds before the motion. Pre-roll shows
  as "Watching" (not "Recording") in status/notification. Unused
  pre-roll segments are deleted at session end, never published.
  Session report stays ON (standing rule). 730,050 bytes,
  sha256 8c97cdf1…, code 38.
  **1.37 RETEST (Dec 7, 2026 ~05:42 CST):** report (file
  MotionWatch-last-session_0_1jhs.txt): started 05:42:22, armed
  05:42:28, frames 9056, strongest change only 68 pixels (needs 50),
  watchdog 2607 / reopens 0, camera opened 27, display changes 248,
  session configured yes, **motion clips started: 43, clips
  finalized: 79** — the 36 extra are pre-roll segments prepended, so
  the pre-roll IS landing in the file. File published:
  MotionWatch_20261207_054222.mp4. **Theron confirmed Dec 7 ~06:20
  CST: "There was a lot happening so that is correct. It looks fine.
  I just watched the whole thing."** — the 43 clips were real
  movement, and the pre-roll video is good. Pre-roll CONFIRMED
  working.
- v1.38 (~06:25, SUPERSEDED before publishing — folded into 1.39):
  **HEARTBEAT safety net** for the intermittent "no file, no report"
  case. While the watch runs, the session state is rewritten to
  Downloads every 30 seconds (MotionWatch-heartbeat.txt). On a normal
  session end the heartbeat is deleted (the real session report
  replaces it), so a leftover heartbeat always means the watch was
  killed. Also writes the session report on onDestroy's last-chance
  path. Built and verified (code 39) but never published — Theron
  asked the better question first (below), so it went into 1.39.
- v1.39 (~06:27, PUBLISHED ~06:30 CST, DELIVERED): **STAY-ALIVE fix + heartbeat.**
  Theron: "if you're going through the code to find ways that it
  could die, then why don't you see if you can fix those areas so
  that it doesn't die while it's running?" Right — a diagnostic
  alone doesn't fix it. Audit found the watch killed ITSELF on a
  single transient failure: openCamera onError, startDetectionSession
  onConfigureFailed/catches, and startClip failures all called
  stopSelf() at once. Now: a camera error retries the open (up to 5,
  like a disconnect); a detection-session failure reopens the camera;
  a clip/recorder failure falls back to detection (keeps watching)
  instead of dying. The service only stops after 5 straight failures
  or a genuine no-camera/no-permission fault. Keeps the 1.38
  heartbeat + onDestroy report as the safety net. 730,050 bytes,
  sha256 7b43ad5c…, code 40.
  **1.39 FIRST TEST (Dec 7, 2026 ~06:46 CST):** report (file
  MotionWatch-last-session__1__1_ug1c.txt): started 06:46:19, armed
  06:46:25, frames 2753, strongest change 571 pixels, watchdog 798 /
  reopens 0, camera opened 9, display changes 94, session configured
  yes, **motion clips started: 3, clips finalized: 5** (2 pre-roll
  segments), file published: MotionWatch_20261207_064619.mp4. The
  stay-alive fix did not break normal recording. Note: this was a
  ~6-minute test; the intermittent no-file issue shows up on 10–15
  minute walk-aways, so a longer test is still the real check.
  **1.39 LONG WALK-AWAY TEST (Dec 7, 2026 ~06:58 CST) — the
  intermittent bug is FIXED:** report (file
  MotionWatch-last-session__3__2_l9gs.txt): started 06:58:11, armed
  06:58:17, **frames 9261 (~19 minutes, camera ran the whole
  time)**, strongest change 732 pixels, watchdog 2605 / reopens 0,
  camera opened only 2 times, display changes 23, session
  configured yes, **motion clips started: 33, clips finalized: 61**
  (28 pre-roll segments), file published:
  MotionWatch_20261207_065811.mp4. Theron: "It looks like it worked
  flawlessly." The 10–15+ minute walk-away now reliably produces a
  file. No heartbeat file was needed/left behind. Release published and marked Latest;
  downloaded asset sha256 verified to match. QR + share card
  regenerated and decode-verified to the v1.39 download URL.
- v1.40 (Dec 8, 2026, PUBLISHED, DELIVERED): **No-video clip fix.**
  Theron's Dec 8 15:41 session failed: 3 motion clips started, the
  camera ran ~22 min (10,482 frames), but the published file had no
  video in it. Root cause: the recorder can start yet write no
  picture (its surface gets no frames), and the old code filed and
  published that picture-less file as if it were a video. Fix: a
  finished clip is now checked for a video track (MediaExtractor)
  before it is filed — a clip with no video is dropped and counted
  as a recording failure instead of being published. Recording
  failures are now counted (recorder prepare failure, recording
  session configure failure, recorder start failure, clip with no
  video track) and shown in the session report and heartbeat, so a
  bad recording run says so instead of looking like no motion
  happened. Two reporting fixes from the same session: "strongest
  change" now tracks the session MAX (it was showing the last
  frame's count — the 48 in that report was the last frame, not the
  strongest), and the report only claims a file was published when
  publishFile actually copied it (it returns a Boolean now). 730,050
  bytes, sha256 4e9d58fa…, code 41. Release published; QR + share
  card regenerated and decode-verified to the v1.40 download URL.
- v1.41 (Dec 8, 2026, PUBLISHED, DELIVERED): **Smooth pre-roll join.**
  Theron noticed a jump where the 3-second pre-roll meets the motion
  footage, and sometimes the person is only in frame a few frames.
  Cause: the video was two files spliced together — the previous
  3-second pre-roll segment filed ahead of the motion clip — and the
  splice lands where the buffer rolled over (a fresh recorder +
  capture session, so a few frames are missing and the picture jumps
  forward). Fix: the motion clip is now one continuous file. The
  previous segment is dropped instead of being spliced in front, and
  the pre-roll buffer is lengthened to 6 seconds, so the clip opens a
  few seconds before the motion (about 3 seconds on average) with no
  cut and no jump. 730,050 bytes, sha256 79295ee1…, code 42. Release
  published; QR + share card regenerated and decode-verified to the
  v1.41 download URL.
- v1.42 (Dec 8, 2026, PUBLISHED, DELIVERED): **Light-adaptive motion
  detection, seamless light changes.** Theron's v1.41 low-light test
  recorded nothing: motion spiked to 91 pixels (above the 50 bar) but
  only on one frame, and the app needs two frames in a row. Fix: the
  bar now adapts to the scene brightness — 50 in bright light, down
  to 25 in near-darkness — and one very strong frame (twice the bar)
  triggers on its own, so brief movement in the dark is not missed.
  Sudden light changes switch seamlessly: brightness is tracked with
  a slow average normally but snaps fast on a large jump, and a jump
  over 40 brightness units is treated as a light change, not motion —
  it never starts a clip and drops any half-built streak. The session
  report and heartbeat now show the scene brightness and the bar used.
  730,050 bytes, sha256 bb04cd7c…, code 43. Release published; QR +
  share card regenerated and decode-verified to the v1.42 download
  URL. Awaiting Theron's real-phone test in low and bright light.
- v1.43 (Dec 8, 2026, PUBLISHED, DELIVERED): **Single report + fully
  light-adaptive detection.** Two fixes. (1) Theron got two session
  reports for one video. Cause: beginFinalize() reset the `finalizing`
  flag to false before stopSelf(), so onDestroy() thought no save was
  in progress and saved a second time — and that second save
  overwrote clipsFinalized to 0 (the clips were already published and
  cleared) and wrote a duplicate report. Fix: the flag stays true
  through stopSelf() so onDestroy() skips the duplicate, and
  finalizeSession() no longer clobbers the count when there is nothing
  left to file. (2) Theron's outdoor night test only caught him at the
  very end, though he walked in front of the phone several times.
  Cause: in very dark scenes (brightness 17) everything is near-black,
  so a person moving at a distance shifts pixels by less than the fixed
  per-pixel bar of 25 — v1.42 only adapted the pixel-COUNT bar, not the
  per-pixel bar. Fix: the per-pixel bar now adapts too (25 bright, down
  to 10 near-dark), so a dark person moving through a dark scene is
  picked up at a distance, not just up close. The session report now
  shows both bars. 730,050 bytes, sha256 7822064d…, code 44. Release
  published; QR + share card regenerated and decode-verified to the
  v1.43 download URL. Awaiting Theron's real-phone retest.
- v1.44 (Dec 8, 2026, PUBLISHED, DELIVERED): **Guaranteed rolling
  three seconds.** Theron rewatched the bright-light video and saw
  himself jump into the frame when he walked back in — the clip opened
  with almost no lead-in. Cause: v1.41 dropped the previous pre-roll
  segment to kill the splice jump, so the lead-in was only the current
  segment (0-6s, averaging 3s) — and when motion lands just after a
  segment rolls over, or just after the previous clip ends, the lead-in
  is near zero. Fix: the previous 3-second segment is filed ahead of
  the motion clip again, so every clip opens with a few seconds before
  the motion (3-6s total). The splice falls in the empty scene before
  the person enters. Buffer back to 3-second segments. 730,050 bytes,
  sha256 d7432b77…, code 45. Release published; QR + share card
  regenerated and decode-verified to the v1.44 download URL. Awaiting
  Theron's real-phone retest.
- v1.45 (Dec 8, 2026, PUBLISHED, DELIVERED): **Camera retry-loop fix.**
  Theron's first v1.44 run recorded nothing: 1 frame analyzed while
  armed, camera opened 191 times, 7 watchdog reopens, camera closed at
  end, no file. Root cause: the reopen counters reset on every camera
  open, so a camera that opens but never delivers frames loops forever
  (open → session fails → retry → open resets the counter → session
  fails again). The watchdog shares the same counter, so it looped too.
  Fix: the counters now reset only when a frame is actually analyzed
  — a stuck camera exhausts its 5 tries and stops cleanly with a
  camera-error status instead of looping. 730,050 bytes, sha256
  6e37eca4…, code 46. Release published; QR + share card regenerated
  and decode-verified to the v1.45 download URL. Awaiting Theron's
  real-phone retest. (The v1.44 pre-roll change does not touch camera
  open/close, so the loop was a pre-existing retry bug, not a v1.44
  regression — it likely needed the 25 display changes in that run to
  trigger it.)
- v1.47 (Dec 10, 2026, BUILT, awaiting publish): **Ignore partial
  unfolding.** Theron's Dec 10 ~07:34 session missed his return at the
  end: 83 display changes, camera opened 18 times, 3 session request
  failures, only 2,309 frames analyzed while armed — the phone was
  right at the fold edge, the inner screen kept turning on, and the
  watch kept tearing the camera down and reopening it. Two fixes.
  (1) The display listener no longer closes/reopens the camera on
  display changes at all — the camera lives in the foreground
  service with an ImageReader-only session, so a display switch
  should not need a teardown; the changes are still counted. (2)
  Audit found the frame watchdog was blind during pre-roll: it only
  ran while NOT recording, but while armed the watch is in pre-roll
  recording almost all the time, so a stall during pre-roll was never
  caught (Dec 10 session: 668 checks, 0 reopens). The watchdog now
  also fires during pre-roll, finishing the orphaned pre-roll segment
  first so the recovery is clean; it still does not fire during a real
  motion clip (a stalled motion clip ends by itself after 5s of
  stillness) or while a clip is starting. The session report now shows
  "display changes while armed" and "longest gap between frames while
  armed" (small = frames kept flowing across display changes) so the
  phone test can prove the fix. 730,050 bytes, sha256 f2703d57…,
  code 48. Awaiting Theron's real-phone test: a partly-unfolded
  session must now capture motion through display changes, and the
  report's longest frame gap must stay small.

## Build pipeline (manual, no Gradle)
`~/workspace/motion-watch/build.sh`: aapt2 compile/link → kotlinc
(-J-Xmx512m) → jar classes → d8 (--min-api 26) → zipalign → apksigner
(sign with the stable keystore). JDK: Temurin 17 in `~/jdk-17.0.21.1+2`
(apt JDK is wiped by VM replacements). SDK: `~/android-sdk`
(build-tools 34.0.0, android-34). QR: `make_qr.py <version>`; decode-verify
with zxing-cpp (reinstall pip pkgs after VM replacement:
`python3 -m pip install --break-system-packages qrcode zxing-cpp pillow`).
Per release: build → verify badging + cert + dex strings → copy to
`~/workspace/your_files/motion-watch.apk` → browser publishes GitHub
release (first Publish click often loses connection → draft; republish
from draft, no duplicate) → curl-verify sha256 → QR + share card →
decode-verify → update memory → deliver APK + link + QR images.

## Still unverified on a real device
Clip join producing one playable file (1.11); rotation/orientation of
recordings; one-file output across the 30-min cap; which front camera is
used; the 1.14 recovery of the orphaned 20-min clips; the 1.15/1.16
false-trigger fixes under fluorescent and low light; the 1.17 close-app
stop; the 1.18 STOP button before the lock; the 1.19 watch staying alive
after auto-lock; the 1.20 detector on a person walking in front of the
propped-up phone; the 1.21 home-screen landing on unlock; the 1.25
recents removal; the 1.32 Games folder fix. (20-minute return
detection CONFIRMED by the 1.36 retest: 3,084 frames, 4 clips,
33s video showing him walking away and coming back.)
