# 引き継ぎメモ（最終更新: 2026-12-10）

/clear のあとに作業を再開するためのメモ。まず `CLAUDE.md`（運用ルール）を読むこと。済んだ作業の経緯は git の履歴（このファイルの過去の版）にある。

**再開したら、作業に入る前に必ず superpowers のスキルを Skill ツールで読み込むこと（ユーザー指示 2026-11-12）。** 最低限 `superpowers:using-superpowers` を読み、そのうえで作業に合うものを読み込んで従う（調査・設計 → `superpowers:brainstorming`／計画書 → `superpowers:writing-plans`／計画の実行 → `superpowers:executing-plans`（メインが自分で実装）／レビュー → `superpowers:requesting-code-review`・`superpowers:receiving-code-review`／完了の判断 → `superpowers:verification-before-completion`）。CLAUDE.md のユーザールールはスキルより優先。

## 進行中 — まずここ
- **決まり（2026-12-10）**: 実装はメインのセッションが自分で行う（ネイティブ）。レビューだけ Opus のサブエージェント。エミュレーターは起動してよい。GIF の案 A は承認済み。GIF（DESIGN §5.6）は S6・S7 より先（11-27 の決定）。
- **Task 16（ストレージブラウザのプレビューが、押したファイルの 1 つ前から始まる）: 済み**（worktree `../ModdedFiles-wt/previewindex`、branch `w/previewindex`、BASE 59f1d61、指示書 `../ModdedFiles-wt/research/task-16-brief.md`、報告 `../ModdedFiles-wt/research/task-16-report.md`）。原因は `docs/research/2026-11-27-preview-index-p0.md`（窓の先頭の項目を消した分を、番号の計算が数えない。元アプリにもある誤り）。直し: 番号を「ファイルの窓の先頭 max(0, c−d) ＋ 窓のファイルの中の位置」に替える。**済み（2026-12-10、d1af96f fix、merge fcd9019、push 済み）**: verify ALL PASS、ART 0、Opus 承認（Critical・Important なし）。エミュレーターで 220 枚の番号入り画像のフォルダ `/sdcard/T16`（ファイル 3 列）を下まで送り「200」を押す → プレビューは 200（ログ `start index 198 -> 200, window offset=100, removed=2`）。Minor: M1 直しが共有のブラウザのフックの中にあり、その厳しい検査が外れると Clipboard・Switch view・SMB in storage browser・Storage grid columns も一緒に失敗する（今の版では起きない。別パッチに分けるか runCatching にする案）／M2 その 4 つを全部外すと直しも入らない／M3 作業用のレジスタを上から読んで選んでいる（ほかのパッチが `hum.a` を先に変えると壊れうる）。実機で見る点: 150 件を超えるフォルダをグリッドで下まで送り、押したファイルが開くか。エミュレーターのファイルの列数は今 3。
- **S5（journal と回復、診断の「操作の記録」「未完了の操作」）: 実装済み・未コミット**（worktree `../ModdedFiles-wt/screens`、BASE 59f1d61、ledger `../ModdedFiles-wt/screens/.superpowers/sdd/2026-11-12-original-screens/`）。verify 通過（ALL PASS、dex 54,986）。Opus レビュー: Critical 0、Important 5（`task-s5-review.md`）。**12-10 にメインが直し 1 回目を実装（未コミット、直し前の状態は ledger の `s5-before-fix1.diff`）**: I-1 旧記録は残ったパスだけ残して次の起動で試し直す（`Clipboard.Legacy`、`reported` の印で 1 回だけ通知）／I-2 起動時のトーストは前回のトースト以降の回復の記録だけ（SharedPreferences `filesplus_journal` の `toastedAt`、項目の `recoveryAt`）／I-3 項目ごとのファイル操作を `ops/JournalPaste.java` に移し、TabMove とテストが同じコードを通る。テストに EXDEV の予備・SD が元（再マウントで inode が変わる）・名前の衝突 2 種・ゴミ箱への移動の失敗 2 種を足し、unlink・rmdir を正確なパスで照合／I-4 フォルダの項目のファイルごとの目録とハッシュは sidecar `files/modkit/journal/<opId>-<n>.list`（世代と件数で照合、無い・足りないときは RETRY で、ゴミ箱へは移さない。保持は日ファイルと一緒に消し、未完了の仕事のものは残す）／I-5 ゴミ箱へ移せず元が残ったら `FAILED`（`SOURCE_TRASH_FAILED`）で確定し、ゴミ箱の予約と書きかけの目録も消す／Minor 予約の 2 秒の猶予をすべてのボリュームに、日ファイルの名前で通常のファイルでないものは飛ばして記録。ビルド OK、journal の自己テスト ALL PASS（クラッシュ点 599、確認 23、ランダム 1000 回）。verify ALL PASS（拡張 dex 55,049）、報告に「Fix round 1」を追記。**`w/screens` に 63f18b0（feat、S5＋直し）をコミットし、dev を取り込んだ（f3b9782）。取り込み後の verify も ALL PASS（拡張 dex 55,057）。Opus の再レビューは利用枠で途中停止 → 途中の所見は ledger の `task-s5-rereview-partial.md`（Journal.java は問題なし。残りの確認順もそこに）。12-10 の 5 時間枠の上限で止めた（リセット 12:50）。** **12-10 夕方: 取り込み後の mpp（`screens/patches/build/libs/patches-1.0.0-dev.35.mpp`）で ART 0 を確認済み。新しい Opus レビュアーに再レビューを出した（差分 `task-s5-rereview.diff`＝59f1d61..63f18b0、結果は ledger の `task-s5-rereview.md` に書かれる。無ければ途中で止まったので出し直す）。エミュレーターに試験用のファイルを作った: `/sdcard/S5/a.bin`（md5 376371f4…）、`/sdcard/S5/fold/{f1.bin,sub/f2.bin,empty/}`、SD `/storage/FE1F-1CED/S5sd/b.bin`（md5 86f97988…）。5 時間枠 90% で止めた（リセット 17:50）。** **再レビュー済み: Approved（Critical 0・Important 0・Minor 7、I-1〜I-5 すべて解消。全文 `task-s5-rereview.md`。Minor は ゴミ箱に空の manifest.json が残る（S7 の一覧で無視する）／FAILED の記録の書き込みや元の確認が I/O エラーだと次の起動でゴミ箱へ移る（まれ）／旧記録の「報告済み」の印がトーストより先 ほか）。** **次: エミュレーターで普通の貼り付け（内部 ⇔ SD のファイルとフォルダ、同じフォルダへのコピー、衝突する切り取り）と、途中でプロセスを止めて再起動したときの回復、診断の 2 行 → 新しい Opus レビュアーで再レビュー（`task-s5-review.md`・指示書・差分は 59f1d61 から）→ dev にマージ → push。**
- **その次**: Task 15（ストレージブラウザのグリッドで動画にも名前を出す。DESIGN §5.12.7 の先頭、`task-15-brief.md`。worktree `screens` で S5 のあと、`feat:`）→ GIF（計画書 `docs/plans/2026-11-27-gif-as-video.md`、G1 → G2 → G3、新しい worktree `../ModdedFiles-wt/gif`、branch `w/gif`）→ DESIGN §10.12 の順で S6（OpEngine、前面サービス、大きな貼り付け）→ S7（ゴミ箱の UI と purge。今は SD へ移した元が自前のゴミ箱に溜まるだけで、内部の空きは増えない）。
- main への安定版のマージはユーザーが決める。

