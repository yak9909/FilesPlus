# GIF as video — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
> Project rule: implementation by codex-bridge lender **taiyo** (gpt-6.2-sol), review by an Opus 5.5 subagent, ART check on the emulator before merge (only when the user allows starting it).

**Goal:** An animated GIF opens in the app's own preview as a video: the original video page, seek bar, play/pause, speed and double-tap skip work on it.

**Architecture:** A pure-Java GIF core (parse, LZW, compose with disposal, time table, checkpoints) does the decoding; an Android `GifPlayer` draws frames on the original `VideoPlayerView` surface on a worker thread with its own clock. Patches route eligible GIFs to the original video page and put a bridge object implementing the app's player interface (`kxj` in this build) into the slot where the page stores ExoPlayer / MediaPlayer, forwarding to `GifPlayer`.

**Tech Stack:** Java (extension, minSdk 31), Kotlin Morphe patches with fingerprints, smali bridge generation (existing FilesPlus pattern, see `HighResolutionPlaybackPatch.kt:69`).

**Spec:** `docs/DESIGN.md` §5.6 (incl. "2026-11-27: P0 と決定"); evidence and hook map: `docs/research/2026-11-27-gif-video-p0.md` §2-§5.

## Global Constraints
- Locate app code only with fingerprints (strings, resource names, unobfuscated classes, call shapes); obfuscated names appear only in comments as evidence. Each fingerprint matches exactly one method, checked by the verify script.
- P8: no new UI look. The page, controls and error UI are the app's own.
- Eligibility (exact): MIME `image/gif`, ≥ 2 frames, width and height ≤ 4096, frames ≤ 5000, file ≤ 100 MB, header parses; otherwise the original image page.
- Frame delay 0 or 1 (1/100 s) → 100 ms; other delays kept (as the app's Glide).
- Loop: play continuously from the start after the last frame; never report "ended".
- Transparency: composite over black.
- Memory budget for retained bitmaps: 48 MiB per player (all frames if they fit, else checkpoints every N frames chosen to fit).
- Setting `preview.gifAsVideo` (Boolean, default true), page Preview, label ja「GIF を動画として再生」/ en "Play GIFs as video". New patch "GIF as video" (toggleable alone).
- Catch `Throwable` at every hook entry; a failure before routing → image page; a failure after → the app's native playback-error event. Never crash. Extension dex < 65,536 methods.
- Trash rows (`.trashed-*`) keep the app's behaviour (the factory's own trash guard runs first).

## Review Focus
1. Disposal-heavy GIFs (restore-to-previous, restore-to-background, partial frames, local colour tables, transparency index) seeking backwards must show exactly the frame a sequential play shows → G1 test `seekMatchesSequential`.
2. Truncated / corrupt GIF (missing trailer, bad LZW code) → probe rejects or player reports the native error, no crash, no endless loop → G1 test `truncatedFile`, G2 manual check.
3. Leaving the page mid-decode, swiping fast, rotating, screen off/on (surface destroyed and recreated) → worker stops, no draw on an invalid surface, no leak → G2 checklist + `GifPlayer` state test.
4. Speed 0.25×–2× and seek while paused, then play → position continues from the seek point at the new speed → G2 `clockTest`.
5. A GIF whose total duration is shorter than the skip amount: double-tap moves to the end/start instead of doing nothing → G3.

---

### Task G1: GIF core (pure Java)

**Files:**
- Create: `extensions/extension/src/main/java/app/filesplus/extension/media/gif/GifDecoder.java` (parse header, logical screen, global/local colour tables, GCE (delay, disposal, transparency), image descriptors incl. interlace, LZW)
- Create: `.../media/gif/GifTimeline.java` (cumulative times, `frameAt(timeMs)` by binary search, total duration, loop wrap)
- Create: `.../media/gif/GifCompositor.java` (canvas as `int[]` ARGB, disposal 0-3, checkpoints, `render(frameIndex, int[] out)`)
- Create: `.../media/gif/GifProbe.java` (eligibility check reading only the header and frame descriptors; no pixel decoding)
- Test: `build/verify-out/GifCoreTest.java` (self-test run by the verify script; fixtures generated in the test with a tiny GIF writer, no binary files)

