# 貼り付け・送るの「元に戻す」 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (this project: the main session implements natively; reviews only by an Opus subagent). Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** After a paste or a send finishes while the app is in front, show the app's own Material Snackbar "n 件を ○○ に移動しました ［元に戻す］"; pressing it reverses that one paste through the existing journaled engine.

**Architecture:** `finishPaste` snapshots the finished journal items into a pure-Java `PasteUndo.Record` (kept as "the last paste"). The undo runs on `TabMove.fileExecutor()` and reuses existing paths only: `TabMove.move` (rename back), `TrashActions` restore (cross-volume source back out of the FilesPlus trash), `FolderTrash` (copies into the FilesPlus trash). The Snackbar is the app's R8-renamed Material `Snackbar`, reached through a stub in the extension that the Clipboard patch replaces (same pattern as `SettingsPages.nativeChoices`).

**Tech Stack:** Java (extension, Android SDK only), Kotlin + smali (Morphe patches), javac-run self tests.

**Spec:** `docs/DESIGN.md` §5.14 (0.17). Related: §5.12.5 (trash restore, "name (1)"), §10.8 (undo = reverse job, only items whose destination stat matches).

## Global Constraints
- Worktree `E:/Projects/ModdedFiles-wt/undo`, branch `w/undo`, BASE = dev `4bbb106`. Ledger `.superpowers/sdd/2026-12-16-paste-undo/progress.md`.
- Only the **last** paste/send can be undone. Starting a new paste makes the older record stale.
- Nothing is deleted permanently: copies and the destination side of a cross-volume move go to the FilesPlus trash.
- Name clash at the original place → "name (1)" (the engine's existing conflict naming).
- Items whose destination changed or vanished are not undone; they are counted.
- Snackbar duration 6000 ms, action text = original `R.string.undo_action` (resolved with `getIdentifier("undo_action","string",pkg)`).
- App not in front at finish (`ForegroundActivity.current() == null`), or the Snackbar path throws → today's toast, unchanged.
- No obfuscated names in patches: fingerprints only (strings, signatures, unobfuscated classes). Snackbar make is found by the string `"No suitable parent found from the given view. Please provide a valid view."` and the signature `(Landroid/view/View;Ljava/lang/CharSequence;I)L<cls>;` static.
- Commits: one per task; `feat:` for U3 only (the user-visible release), `chore:` for U1/U2 internal steps if they ship nothing visible, `fix:` for review fixes.
- ART check (`bash scripts/emu-verify.sh <abs mpp>` → `Rejected methods: 0`) before the merge.

## Review Focus
1. Undo pressed while another paste is running or after a newer paste finished → must refuse with a toast ("もう元に戻せません" / "Can no longer undo"), touch nothing. (U2 test `staleTokenRefused`, `busyRefused`.)
2. Cross-volume cut whose trash restore fails for one item → that item's destination copy must stay (never both gone). (U1 test `copyMoveTrashOnlyAfterRestore`; U2 emulator check.)
3. Destination item edited/renamed/deleted by the user before undo → skipped and counted, others still undone. (U1 `changedDestinationSkipped`, `missingDestinationSkipped`.)
4. Original place now holds an item with the same name → restored as "name (1)", reported as renamed. (U2 emulator check with a recreated file.)
5. Process killed mid-undo → the journal of the reverse move recovers like any paste (no new recovery code); the trashed copy is visible in the FilesPlus trash. (Covered by reuse; note in ledger, emulator force-stop once.)

---

### Task U1: `PasteUndo` core (pure Java)

**Files:**
- Create: `extensions/extension/src/main/java/app/filesplus/extension/ops/PasteUndo.java`
- Test: `extensions/extension/src/test/java/app/filesplus/extension/ops/PasteUndoTest.java` (plain `main`, prints `ALL PASS`, like `TrashStoreTest`)

**Interfaces:**
- Produces:
  - `enum PasteUndo.Kind { RENAME, COPY_MOVE, COPY }`
  - `final class PasteUndo.Entry { Kind kind; String source; String target; String trashed; Fs.Stat targetStat; }` — `trashed` is the source's FilesPlus trash path (COPY_MOVE only, from `JournalTrash.path(fs, item)`; make that method package-visible or add `public static String trashPath(Fs, Journal.Item)`).
  - `final class PasteUndo.Record { String token; long finishedAt; String destination; List<Entry> entries; }`
  - `static Record PasteUndo.capture(Fs fs, Journal.Job job)` — one Entry per item with phase `DONE` and a non-null `target()`; mode `COPY` → `COPY`, else item `pathKind` RENAME/COPY_MOVE; `targetStat = fs.lstat(target)`; token = `job.id`. Empty entries → returns null.
  - `static Plan PasteUndo.plan(Fs fs, Record record)` → `Plan { List<Entry> ready; int changed; }`. An entry is ready when `fs.lstat(target)` matches `targetStat`: file → same type, size, mtime, inode; folder → same type and inode.
  - Static holder: `static void remember(Record)`, `static Record last()`, `static void forget(String token)`, `static boolean current(String token)`.

- [ ] Step 1: Write `PasteUndoTest` with a fake/temp-dir `LocalFs`-free `Fs` stub or a temp dir + `LocalFs` (whichever `TrashStoreTest` uses): tests `captureSkipsUnfinished`, `captureCopyMode`, `changedDestinationSkipped` (file size changed → changed=1), `missingDestinationSkipped`, `folderContentChangeStillReady` (folder inode same → ready), `staleToken` (`remember(a); remember(b); current(a.token) == false`), `copyMoveTrashOnlyAfterRestore` is a U2 ordering rule — here only assert `capture` fills `trashed` for COPY_MOVE.
- [ ] Step 2: Run javac+java (command below) → FAIL (class missing).
- [ ] Step 3: Implement `PasteUndo`.
- [ ] Step 4: Run → `ALL PASS`. Command: `javac -encoding UTF-8 -d <out> ops/Fs.java ops/LocalFs.java ops/Journal*.java ops/VerifiedCopy.java ops/Recovery.java ops/PasteUndo.java PasteUndoTest.java && java -cp <out> app.filesplus.extension.ops.PasteUndoTest` (copy the exact source list from `task-s7-verify.ps1`'s journal step and add the new files).
- [ ] Step 5: Commit `chore: Add the paste undo record and plan`.

### Task U2: Running the undo

**Files:**
- Create: `extensions/extension/src/main/java/app/filesplus/extension/move/PasteUndoRunner.java`
- Modify: `move/MoveQueue.java` (`finishPaste`: capture + remember; `paste(...)` start: `PasteUndo.forget` of the old record), `trash/TrashActions.java` (extract a synchronous `static RestoreCount restoreNow(Context app, File root, List<String> opIds)` used by `restore`), `foldertabs/FolderTrash.java` (public `static boolean trash(Context app, File path)` wrapping `moveToTrash`/`moveFileToTrash` + `refreshMediaStore`, the same way the folder delete does).
- Test: extend `PasteUndoTest` only for pure parts; the rest is emulator-checked.

**Interfaces:**
- Consumes: U1 `PasteUndo.*`.
- Produces: `static void PasteUndoRunner.undo(Context app, String token, Consumer<String> done)` — `done` gets the toast text on the main thread.

Behavior (on `TabMove.fileExecutor()`):
1. If `!PasteUndo.current(token)` or a paste is in flight (the same busy check `SendTo` uses: "処理中です") → done("もう元に戻せません" / "Can no longer undo"); nothing else.
2. `PasteUndo.forget(token)` first (one undo only), then `plan`.
3. RENAME entries: group by original parent; `TabMove.move(app, targets, parent)` (creates missing parents like `TrashActions.ensureFolders`).
4. COPY_MOVE entries: `restoreNow(root of source volume, [trash opId of entry])`; **only for those restored**, `FolderTrash.trash(app, target)`. A failed restore leaves the copy.
5. COPY entries: `FolderTrash.trash(app, target)`.
6. Text: "n 件を元に戻しました" (+ "（m 件は名前を変えました）") (+ " m 件は戻せませんでした"); English likewise. Put the strings in a small `UndoText` (or reuse `TrashText` style) with ja/en.

- [ ] Step 1: Extract `restoreNow` from `TrashActions.restore` (no behavior change) and `FolderTrash.trash`; build (`bash scripts/build.sh --no-daemon`) passes, trash self test still ALL PASS on the emulator.
- [ ] Step 2: Implement `PasteUndoRunner` and the `MoveQueue` hooks; temporary entry for testing: diagnostics button "Undo last paste" (keep it: it is useful when the Snackbar was missed — label "直前の貼り付けを元に戻す").
- [ ] Step 3: Emulator: same-volume cut → undo (back in place), copy → undo (copy in FilesPlus trash), SD↔internal cut (virtual SD) → undo (source back, copy in trash), name clash → "(1)", edited destination → counted, undo twice → refused, undo during a running large paste → refused.
- [ ] Step 4: Commit `chore: Run the paste undo through the journaled move and the trash`.

### Task U3: The Snackbar

**Files:**
- Create: `extensions/extension/src/main/java/app/filesplus/extension/ui/NativeSnackbar.java` — stub `public static Object make(View anchor, CharSequence text, int ms)` (throws), `public static void setAction(Object bar, CharSequence label, View.OnClickListener l)` (throws), `public static void show(Object bar)` (throws); and `public static boolean showUndo(Activity a, CharSequence text, Runnable undo)` that calls them inside try/catch and returns false on any Throwable.
- Modify: `patches/.../clip/ClipboardPatch.kt` (+ fingerprints file) — replace the three stubs with calls to the app's `make` (string fingerprint above), its `(CharSequence, View$OnClickListener)V` final method on the same class (setAction — the only such method), and `show` (the no-arg method of the superclass that `make`'s class inherits and the app calls right after `setAction`; find it in R0 by fingerprint on the superclass, e.g. the method that reads the duration via the overridden `a()I` and calls the static manager singleton; record the final fingerprint in DESIGN §5.14).
- Modify: `move/MoveQueue.reportPaste` — when there is a current undo record for this paste and `completed > 0` and `ForegroundActivity.current() != null`: post to main, `NativeSnackbar.showUndo(activity, pasteMessage(...), () -> PasteUndoRunner.undo(...toast))`; if it returns false → the old toast.
- Anchor: `activity.findViewById(android.R.id.content)`; if R0 shows the bar under the bottom navigation, anchor to the first `CoordinatorLayout` found under the content instead (record the choice in ledger).

- [ ] Step 0 (R0): confirm the three fingerprints each match exactly one method in versionCode 2081362 (harness on `patches/build/classes/kotlin/main`, as in earlier R0s).
- [ ] Step 1: Stubs + patch; verify script: all patches apply, the new fingerprints match 1.
- [ ] Step 2: Emulator: paste, send (from preview and selection), large paste (service) — bar appears with "元に戻す"; press → undone + toast; background during paste → toast only; rotate while bar shows → no crash. ART 0.
- [ ] Step 3: Commit `feat: Offer undo for the last paste or send`.

### Task U4: Finish
- [ ] DESIGN §5.14: add the found fingerprints and what was learned (chore). HANDOFF + "実機で見る点" for undo.
- [ ] Verify script `build/verify-out/task-undo-verify.ps1` (copy of `task-s7-verify.ps1` + PasteUndoTest + the Snackbar fingerprints) ALL PASS; ART 0.
- [ ] Opus whole-branch review (diff file + DESIGN §5.14 + this plan); fix Critical/Important; merge `w/undo` → dev, push, check the Release run.