## 実機で見る点（ユーザーが最後にまとめて確かめる。未確認）
- SMB: 共有なしの接続で共有のルートを何度か開く（STATUS_FILE_CLOSED のやり直し、dev.35）／本物の SMB 共有（空・中身あり）を All storage から開く、書き込みの項目が出ない、接続を消したあとの行（Task 7）／ルートに戻るときの長い読み込みが起きたら、すぐ 設定 → FilesPlus → 診断 → SMB の「Copy thread dump」を貼ってもらう（Task 12）／名前・ホスト・共有を変えてすぐホームと SMB 画面に出るか、左スワイプの削除、回転、「Last folder」（Task 14）。
- 貼り付け・移動: 内部 ⇔ SD のファイルとフォルダの貼り付け（中にサブフォルダ・空のフォルダ）、SD の DCIM・Pictures・Music への貼り付け、移動した写真が元のカテゴリから消える、ゴミ箱の写真が画像に出ない、空き不足と「元のファイルは残しました」のトースト、コピー中に止めて再起動したときの `.part` の後片付け（S4a）／ColorOS で空のフォルダへの rename が断られないか、SD の FAT/exFAT で「元を残しました」が誤って出ないか（S4b）／選択モード・ファイルの︙・プレビューの「Copy」、同じフォルダへのコピー、SD へのフォルダのコピー、続けて貼り付け、診断 → 貼り付けのルールのテスト（C1）／下端のボタン欄の見た目（メディアブラウザで 2 個ボタン版が出ないかもしれない）、上の︙、「毎回選ぶ」の移動画面から戻ったとき、貼り付け後の一覧の更新（Task 5b）。
- 表示: 表示の切り替えのメニュー、ボリュームの一番上からの切り替え、戻る、SD カード（Task 6・10）／プレビューの長押しの触覚、動画・音声のページ、設定オフで元のドラッグ、SMB・金庫・MediaStore id の無いファイル（Task 8c）／動画のサムネイルの初回と 2 回目の速さ、再起動後の再利用、設定のオン・オフ・消去（Task 9）／グリッドの列数と狭い列のフォルダ名（Task 11・11b）。