**Interfaces:**
- Produces:
  - `boolean GifProbe.quick(InputStream first64KiB, long fileSize)` (G2's main-thread routing check; add a `quickLimits` test: still-image GIF with one frame and no loop extension → false, animated → true, 4097 px → false)
  - `GifProbe.Result GifProbe.check(InputStream in, long fileSize)`; `Result { boolean eligible; String reason; int width, height, frames; long durationMs; }`
  - `GifDecoder.open(SeekableSource src)` → `GifDecoder` with `int width()`, `int height()`, `int frameCount()`, `int delayMs(int i)`; `SeekableSource { int read(long pos, byte[] b, int off, int len); long size(); }` (android-free; G2 wraps a `FileChannel`/`ParcelFileDescriptor`)
  - `GifTimeline(int[] delaysMs)` with `long durationMs()`, `int frameAt(long timeMs)` (time wraps modulo duration), `long startOf(int frame)`
  - `GifCompositor(GifDecoder d, long budgetBytes)` with `void render(int frame, int[] argbOut)`; background composite is the caller's job (alpha kept)

- [ ] **Step 1: Write failing tests** `decodeSmall`, `delayRule` (delays 0,1,2,10 cs → 100,100,20,100 ms), `seekMatchesSequential` (fixture with disposal 2 and 3, local palettes, transparency, interlace, partial frames: for every k, `render(k)` after random seeks equals the k-th frame of a sequential pass), `checkpointBudget` (big fixture: retained bytes ≤ budget), `probeLimits` (1 frame, 4097 px, 5001 frames, size > 100 MB, garbage → not eligible with reasons), `truncatedFile` (cut at 50 %: probe or decoder throws `IOException`, never loops).
- [ ] **Step 2: Run** the verify script's GIF suite → FAIL (classes missing).
- [ ] **Step 3: Implement** the four classes (LZW per GIF89a; disposal 3 restores the canvas before the frame; disposal 2 clears the frame rect to transparent).
- [ ] **Step 4: Run** → `GIF core ALL PASS` with the test count.
- [ ] **Step 5:** Hand back (coordinator reviews and commits as `chore:` — no user-visible change yet).

### Task G2: Route GIFs to the video page and play them (user-visible)

**Files:**
- Create: `extensions/.../media/gif/GifPlayer.java` (Android: worker `HandlerThread`, monotonic clock with speed and seek rebase, loop, draws on `SurfaceHolder` via `lockHardwareCanvas` over black, scaled to the surface keeping aspect; callbacks `Host { void onReady(long durationMs, int w, int h); void onPosition(); void onState(int state); void onError(Throwable t); }` posted on the main thread; stale callbacks after `release()` dropped)
- Create: `extensions/.../media/gif/GifHooks.java` (entry points called from smali: `boolean shouldPlayAsVideo(Object fileProto)`, `Object createPlayer(...)` returning the bridge, diagnostics counters)
- Create: `patches/src/main/kotlin/app/filesplus/patches/media/GifAsVideoPatch.kt` (fingerprints per research §4 rows 1-3; generates the bridge class implementing the app's player interface, delegating to `GifPlayer`; maps `GifPlayer.Host` to the page's callback object: ready/duration, seek done, state 1 idle / 2 playing / 3 paused, error)
- Modify: settings page Preview (`settings/SettingsPages.java` or the existing preview page builder) — the `preview.gifAsVideo` switch; diagnostics: one row "GIF as video" (hooks installed, players created, eligible / rejected counts with last reason)
- Test: `build/verify-out/GifPlayerTest.java` (clock and state machine with a fake surface/handler), `VerifyGifAsVideo.java` (patch harness: patch applies, every fingerprint 1 match, bridge implements every abstract method of the interface)

**Interfaces:**
- Consumes: G1 `GifProbe`, `GifDecoder`, `GifTimeline`, `GifCompositor`.
- Produces: `GifPlayer.isGifPlayer(Object player)` and `GifPlayer.durationMs()/positionMs()` for G3; diagnostics counters.

- [ ] **Step 1: Write failing tests** `clockTest` (play 1 s at 1×, seek to 300 ms while paused, set 2×, play 500 ms → position 1300 ms ± 1 frame; wraps after duration), `stateTest` (prepare→ready once; release then late frame → no callback), harness checks.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** routing hook (image branch of the page factory: if setting on, MIME `image/gif`, not trash, quick check `GifProbe.quick(InputStream, long fileSize)` (the factory runs on the main thread, so read at most the first 64 KiB: size ≤ 100 MB, dimensions ≤ 4096, and a second image descriptor or a NETSCAPE loop extension found; anything unreadable → image page); the full `GifProbe.check` frame scan runs in `GifPlayer.prepare` on the worker and a failure there uses the native error), build the app's video page with the same proto), player hook (in the page's player creation, before the ExoPlayer/MediaPlayer fork, when the page's file is our routed GIF: assign the bridge), the bridge, settings and diagnostics.
- [ ] **Step 4: Run** verify → all patches Applied (GIF patch on and off), all fingerprints 1 match, all suites ALL PASS, dex count.
- [ ] **Step 5:** Hand back; coordinator: ART check (emulator, when allowed), emulator check with a looping GIF (play, pause, seek bar drag, speed menu, swipe away/back, rotate, screen off/on), Opus review, `feat:` commit.

### Task G3: Short-GIF double-tap and seek-bar thumbnails

**Files:**
- Modify: `GifAsVideoPatch.kt`, `GifHooks.java`; cooperate with `patches/.../seek/CustomSkipDurationPatch.kt` and `extension/seek/SkipHooks.java` (do not duplicate their hooks)
- Test: `build/verify-out/GifSkipTest.java`

**Interfaces:**
- Consumes: G2 `GifPlayer.isGifPlayer`, `durationMs()`, `positionMs()`; `SkipHooks` skip amount.
- Produces: `long GifHooks.clampSkip(Object player, long requestedDeltaMs)`.

- [ ] **Step 1: Failing tests** `clampSkip` (duration 2000, position 500, +10000 → +1500; −10000 → −500; normal video player object → unchanged).
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implement** the clamp at the double-tap / skip-button seek for GIF players only (the native overlay shows the applied delta), and skip the native scrub-frame retriever request for GIF pages (thumbnail stays empty).
- [ ] **Step 4: Run** verify → ALL PASS.
- [ ] **Step 5:** Hand back; coordinator: emulator check (short GIF double-tap both ways, scrub shows no stale thumbnail), Opus review, `feat:` commit.
