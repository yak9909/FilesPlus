# 引き継ぎメモ（最終更新: 2026-12-11）

/clear のあとに作業を再開するためのメモ。まず `CLAUDE.md`（運用ルール）を読むこと。済んだ作業の経緯は git の履歴（このファイルの過去の版）にある。

**再開したら、作業に入る前に必ず superpowers のスキルを Skill ツールで読み込むこと（ユーザー指示 2026-11-12）。** 最低限 `superpowers:using-superpowers` を読み、そのうえで作業に合うものを読み込んで従う（調査・設計 → `superpowers:brainstorming`／計画書 → `superpowers:writing-plans`／計画の実行 → `superpowers:executing-plans`（メインが自分で実装）／レビュー → `superpowers:requesting-code-review`・`superpowers:receiving-code-review`／完了の判断 → `superpowers:verification-before-completion`）。CLAUDE.md のユーザールールはスキルより優先。

## 進行中 — まずここ
- **決まり（2026-12-10）**: 実装はメインのセッションが自分で行う（ネイティブ）。レビューだけ Opus のサブエージェント。エミュレーターは起動してよい。GIF の案 A は承認済み。GIF（DESIGN §5.6）は S6・S7 より先（11-27 の決定）。
- **Task 16（ストレージブラウザのプレビューが、押したファイルの 1 つ前から始まる）: 済み**（worktree `../ModdedFiles-wt/previewindex`、branch `w/previewindex`、BASE 59f1d61、指示書 `../ModdedFiles-wt/research/task-16-brief.md`、報告 `../ModdedFiles-wt/research/task-16-report.md`）。原因は `docs/research/2026-11-27-preview-index-p0.md`（窓の先頭の項目を消した分を、番号の計算が数えない。元アプリにもある誤り）。直し: 番号を「ファイルの窓の先頭 max(0, c−d) ＋ 窓のファイルの中の位置」に替える。**済み（2026-12-10、d1af96f fix、merge fcd9019、push 済み）**: verify ALL PASS、ART 0、Opus 承認（Critical・Important なし）。エミュレーターで 220 枚の番号入り画像のフォルダ `/sdcard/T16`（ファイル 3 列）を下まで送り「200」を押す → プレビューは 200（ログ `start index 198 -> 200, window offset=100, removed=2`）。Minor: M1 直しが共有のブラウザのフックの中にあり、その厳しい検査が外れると Clipboard・Switch view・SMB in storage browser・Storage grid columns も一緒に失敗する（今の版では起きない。別パッチに分けるか runCatching にする案）／M2 その 4 つを全部外すと直しも入らない／M3 作業用のレジスタを上から読んで選んでいる（ほかのパッチが `hum.a` を先に変えると壊れうる）。実機で見る点: 150 件を超えるフォルダをグリッドで下まで送り、押したファイルが開くか。エミュレーターのファイルの列数は今 3。
- **S5（journal と回復、診断の「操作の記録」「未完了の操作」）: 済み（2026-12-10、63f18b0 feat、merge a7ad2b0、push 済み）**（ledger `../ModdedFiles-wt/screens/.superpowers/sdd/2026-11-12-original-screens/`）。verify ALL PASS、ART 0、Opus 再レビュー Approved（Critical・Important 0、`task-s5-rereview.md`）。エミュレーター: 内部→SD のファイルのコピー、内部→SD のフォルダの切り取り（中にサブフォルダ・空フォルダ、元は自前のゴミ箱）、同じフォルダへのコピー（b (1).bin）、名前が衝突する切り取り（a (1).bin）、SD→内部のファイルの切り取り、すべて md5 一致。90MB の内部→SD の切り取りの途中で force-stop → 再起動で `.part` が消え元は残り、トースト「Rolled back 1, pending 0, check 0」は 1 回だけ。診断の「Unfinished operations」に巻き戻しの行、「Recover again」は無害、「Paste rules test」ALL PASS。Minor（直すなら関係するタスクで）: ゴミ箱に中身のない manifest.json が残る（S7 の一覧で無視する）／FAILED の記録の書き込みや元の確認が I/O エラーだと次の起動で元がゴミ箱へ移る（まれ）／旧記録の「報告済み」の印がトーストより先に保存される／テストの小さな穴 ほか（全文は `task-s5-rereview.md`）。注意: 診断の行は設定の下端で 3 ボタンのナビゲーションバーに隠れる（Task 12 の Minor）。エミュレーターでは y=2236 を押すと開く。操作の補助は `build/emu/ui.sh`（list・tap・long・swipe）。
- **Task 15（ストレージのグリッドで動画にも名前）: 済み（2026-12-10、88a5a9a feat、merge dd59a90、push 済み）**。新しいパッチ「Video names in storage grid」（既定オン、ほかのフックと独立）。verify ALL PASS、ART 0、Opus 承認（Critical・Important 0、`task-15-review.md`）。エミュレーターの `/sdcard/T15` で動画に名前、画像・メディアブラウザは変わらない。Minor: 端末のフラグでグリッドが Compose 版（expressive）になると効かないのに、診断は「適用済み」と出る／`move-result` のレジスタの検査を足すとよい／保存位置のバーと名前の重なりは未確認（実機で見る）。
- **次: GIF**（計画書 `docs/plans/2026-11-27-gif-as-video.md`、G1 → G2 → G3、worktree `../ModdedFiles-wt/gif`、branch `w/gif`、BASE 77bf10f、ledger `gif/.superpowers/sdd/2026-11-27-gif-as-video/progress.md`）。G1: a248f55 chore、レビューの直し 5898366 chore。**G2: f0c73d5 feat（未 push・dev へ未マージ）**、origin/dev を w/gif に取り込み済み（2bbe113）。verify `gif/build/verify-out/task-g2-verify.ps1 -SkipBuild` ALL PASS（16 パッチ、GIF の指紋 15 個 1 match、GIF オフでも可）、ART 0。エミュレーターで再生・一時停止・シーク・速度・回転・画面オフ/オン・スワイプで離れて戻る・設定オフ（画像の画面）・1 フレームの GIF と PNG（画像の画面）を確認。途中で見つけた 3 件（画面オン後に勝手に進んで巻き戻る、再 prepare で「再生中」と通知、開くのが遅いと冒頭が飛ぶ）は直してテスト済み。**Opus のレビュー済み: 「直せば承認」（Critical 0・Important 5・Minor 10、`gif/.superpowers/sdd/2026-11-27-gif-as-video/task-g2-review.md`）。I1・I3・I4・I5 は直して 872f13f fix（w/gif、未マージ・未 push）**。GifCoreTest 75・GifPlayerTest 33 ALL PASS、verify ALL PASS、ART 0、エミュレーターで画像カテゴリ・Recents（SD）・内部ストレージのフォルダから再生、1 コマは画像のページ、大きな GIF（1500×1500・10MB）を素早く往復しても落ちずスレッドは残らない。直しの再レビュー（Opus）は承認（`task-g2-fix-review.md`）。Minor の M1・M2（64 KiB の判定の取りこぼし）は DESIGN §5.6 に既知の制限として記載（eba5e3d chore）。**I2 はユーザーが「両方直す」と決定（2026-12-11）→ e669586 fix**（GIF のページでは音の再生権を取らない・画面を点けたままにする印を外す。DESIGN §5.6 に記載 8940882）。verify ALL PASS、ART 0、エミュレーターで GIF は再生権なし・印なし、動画は従来どおり。Opus レビューは承認（`task-g2-i2-review.md`、Critical・Important 0）。Minor: catch の中で音の再生権の要求をもう一度送る（まず起きない）／先読みされた隣の GIF のページが遅れて「一時停止」を伝えると、アプリ自身の処理が印を外し、再生中の隣の動画で画面が消えうる（G2 からある。大きな GIF から長い動画へ素早くスワイプして確かめる）。**w/gif を dev へマージして push 済み（2026-12-11、merge e682c76、Release dev.39 成功）。** **G3（短い GIF のダブルタップ・シークバーのコマ）: 済み（df36c18 feat、merge 9222e1b、push 済み 2026-12-11）。GIF の計画（G1〜G3）はこれで全部終わり**。ダブルタップは端の手前で止める（進む: 終わりの 20ms 前、戻る: 先頭の 1ns 後）、重ね表示は実際の秒数（丸め）、コマの取得は GIF のページでは呼ばない。判断は ledger の「Task G3: Ruling」。verify `gif/build/verify-out/task-g3-verify.ps1 -SkipBuild` ALL PASS（GIF の指紋 19、skip-disabled のモードを追加）、GifSkipTest 24、ART 0、エミュレーターで確認済み（ledger の「Task G3: complete」）。Opus レビューは承認（Critical・Important 0、`task-g3-review.md`）。Minor（直していない）: M1 縮めたタップをアプリがそれでも断ると（準備直後でページの長さがまだ 0、再生中の GIF が戻るタップの途中で先頭に戻る、の数 ms の隙間）、重ね表示用の秒数が 200ms 残り、次のタップの量に使われうる（1 回の量がずれるだけ）／M2 終わりの近くで 1 秒未満でも「1 秒」と出る／M4 なぞるたびに一覧を写す（ごく小さい）。Release dev.40 成功（run 48684996766）、手元に取り込み済み。 次: DESIGN §10.12 の順で S6。 テストは `GifCoreTest`・`GifPlayerTest`（`extensions/extension/src/test/java/app/filesplus/extension/media/gif/`、Android に依存しないファイルだけを javac で通して実行）。そのあと DESIGN §10.12 の順で S6（OpEngine、前面サービス、大きな貼り付け）→ S7（ゴミ箱の UI と purge）。
- **新しい依頼（2026-12-11、brainstorming の途中）: 「送る」と送り先の履歴（SMB も）**。
  - ユーザーの場面: プレビューで今見ている画像・動画、または選んだものを、SMB の「いつもの場所」（数か所、時期で変わる）へ送る。
  - 今ある部分: ローカルの「切り取り・コピー → 今開いているフォルダへ貼り付け」は両ブラウザにある（§5.12.2）。SMB は PasteRules が断る（S9 まで）。履歴は `DestinationHistory` の「最後に貼り付けたフォルダ」1 件だけ。
  - 決まったこと:
    - 送ったあとの端末の元: **移動**（ユーザーが A を選択）。SMB に書いて中身を確かめてから、元をアプリのゴミ箱へ移す。
    - 作り方: **案 3**（ユーザーが選択）。まず「送る」の入口・最近の送り先のシート・履歴をローカルで作る（今の貼り付けの仕組みで動かす）。そのあと S6 → S7 → S9 と進め、S9 で同じシートから SMB へも送れるようにする。
  - 私の提案（ユーザーは否定していないが、まだ承認もしていない）:
    - 入口: プレビューの︙と、両ブラウザの選択モードのメニューに「送る」。押すと元アプリのボトムシートの形で、最近の送り先（新しい順、例 5 件）と「ほかのフォルダを選ぶ…」（元の picker）を出す。
    - 履歴: 「送る」と「ここに貼り付け」の両方を記録する（ローカル・SMB とも）。成功したときだけ記録する。
  - **次の 1 手**: brainstorming の続き。規模の見立て → DESIGN.md に設計を書く（§5.12 の「`DestinationHistory` の UI はなくす」を改める）→ builder check → ユーザーの承認 → writing-plans。検討しておくこと: 元の picker で SMB のフォルダを選べるか／シートの部品（P8）／ゴミ箱の画面（S7）より前に元をゴミ箱へ移してよいか。
