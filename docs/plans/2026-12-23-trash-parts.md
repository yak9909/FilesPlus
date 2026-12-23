# FilesPlus trash: readable names and partial restore (S7b-2)

Spec: `docs/DESIGN.md` §5.12.5 "一部だけ戻す・読める名前". Branch `w/trash2`, worktree `E:/Projects/ModdedFiles-wt/trash2`. Executed natively by the main session.

## P1 Pure core (`ops/`, JVM tests)
- `TrashStore.Entry`: `dirName` (folder now) and `opId` (from the manifest). `trashedPath` must be `<trash>/<opId>/<leaf>` and maps to `<opDir>/<leaf>`.
- `TrashStore.find(entries, id)`: folder name first, then a unique manifest id. `expired` skips busy folder names and ids. `opFolderOf(path)`: the op folder name of a path in a trash.
- `TrashStore.tidyNames(fs, volumeRoot, entries, busy, stamp)`: renames; `label(leaf, stamp, n)`: 255 UTF-8 bytes.
- New `TrashRestore`: `back(fs, sources, folder, mover)` merges folders, one mover call per destination folder; `partFolder(entry, root, path)`; `prune(fs, entry, path)`.
- Tests: rename of old entries, busy, clash, dot name, long name; merge at two levels, "(1)", failed mover keeps the op, prune, last child, bad paths.

## P2 Android side
- `OperationJournal.busyTrashIds`: also the op folder holding an unfinished item's source.
- `TabMove.restoreFromTrash(context, List, destination)`; `trashItem` accepts `<op>/<item>` and below.
- `TrashActions`: `restoreNow` through `TrashRestore`; `restoreParts`; `tidy` with the 1 s start limit, called by `TrashHooks.open`.
- `TrashSelfTest`: names, part, merge.

## P3 Menus
- `TrashUi.Target` gets `part` (restore only); file and folder rows, selections; top menu says "Restore all". `ClipHooks.popup/list` pass file rows too.

## P4 Verify and finish
- JVM tests, build, 18 patches on the original APK, ART 0, on-device self test.
- Emulator: entries made by dev.50 before the update; one photo then the rest; last child; SD<->internal cut -> open trash -> undo; open during a large paste; list refresh; select all; delete and purge of a renamed entry.
- Opus review, fix Critical/Important, merge to dev, push, Release, HANDOFF.
