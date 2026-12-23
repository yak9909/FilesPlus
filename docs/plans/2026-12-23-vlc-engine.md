# libVLC Playback Engine — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: superpowers:executing-plans. Project rule: the main session implements (native); an Opus subagent reviews; ART check before merge.

**Goal:** 4K videos that stutter today play smoothly on the app's own video page, decoded by libVLC.

**Architecture:** The page's player field gets a bridge that wraps the app's own player and passes every call on. When the page's video view is told a size over the limit, or the page's error callback fires for a format error, the bridge releases the app's player and continues with libVLC on the same SurfaceView, at the same position, speed, volume and play state. The patch code that implements the app's player interface is shared with the GIF patch.

**Tech Stack:** Java extension (minSdk 31), `org.videolan.android:libvlc-all:3.7.6`, Kotlin Morphe patches.

**Spec:** `docs/DESIGN.md` §5.5.1 (approved 2026-12-23: size, automatic switching, build before the 32-bit check).

## Global Constraints
- App code is located by fingerprints only; exactly one match each. No new UI look (P8).
- New patch "VLC playback engine", default on, removable alone. Without it, or when the `.so` cannot load: today's behaviour.
- Release bundle carries armeabi-v7a only. `-PvlcAbis=armeabi-v7a,x86_64` adds x86_64 for the emulator. No `.so` in git: they come from the Maven artifact at build time.
- Switch when the longer side is **over 2048**, or on player error codes 3001–3004 and 4001–4005, once per opening. Never on 2000-range (I/O) errors. Never for GIF pages.
- Setting `media.engine`: `auto` (default) / `original` / `vlc`.
- libVLC runs without hardware decoding. Release never blocks the main thread. Every hook catches `Throwable`.

## Review Focus
1. Page left, swiped or screen turned off while VLC is opening or releasing → no crash, no sound left playing, file closed (V3 emulator checklist).
2. Video ended, then play or seek → plays again from there (V2 `VlcStateTest.endedThenPlay`, `endedThenSeek`).
3. Several seeks in quick succession, position asked before VLC answers → the bar stays at the target (V2 `positionHoldsPendingSeek`).
4. VLC fails after a switch caused by an error → the app's own "unsupported" message once, no loop (V2 `failsOnce`).
5. SMB video whose server disappears → error message, no switch and no hang (V3 checklist).

### V1: Bundle libVLC
**Files:** `gradle/libs.versions.toml`, `extensions/extension/build.gradle.kts`, `patches/build.gradle.kts`, create `patches/.../media/VlcEnginePatch.kt`, `extension/media/vlc/VlcLibrary.java`; `NOTICE`.
**Produces:** `VlcLibrary.available(): boolean` (loads once, never throws), `VlcLibrary.get(Context): LibVLC` (background thread), `VlcLibrary.summary(): String`; patch resource root `vlc/lib/<abi>/*.so`.
- [ ] Add the Java classes to the extension; the `.so` files to the patch resources from the same artifact. Check that `org.videolan.libvlc.*` keeps its names in the `.mpe` dex and that the 65,536 method limit holds.
- [ ] Resource patch: add the bundled ABIs the app already has, plus x86_64 whenever it is bundled.
- [ ] Verify: patched APK has the three `.so` in armeabi-v7a; without the patch it has none; emulator (x86_64 build) loads the library. Record the size change.
- [ ] Commit `chore:`.

### V2: State and player (no app hooks)
**Files:** create `extension/media/vlc/VlcState.java` (pure Java), `VlcPlayer.java`; test `VlcStateTest.java`.
**Produces:** `VlcPlayer(Host, SurfaceView, String uri)` with `open(long ms, boolean play, float speed, float volume)`, `play()`, `pause()`, `seekTo(long)`, `setSpeed(float)`, `setVolume(float)`, `positionMs()`, `durationMs()`, `release()`; `Host.onReady(durationMs, w, h)`, `onState(int)` (1 buffering, 2 playing, 3 paused, 4 ended — the page's own values), `onError(Throwable)`.
- [ ] Tests first (names above, plus `staleEventsIgnored`, `positionAdvancesWithSpeed`, `positionNeverPassesDuration`), run, implement, run.
- [ ] Commit `chore:`.

### V3: Bridge and switching
**Files:** create `patches/.../media/PlayerBridge.kt` (from `GifAsVideoPatch.kt`: page lookup, `buildPlayer`, `buildCallbacks`, `staticBridge`), modify `GifAsVideoPatch.kt`; create `extension/media/vlc/VlcVideoBridge.java`, `VlcSwitch.java` (pure decision), `VlcHooks.java`; test `VlcSwitchTest.java`.
**Produces:** `VlcSwitch.onSize(String mode, int w, int h): boolean`, `VlcSwitch.onError(String mode, int code, boolean alreadyVlc): boolean`.
- [ ] `VlcSwitchTest`: 3840×2160 and 2160×3840 and 2049×1000 switch; 2048×2048 and 1596×1996 do not; codes 3003/4001/4005 switch, 2005/4006/5001 do not; `original` never; already VLC never.
- [ ] Move the shared builder; the GIF patch must generate the same smali as before (compare the patched classes).
- [ ] Hooks: page stores the wrapping bridge; `VideoPlayerView` size method; page error callback; `MediaHooks.onPlayerError` remembers the code.
- [ ] Emulator checklist: 4K AVC/HEVC, normal MP4 (not switched), WMV, seek, ±10 s, speed, pause, end and replay, swipe away, rotate, screen off/on, SMB, server stopped, GIF again.
- [ ] Commit `feat:`.

### V4: Setting, diagnostics, licence
**Files:** `ModSettings.java`, `settings/SettingsPages.java`, `VlcHooks.summary`, `docs/DESIGN.md`, `README.md`.
- [ ] Preview page: "再生エンジン / Playback engine" with 自動 / 常に元のプレイヤー / 常に VLC; shown only when the patch is installed. Diagnostics: process ABI, last engine and reason, lost frames. Licence row with the source location.
- [ ] Verify, whole-branch Opus review, fixes, merge, push, release, HANDOFF.