## 残っている Minor（直すなら関係するタスクのときに）
- S4b: 貼り付け前の数え直しで読み取りエラーが出ると「書き込めません」と出る／診断の記録が `FAILED/LINK` のまま（実は `TOP_LEVEL_LINK`）。ほかは ledger（S5・S7 への注意）。
- C1: コピー失敗の通知が「移動」の文言／プレビューで再生中のファイルのコピーもページを離れるまで待つ。
- Task 7: 削除済みの接続の行でルートの問い合わせが失敗してもトーストが出ない。
- Task 8a: ダウンロードに出るのは一度ダウンロードのタブになったフォルダだけ／`LocalSource.mergeKnownFolders` の整理。
- Task 9: 一時的な失敗もプロセスが終わるまで失敗扱い／キャッシュの消去で失敗の記憶が消えない。
- Task 10: SD カードのフォルダを切り替えで開くと︙に「ストレージの設定」が出る（無害）。
- Task 11: 設定から戻っただけでは列数が効かない（画面を作り直すと効く）。
- Task 12: 設定のいちばん下の行が 3 ボタンのナビゲーションバーに隠れて押せない（以前から）。
- Task 14: 最初の保存中の回転で、開いているダイアログの入力が消えることがある。

## 注意
- **エミュレーター**: AVD `fp31`（Android 12 x86_64、arm64 翻訳のみ → armeabi-v7a のライブラリは外して入れる）。起動は `$LOCALAPPDATA/Android/Sdk/emulator/emulator.exe -avd fp31 -no-snapshot -no-audio -gpu swiftshader_indirect`（PATH に emulator・adb は無い。adb は `$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe -s emulator-5554`）。ART 検証は `bash scripts/emu-verify.sh <mpp の絶対パス>`（`Rejected methods: 0` 必須）。手動の操作用の補助は `build/emu/`（git 管理外: `t.sh` タップ＋画面、`find.sh` 文字の位置）。仮の SD は `sm set-virtual-disk true`（`/storage/FE1F-1CED`）。仮の SMB 接続 TestSMB（10.0.2.250、つながらない）が保存してある。adb shell から作ったファイルは is_download=0 でダウンロードに出ない（メディアスキャンで付く）。
- **コミット**: worktree の一部のファイルは作業ツリーが CRLF。add は `git -c core.autocrlf=true add <files>` で LF にして載せる。PowerShell の `git diff --cached --stat` は大きく見えるが、Bash の git で確かめると正しい。
- **リリース**: feat/fix を push したら、Release の run が終わるまで次の push を待つ（続けて push すると前の run が失敗する）。Release の run は dev に「chore: Release …」を積むので、次の push の前に `git pull --no-rebase origin dev`。push のあとは `gh run list --branch dev` で成否を確かめる。
- 残っている worktree: `../ModdedFiles-wt/move`（U3 プレビューの移動、凍結。DESIGN P8 に反する自前の UI のため、マージしない。ロジックは作り直しで使うかもしれない）。
- 作業フォルダの git で `error: daemon terminated` が出ることがある（fsmonitor）。無視してよい。
- 日本語を含む短い編集は Edit ツールで行う。
- 解析用の逆コンパイル結果は `analysis/`（git 管理外）。難読化名はこの版（versionCode 2081362）専用。harness は patches の jar ではなく `patches/build/classes/kotlin/main` をクラスパスに入れる（`-cp` は `E:/...` の形で）。
