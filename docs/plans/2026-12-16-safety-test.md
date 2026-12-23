# 安全確認テスト (S8) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (this project: the main session implements natively; reviews only by an Opus subagent). Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A row "安全確認テスト" in Mod 設定 → 診断 that, in one run on the user's phone, checks the real copy / move engine and answers DESIGN §9 #11–#14, and leaves nothing behind.

**Architecture:** The engine scenes are pure Java in `ops` (they take an `Fs`, two places and a private `Journal`), so the same code runs on the JVM with an in-memory `Fs` and on the phone with `LocalFs`. A `HookFs` wrapper injects the one-byte corruption and the foreign write into a reservation. An Android class runs the speeds, the scenes, the MediaStore checks and the cleanup on its own thread; the settings page only starts it and shows the report.

**Tech Stack:** Java (extension, Android SDK only), javac-run self tests. No patch (Kotlin / smali) change.

**Spec:** `docs/DESIGN.md` §10.13 (0.18). Related: §10.3–10.6, §9 #11–#14.

## Global Constraints
- Worktree `E:/Projects/ModdedFiles-wt/selftest`, branch `w/selftest`, BASE = dev (this plan's commit). Ledger `.superpowers/sdd/2026-12-16-safety-test/progress.md`.
- Never call `MoveQueue.paste`, `TabMove.move` / `transfer`, `OperationJournal.*`, `Clipboard.*`, `DestinationHistory.*`, `PasteUndo.*`: they touch the user's journal, undo record, history or clipboard. Allowed reads: `MoveQueue.pasting()`, `FolderTrash.mediaPathsOf`, `LocalFolders.roots`.
- Never write below `<volume>/.FilesPlus/trash`.
- Run id `<t>` = `yyyyMMdd-HHmmss-<6 hex>`. Hidden work folder `<volume>/.FilesPlus/selftest/<t>/`; visible folder `<volume>/Pictures/FilesPlus-selftest-<t>/`.
- `.FilesPlus/.nomedia` stays if the test created it (the trash needs it); `.FilesPlus/selftest` and a `Pictures` folder the test created are removed when empty.
- Volumes = `LocalFolders.roots`; below 256 MB free → that volume's items are SKIP. Speed file 32 MB. Own single thread; a second start while one runs, or a start while `MoveQueue.pasting()`, is refused with a toast.
- Line kinds: `PASS` / `FAIL` / `SKIP` (reason) / `INFO`.
- `ContentResolver.delete` only for a row whose exact path is below this test's own folder and `lstat` says the file is gone (I8).
- Links are never followed; another device (mount) is never entered (I6).
- Commits: T1 `chore:`, T2 `feat:`, T3 `feat:`, T4 `chore:`.

## Review Focus
1. The recursive cleanup is handed a path outside the test's own folders (wrong root, `..`, a link in place of `.FilesPlus` / `Pictures` / the run folder) → refuses, deletes nothing. (T1 `cleanupRefusesForeignPaths`, `cleanupRefusesLinkedParent`, `cleanupDoesNotFollowLinks`.)
2. The engine retries a hash mismatch once → a corruption of only the first readback would "pass" without testing anything. (T1 `corruptHitsBothAttempts`: 2 corrupted readbacks counted.)
3. The process dies in the middle → the next run removes the leftovers, trashed rows included, and says how many. (T3 emulator force-stop.)
4. No SD card, or the SD is full / read-only → SKIP with the reason, the internal part still runs, cleanup still runs. (T2 emulator with the virtual SD unmounted.)
5. The settings page is left or rotated during the run → no crash, the result is in the log and the row's subtitle. (T2 emulator.)

---

### Task T1: Pure core

**Files** (package `app.filesplus.extension.ops`, main and test source roots of `extensions/extension`):
- Create: `SafetyReport.java`, `HookFs.java`, `SafetyFolders.java`, `SafetyScenes.java`
- Test: `SafetyTestCoreTest.java` (plain `main`, own in-memory `Fs` with two devices, `appendJournal`, `CrossDevice`, links), runner `build/safety-test/run.sh` (copy of `build/undo-test/run.sh`)

**Interfaces — Produces:**
- `SafetyReport`: `void check(String name, boolean ok, String detail)`, `skip(String name, String why)`, `info(String name, String value)`; `int passed, failed, skipped`; `String text()` (lines, last line `PASS n / FAIL n / SKIP n`).
- `HookFs(Fs base)` implements `Fs` by delegation: `void corruptReadsOf(Predicate<String> path)` (flips the first byte read from each matching `openRead`; `int corrupted` counts streams), `void intrudeInto(String path, byte[] bytes)` (the next `createExclusive(path)` writes `bytes` through the same handle when it is closed, once).
- `SafetyFolders`: `static String runId(long millis, int random)`; `static String hidden(Fs, String root, String id)`; `static String visible(Fs, String root, String id)`; `static List<String> leftovers(Fs, String root)` (both kinds, exact id pattern, real directories only); `static int remove(Fs, String root, String path)` (entries removed; throws `IOException` unless `path` is exactly one of the two forms below `root` and every parent below `root` is a real directory on the root's device); `static long trashedExpiry(String fileName, String original)` (seconds from `.trashed-<seconds>-<original>`, -1 if not that form).
- `SafetyScenes.Place { String volume, work; boolean removable; }` (`work` = the hidden run folder on that volume) and `static void run(Fs fs, Place internal, Place second /* null = no second volume */, Journal journal, byte[] content, SafetyReport report)`; `static JournalPaste.Outcome transfer(Fs fs, Journal journal, Journal.PathKind kind, String source, String sourceVolume, boolean sourceRemovable, String destination, Place destinationPlace)` (begins a one-item job with `parent = lstat(destination)`, runs `JournalPaste.transfer` with a fresh `VerifiedCopy.Job`, records failure with `JournalPaste.fail`, closes the job; T3 uses it).

**Scenes** (each with its own folders, own `VerifiedCopy.Job`):
- copy internal → second (`COPY`): content hash equal, source unchanged, no `.part` in the destination.
- move second → internal (`COPY_MOVE`, `sourceVolume` = `<second.work>/vol`, source below it): content equal, source gone, the file is in `<vol>/.FilesPlus/trash/<trashId>/` with `manifest.json`. SKIP without a second volume.
- one byte broken: `Failure(HASH_MISMATCH)`, 2 corrupted readbacks, source unchanged, destination folder empty, item phase `FAILED`.
- taken name: result is `name (1).bin`, the earlier file is unchanged.
- foreign write into the reservation: the foreign bytes stay at `name.bin`, the copy is at `name (1).bin`.

- [ ] Step 1: Write `SafetyTestCoreTest`: `scenesAllPassWithTwoVolumes`, `scenesSkipTheMoveWithOneVolume`, `corruptHitsBothAttempts`, `sceneFailsWhenTheEngineIsBroken` (an `Fs` whose rename loses a byte → report has FAIL, so the scenes can fail), `cleanupRemovesOnlyTheRun`, `cleanupRefusesForeignPaths` (`/vol`, `/vol/Pictures`, `/vol/.FilesPlus/trash/x`, `/vol/Pictures/../DCIM`, another root), `cleanupRefusesLinkedParent`, `cleanupDoesNotFollowLinks` (a link inside is unlinked, its target stays), `leftoversIgnoreOtherNames`, `trashedExpiryParses` (`.trashed-1800000000-a.png`, `a.png`, `.trashed-x-a.png`).
- [ ] Step 2: `bash build/safety-test/run.sh` → fails to compile (classes missing).
- [ ] Step 3: Implement the four classes.
- [ ] Step 4: `bash build/safety-test/run.sh` → `ALL PASS`.
- [ ] Step 5: Commit `chore: Add the safety test core`.

### Task T2: The run on the phone and the diagnostics row

**Files:**
- Create: `extensions/extension/src/main/java/app/filesplus/extension/diag/SafetyTest.java`
- Modify: `settings/SettingsPages.java` (`diagnostics()`: the row after "貼り付けの判定テスト")

**Interfaces:**
- Consumes: T1.
- Produces: `SafetyTest.start(Context app, boolean ja, Consumer<String> done)` → `Start { STARTED, RUNNING, PASTING }` (`done` on the main thread); `static String lastSummary(Context, boolean ja)` (SharedPreferences `filesplus_safety`: date, counts). T3 adds its checks in `body`.

**Behavior:** previous leftovers removed first (INFO count) → device line (model, Android version, all-files access) → per volume: path, free space, write / read / SHA-256 MB/s (random data, generation not timed; read line says "キャッシュ込み") → scenes → cleanup in `finally` → "cleanup: nothing left" check. Confirmation dialog first (`bridge.dialog` + `reportView`, buttons 開始 / キャンセル, text: about 100 MB on each volume, temporary test pictures in `Pictures`, about 1 minute); result via `report(...)` and `DiagLog`, subtitle updated.

- [ ] Step 1: Implement; `bash scripts/build.sh --no-daemon` → `BUILD OK`.
- [ ] Step 2: Emulator with the virtual SD mounted: run → FAIL 0, the cross-volume move is PASS (not SKIP). Speeds are plausible.
- [ ] Step 3: Emulator: SD unmounted → SKIP with reason, rest PASS; second start while running → toast; leave the page and rotate during a run → no crash, subtitle and log have the result.
- [ ] Step 4: After a run: `find` over `/sdcard` and the SD for `selftest` → nothing; the list of `.FilesPlus/trash` and the size of the app's `files/modkit/journal` are the same as before the run.
- [ ] Step 5: Commit `feat: Add a safety test to the diagnostics`.

### Task T3: MediaStore checks (#11, #12, #14)

**Files:**
- Create: `extensions/extension/src/main/java/app/filesplus/extension/diag/SafetyMedia.java`
- Modify: `diag/SafetyTest.java` (call it per volume; remove MediaStore rows in the cleanup)

**Interfaces:**
- Consumes: `SafetyScenes.transfer`, `SafetyFolders`.
- Produces: `SafetyMedia(Context, Fs, Journal, SafetyReport)`; `void reservation(Place, String visible)` (#11), `void trash(String visible)` (#12), `void hidden(String volume, String visible, String hiddenWork)` (#14), `static int removeRows(Context, Fs, String folder)` (rows below one test folder, trashed and pending included, after the files are gone), `static int rows(Context, String folder)`.

**Checks:**
- Scans go through `MediaScannerConnection.scanFile` with a listener, a latch and a 30 s limit (time-out = FAIL line), with the same path sets as `TabMove.syncMediaStore` / `FolderTrash.refreshMediaStore`. No sleeps.
- #11 file: copy a PNG inside the visible folder with `transfer(COPY)`. INFO right after the commit and PASS / FAIL after the scan: exactly 1 row at the target, `media_type` = image, size equal; 0 rows at the `.part` path.
- #11 folder: scan the source folder's 2 PNGs, rename the folder with `transfer(RENAME)`; after the scan 1 image row at each new path, 0 at each old path.
- #12 (API ≥ 30, else SKIP): direct `update(is_trashed=1)` on the test's own row; query with `QUERY_ARG_MATCH_TRASHED`: `is_trashed` = 1, the file is `.trashed-<s>-<name>`; INFO days from the name and from `date_expires`, owner, all-files access; `update(is_trashed=0)` → original name, same SHA-256. Last line: own files only, other apps' photos are checked by hand.
- #14: `.FilesPlus/.nomedia` exists or can be made; a scanned visible folder with a PNG (image row = 1 first) is renamed below the hidden work folder; after the trash's scan 0 rows in `MediaStore.Images` at the old and the new path (INFO: `Files` rows and their `media_type`).

- [ ] Step 1: Implement; build OK.
- [ ] Step 2: Emulator with SD: FAIL 0, or each FAIL explained in the ledger as a property of the device (a FAIL is an answer here, not something to hide).
- [ ] Step 3: Emulator: `content query` for `_data LIKE '%selftest%'` (trashed included) → no rows; the original trash screen is empty of test pictures.
- [ ] Step 4: Emulator: `am force-stop` while the MediaStore part runs, run again → "前回の残りを片付けた: n 件" (n > 0), nothing left afterwards (as T2 Step 4 and T3 Step 3).
- [ ] Step 5: Commit `feat: Check MediaStore behavior in the safety test`.

### Task T4: Finish
- [ ] DESIGN: §10.13 "S8 で分かったこと" (emulator results), §10.12 S8 = done. HANDOFF: 実機で見る点 (run the test and paste the text; delete a camera photo in the app → original trash shows it → restore; a photo in a folder deleted to the FilesPlus trash disappears from the gallery app).
- [ ] `bash build/safety-test/run.sh` ALL PASS; build OK; `bash scripts/emu-verify.sh <abs mpp>` → 17 applied, `Rejected methods: 0`.
- [ ] Opus whole-branch review (diff file + DESIGN §10.13 + this plan); fix Critical / Important; merge `w/selftest` → dev, push, check the Release run.
