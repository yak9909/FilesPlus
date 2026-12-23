# CLAUDE.md — FilesPlus

Morphe patch bundle that adds features to **Files by Google** (`com.google.android.apps.nbu.files`) without changing its UI.
Design: `docs/DESIGN.md` (source of truth, Japanese). Build/apply procedure: `docs/BUILD_PROCEDURE.md`.
Talk to the user in Japanese.

## User environment (do not assume otherwise)
- Device: OPPO A54 5G (Snapdragon 480, arm64, ColorOS). **Non-root. Avoid adb.** Diagnostics must be in-app ("Mod 設定 → 診断").
- Files is a **system app** on the device → the patched app must use a different package name.
- Patches are applied on the phone with **Morphe Manager**; remote patch source = this GitHub repo.
- Keep the original UI design. New UI only as items in existing menus, long-press, or on-demand bottom sheets.
## Repository / release
- GitHub: https://github.com/yak9909/FilesPlus (public). Use `gh` for GitHub operations (account `yak9909`).
- Work on `dev`; merge `dev` → `main` for stable (no squash).
- **Pushing `dev` needs no user confirmation** (user, 2026-11-23), even when `feat:`/`fix:` commits make a release. Push after a task is reviewed, committed and merged. **Merging `dev` into `main` (stable) is Claude's call (user, 2026-12-15)**: merge when a feature/stage is finished, emulator-verified (ART 0) and the final review has no open Critical/Important; on-device checks are batched later by the user and do not block it. Exception (Claude's ruling 2026-12-15): the **first** stable release (main is still the initial commit) waits until the user's on-device batch check has passed once, because dev.19/20 once crashed only on the phone. Semantic commits: `feat:` / `fix:` create releases (CI `release.yml`), `chore:` does not.
- Never hand-edit generated files: `patches-list.json`, `patches-bundle.json`, `CHANGELOG.md`.
- Build: `./gradlew buildAndroid` → `patches/build/libs/patches-*.mpp` (needs JDK 21: `C:\Program Files\Java\jdk-21.0.3`; jdk-26 breaks tools; Android SDK; GitHub token with `read:packages`).

## Local files (git-ignored)
- The project was renamed ModdedFiles → **FilesPlus** (2026-11-11). The local folder is still `E:/Projects/ModdedFiles` (renaming it would break Claude's session/memory path); worktrees go under `E:/Projects/ModdedFiles-wt/`.
- `original/` — original APKM (Files 1.13157.1011540316.0-release, versionCode 2081362, armeabi-v7a).
- `analysis/jadx/` — jadx 1.5.6 decompiled sources (`sources/defpackage/*` = obfuscated app code).
- `analysis/apktool/` — apktool 3.0.3 decoded resources/manifest (`res/`, `AndroidManifest.xml`).
- `analysis/tools/` — jadx, apktool.jar.
- Obfuscated names (e.g. `kwd`, `jpx`, `kxo`, `imh`) are valid **only for versionCode 2081362**. In patches, locate code with Morphe fingerprints (strings, resource IDs, unobfuscated classes), never by obfuscated names.

## How work is done (user, 2026-12-10): native implementation
- **The main session (Opus 5.5) implements everything itself** — design, code, build, verify, integration. No implementation workers and no subagent-driven development (user: "Subagent-Driven はやめて Native で実装"). Follow `superpowers:executing-plans` for plans, in a worktree under `E:/Projects/ModdedFiles-wt/<name>` (branch `w/<name>`).
- Design decisions go into `docs/DESIGN.md` (the spec; do not move it to `docs/superpowers/specs/`).
- 2026-12-10 user: the emulator may be started (ART checks before merges are unblocked). GIF-as-video plan (option A) approved.

Process (superpowers skills are installed; user rules below override the skills):
- **Ask all open questions at once (user, 2026-12-16)**: gather every decision first, then one AskUserQuestion with up to 4 questions. Never one question per turn (each stop stalls the work). Overrides the brainstorming skill's one-at-a-time rule.
- New feature with unclear requirements → `superpowers:brainstorming` (short). Items already specified in `DESIGN.md` skip it.
- Multi-task feature → `superpowers:writing-plans`, saved to `docs/plans/YYYY-MM-DD-<name>.md` (user location). Keep plans small: tasks, files, interfaces — not code transcripts. During a multi-task plan keep a ledger in `.superpowers/sdd/` (git-ignored) in addition to `docs/HANDOFF.md`.
- Completion → `superpowers:verification-before-completion`: never claim done/passing without fresh evidence (`bash scripts/build.sh --no-daemon` + `build/verify/` applying all patches to the original APK).
- **ART check before every merge that changes patches** (added 2026-11-23 after dev.19/20 crashed on the phone with a VerifyError that the build and patch application did not catch): start the emulator (`$LOCALAPPDATA/Android/Sdk/emulator/emulator.exe -avd fp31 -no-snapshot -no-audio -gpu swiftshader_indirect`, Android 12 x86_64, the user allowed it) and run `bash scripts/emu-verify.sh <abs .mpp>` → must print `Rejected methods: 0`. Smoke-test the touched screens on the emulator too (adb is fine on the emulator; only the user's phone is off-limits).
- Smali pitfall: `addInstructions(index > 0, smali)` does NOT remap the snippet's own labels (branches land `index` instructions early). Use `addInstructionsWithLabels` whenever a snippet with labels goes anywhere but index 0 of an empty method.
- Not used: `planning-with-files` (overlaps HANDOFF.md; its hooks add noise).
- Commit one task per commit (`feat:`/`fix:`/`chore:`) so CI does not make extra releases. The user's rules (merge/push/release, batched on-device testing) override superpowers' "do not stop between tasks".

Review (separate reviewer subagent, per `superpowers:requesting-code-review`; review only — never implementation):
- Reviewer model **Opus 5.5** for per-task reviews and the final whole-branch review; Sonnet only for trivial diffs and scoped re-reviews of small fix diffs.
- Hand the reviewer the diff as a file plus the requirements. Do not pre-judge findings.
- The main session fixes Critical/Important findings itself before merge; note Minor ones in HANDOFF.md.

## Notes that must survive /clear
- **Handoff at every stop (user, 2026-11-24)**: whenever work is finished or you need the user's decision, first update `docs/HANDOFF.md` (and the ledger) so the session can be cleared with `/clear` safely, then report/ask.
- Memory files may be lost when the session is cleared, so anything important lives here or in `docs/`.
- Key analysis findings and hook points are in `docs/DESIGN.md` §2 and per-feature sections.
- Third-party DocumentsProviders are NOT browsable inside Files (tapping launches the provider's app) → SMB uses its own browser (DESIGN §5.3).