- main への安定版のマージはユーザーが決める。

## 実機で見る点（ユーザーが最後にまとめて確かめる。未確認）
- SMB: 共有なしの接続で共有のルートを何度か開く（STATUS_FILE_CLOSED のやり直し、dev.35）／本物の SMB 共有（空・中身あり）を All storage から開く、書き込みの項目が出ない、接続を消したあとの行（Task 7）／ルートに戻るときの長い読み込みが起きたら、すぐ 設定 → FilesPlus → 診断 → SMB の「Copy thread dump」を貼ってもらう（Task 12）／名前・ホスト・共有を変えてすぐホームと SMB 画面に出るか、左スワイプの削除、回転、「Last folder」（Task 14）。
- 貼り付け・移動: 内部 ⇔ SD のファイルとフォルダの貼り付け（中にサブフォルダ・空のフォルダ）、SD の DCIM・Pictures・Music への貼り付け、移動した写真が元のカテゴリから消える、ゴミ箱の写真が画像に出ない、空き不足と「元のファイルは残しました」のトースト、コピー中に止めて再起動したときの `.part` の後片付け（S4a）／ColorOS で空のフォルダへの rename が断られないか、SD の FAT/exFAT で「元を残しました」が誤って出ないか（S4b）／選択モード・ファイルの︙・プレビューの「Copy」、同じフォルダへのコピー、SD へのフォルダのコピー、続けて貼り付け、診断 → 貼り付けのルールのテスト（C1）／下端のボタン欄の見た目（メディアブラウザで 2 個ボタン版が出ないかもしれない）、上の︙、「毎回選ぶ」の移動画面から戻ったとき、貼り付け後の一覧の更新（Task 5b）／大きめの貼り付けの途中でアプリを止めて起動し直すと「Rolled back」のトーストが 1 回出て、元が残る。診断 → Unfinished operations（S5）。
- GIF（G2）: 動く GIF が動画の画面で再生・ループする、一時停止・シークバー・速度・±10 秒、回転、画面オフ/オン、左右のスワイプで離れて戻る、大きい GIF（数 MB・長いもの）の開く速さと動き、設定 → FilesPlus → プレビュー の切り替え、診断の「GIF as video」の数。注: 一時停止中（コントロールが出ている間）は左右のスワイプが効かない（アプリの動画の画面と同じ動き）。G3: 短い GIF（数秒）で左右のダブルタップが端まで動き、重ね表示の秒数が実際の量になる。シークバーをなぞったときのコマの枠は空（黒）。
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
