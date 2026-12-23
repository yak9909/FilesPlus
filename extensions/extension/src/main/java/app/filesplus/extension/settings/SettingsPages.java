package app.filesplus.extension.settings;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Environment;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModKit;
import app.filesplus.extension.ModSettings;
import app.filesplus.extension.preview.PreviewHooks;
import app.filesplus.extension.thumbs.VideoThumbHooks;
import app.filesplus.extension.browse.Category;
import app.filesplus.extension.browse.StorageGridColumns;
import app.filesplus.extension.browse.ViewSwitch;
import app.filesplus.extension.clip.PasteSelfTest;
import app.filesplus.extension.diag.SafetyTest;
import app.filesplus.extension.clip.Clipboard;
import app.filesplus.extension.move.DestinationHistory;
import app.filesplus.extension.move.OperationJournal;
import app.filesplus.extension.smb.*;
import app.filesplus.extension.trash.TrashHooks;
import app.filesplus.extension.ui.OriginalScreens;
import app.filesplus.extension.ui.ScreenArgs;
import java.io.File;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** Page definitions only. The app owns the activity, preferences, switches, dialogs and input layouts. */
public final class SettingsPages {
    public static final String PAGE_EXTRA = "filesplus_page";
    private static final String ACTIVITY = "com.google.android.apps.nbu.files.settings.SettingsActivity";
    private static final int REQUEST_PICK_FOLDER = 0x4f53;
    private static final Executor SMB_WRITES = Executors.newSingleThreadExecutor(
            action -> new Thread(action, "ModKit-smb-write"));
    private static final Map<Activity, Long> SMB_LISTS = new WeakHashMap<>();
    private static final Map<Activity, String> TITLES = new WeakHashMap<>();
    private final PrefBridge bridge;
    private final Activity activity;
    private final Context context;
    private final boolean japanese;
    private final String page;
    private final Object screen;
    private int nextKey;
    private String deviceReport = "";
    private String decoderReport = "";

    private SettingsPages(PrefBridge bridge, Object screen, String page) {
        this.bridge = bridge;
        this.activity = bridge.host();
        if (activity == null) throw new IllegalStateException("Settings fragment has no activity");
        this.screen = screen;
        this.page = page;
        // The preference context of the app's own builder (it carries the preference theme).
        this.context = bridge.context(screen);
        japanese = SettingsHooks.isJapanese(activity);
    }

    public static void hookError(Throwable error) {
        DiagLog.e("settings", "Original settings hook failed", error);
    }

    /** A failed page is never published: the final app call still installs its original screen. */
    public static void build(Object fragment, Object original) {
        try {
            PrefBridge bridge = (PrefBridge) fragment;
            bridge.publish(null);
            Activity host = bridge.host();
            ModKit.init(host);
            String page = host.getIntent().getStringExtra(PAGE_EXTRA);
            if (page == null) {
                SettingsPages pages = new SettingsPages(bridge, original, "app");
                // Attach the category first, like the app does, so its children join an attached hierarchy.
                Object category = pages.category("FilesPlus");
                bridge.addTo(original, category);
                pages.link(category, "root", pages.titleOf("root"));
                pages.link(category, "diag", pages.titleOf("diag"));
                return;
            }
            if (!validPage(page)) return;
            Object replacement = bridge.newScreen(original);
            SettingsPages pages = new SettingsPages(bridge, replacement, page);
            pages.populate();
            String title = pages.pageTitle();
            bridge.publish(replacement);
            TITLES.put(host, title);
            host.setTitle(title);
        } catch (Throwable t) { hookError(t); }
    }

    public static Intent intent(Context context, String pageId) {
        try {
            if (!validPage(pageId)) throw new IllegalArgumentException("Unknown settings page");
            Intent intent = new Intent().setClassName(context.getPackageName(), ACTIVITY).putExtra(PAGE_EXTRA, pageId);
            if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return intent;
        } catch (Throwable t) { hookError(t); return null; }
    }

    public static void open(Context context, String pageId) {
        try {
            Intent intent = intent(context, pageId);
            if (intent != null) context.startActivity(intent);
        } catch (Throwable t) { hookError(t); }
    }

    /** SettingsActivity sets its title after placing the fragment, and can overwrite build's title. */
    public static void updateTitle(Activity activity) {
        try {
            String title = TITLES.get(activity);
            if (title != null) activity.setTitle(title);
        } catch (Throwable t) { hookError(t); }
    }

    public static void onActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
        try {
            if (requestCode != REQUEST_PICK_FOLDER) return;
            String picked = resultCode == Activity.RESULT_OK ? OriginalScreens.readPicked(data) : null;
            DiagLog.i("screens", "Picked folder: " + picked + " (result " + resultCode + ")");
            Toast.makeText(activity, (SettingsHooks.isJapanese(activity) ? "選んだフォルダ: " : "Picked: ") + picked,
                    Toast.LENGTH_LONG).show();
        } catch (Throwable t) { hookError(t); }
    }

    private static boolean validPage(String page) {
        return "root".equals(page) || "tabs".equals(page) || "skip".equals(page) || "preview".equals(page)
                || "clipboard".equals(page) || "switch".equals(page) || "smb".equals(page) || "diag".equals(page)
                || ("storage".equals(page) && StorageGridColumns.installed())
                || ("thumbs".equals(page) && VideoThumbHooks.installed())
                || ("trash".equals(page) && TrashHooks.installed());
    }

    private static boolean hasItems(String id) {
        return "tabs".equals(id) || "skip".equals(id) || "clipboard".equals(id)
                || ("preview".equals(id) && (PreviewHooks.longPressInstalled()
                        || app.filesplus.extension.media.gif.GifHooks.installed()
                        || app.filesplus.extension.media.vlc.VlcHooks.installed()))
                || ("switch".equals(id) && ViewSwitch.installed()) || "smb".equals(id)
                || ("storage".equals(id) && StorageGridColumns.installed())
                || ("thumbs".equals(id) && VideoThumbHooks.installed())
                || ("trash".equals(id) && TrashHooks.installed());
    }

    private String pageTitle() { return titleOf(page); }

    private String titleOf(String id) {
        switch (id) {
            case "tabs": return tr("フォルダタブ", "Folder tabs");
            case "skip": return tr("スキップ", "Skip");
            case "preview": return tr("プレビュー", "Preview");
            case "clipboard": return tr("クリップボード", "Clipboard");
            case "switch": return tr("表示の切り替え", "View switching");
            case "storage": return tr("ストレージブラウザ", "Storage browser");
            case "smb": return "SMB";
            case "thumbs": return tr("サムネイル", "Thumbnails");
            case "trash": return tr("ゴミ箱", "Trash");
            case "diag": return tr("診断", "Diagnostics");
            default: return tr("FilesPlus の設定", "FilesPlus settings");
        }
    }

    private void populate() {
        switch (page) {
            case "root":
                for (String id : new String[]{"tabs", "skip", "preview", "clipboard", "switch", "storage", "smb", "thumbs", "trash"}) {
                    if (hasItems(id)) link(screen, id, titleOf(id));
                }
                break;
            case "tabs":
                toggle(screen, tr("空のフォルダもタブに表示", "Show empty folders as tabs"),
                        tr("ダウンロードのカテゴリだけ", "Downloads category only"),
                        ModSettings.TABS_SHOW_EMPTY_FOLDERS, ModSettings.DEFAULT_TABS_SHOW_EMPTY_FOLDERS);
                toggle(screen, tr("隠しフォルダも表示", "Show hidden folders"),
                        tr("空のフォルダのタブで", "For empty-folder tabs"),
                        ModSettings.TABS_SHOW_HIDDEN, ModSettings.DEFAULT_TABS_SHOW_HIDDEN);
                break;
            case "skip":
                skip(tr("ダブルタップのスキップ秒数", "Double-tap skip seconds"), ModSettings.SKIP_DOUBLE_TAP_SEC);
                skip(tr("ボタンのスキップ秒数", "Button skip seconds"), ModSettings.SKIP_BUTTON_SEC);
                toggle(screen, tr("先頭付近でも巻き戻す", "Rewind near the start"),
                        tr("ダブルタップの巻き戻しで、戻す秒数より手前にいるときは先頭へ戻ります。",
                                "A double-tap rewind closer to the start than the skip duration goes to the start."),
                        ModSettings.SKIP_REWIND_TO_START, ModSettings.DEFAULT_SKIP_REWIND_TO_START);
                break;
            case "preview":
                if (PreviewHooks.longPressInstalled()) {
                    toggle(screen, tr("長押しで選択", "Long-press to select"),
                            tr("プレビュー中の長押しでファイルを選択・解除",
                                    "Long-press in the preview selects or deselects the file"),
                            ModSettings.PREVIEW_LONG_PRESS_SELECT, ModSettings.DEFAULT_PREVIEW_LONG_PRESS_SELECT);
                }
                if (app.filesplus.extension.media.gif.GifHooks.installed()) {
                    toggle(screen, tr("GIF を動画として再生", "Play GIFs as video"),
                            tr("動く GIF を動画の画面で開き、シークや速度の変更をできるようにします。",
                                    "Opens animated GIFs on the video page, with seeking and playback speed."),
                            ModSettings.PREVIEW_GIF_AS_VIDEO, ModSettings.DEFAULT_PREVIEW_GIF_AS_VIDEO);
                }
                if (app.filesplus.extension.media.vlc.VlcHooks.installed()) playbackEngine();
                break;
            case "clipboard": clipboard(); break;
            case "switch": if (ViewSwitch.installed()) viewSwitch(); break;
            case "storage": storageGridColumns(); break;
            case "smb": smb(); break;
            case "thumbs": thumbnails(); break;
            case "trash": if (TrashHooks.installed()) trash(); break;
            case "diag": diagnostics(); break;
            default: break;
        }
    }

    private Object preference(String title, String summary) {
        Object pref = bridge.newPreference(context);
        bridge.prepare(pref);
        bridge.setKey(pref, "filesplus." + page + "." + nextKey++);
        bridge.setTitle(pref, title);
        if (summary != null) bridge.setSummary(pref, summary);
        return pref;
    }

    private Object category(String title) {
        Object category = bridge.newCategory(context);
        bridge.prepare(category);
        bridge.setKey(category, "filesplus.category." + page);
        bridge.setTitle(category, title);
        bridge.categoryStyle(category);
        return category;
    }

    private Object row(Object group, String title, String summary, Runnable action) {
        Object pref = preference(title, summary);
        if (action != null) bridge.setClick(pref, listener(bridge.clickType(), () -> safely(action)));
        bridge.addTo(group, pref);
        return pref;
    }

    private void link(Object group, String id, String title) {
        row(group, title, null, () -> open(activity, id));
    }

    /** The video page's player and where its library comes from (DESIGN 5.5.1). */
    private void playbackEngine() {
        String title = tr("再生エンジン", "Playback engine");
        java.util.List<String> values = java.util.Arrays.asList("auto", "original", "vlc");
        String[] labels = {
                tr("自動（4K などの大きな動画と、再生できない動画だけ VLC）",
                        "Automatic (VLC only for 4K and other large videos, and videos that fail to play)"),
                tr("常に元のプレイヤー", "Always the original player"),
                tr("常に VLC", "Always VLC")
        };
        Supplier<Integer> selected = () -> Math.max(0, values.indexOf(ModSettings.mediaEngine()));
        Object pref = preference(title, labels[selected.get()]);
        bridge.setKey(pref, ModSettings.MEDIA_ENGINE);
        bridge.setClick(pref, listener(bridge.clickType(), () -> choices(title, labels, selected.get(), which -> {
            ModSettings.setMediaEngine(values.get(which));
            bridge.setSummary(pref, labels[which]);
        })));
        bridge.addTo(screen, pref);
        row(screen, tr("libVLC のライセンス", "libVLC licence"),
                tr("libVLC（VideoLAN）を GNU LGPL 2.1 以降の条件で使っています。ソース: ",
                        "Uses libVLC by VideoLAN under the GNU LGPL, version 2.1 or later. Source: ")
                        + "https://code.videolan.org/videolan/libvlcjni", null);
    }

    private void clipboard() {
        String title = tr("「すべて」タブでの貼り付け", "Paste in the All tab");
        java.util.List<String> values = java.util.Arrays.asList("off", "default", "last", "ask");
        String[] labels = {
                tr("できない（既定）", "Not allowed (default)"),
                tr("カテゴリの既定フォルダ", "Category's default folder"),
                tr("最後に貼り付けたフォルダ", "Last paste folder"),
                tr("毎回選ぶ", "Ask every time")
        };
        Object pref = preference(title, labels[Math.max(0, values.indexOf(ModSettings.pasteAllTab()))]);
        bridge.setKey(pref, ModSettings.PASTE_ALL_TAB);
        bridge.setClick(pref, listener(bridge.clickType(), () -> choices(title, labels,
                Math.max(0, values.indexOf(ModSettings.pasteAllTab())), which -> {
                    ModSettings.setPasteAllTab(values.get(which));
                    bridge.setSummary(pref, labels[which]);
                    app.filesplus.extension.clip.ClipHooks.pasteSettingChanged();
                })));
        bridge.addTo(screen, pref);
        sendHistory();
    }

    /** "Clear send-to history" (DESIGN §5.13): asks first, like deleting an SMB connection. */
    private void sendHistory() {
        String title = tr("送り先の履歴を消す", "Clear send-to history");
        Object[] row = new Object[1];
        row[0] = row(screen, title, historyCount(), () -> {
            int count = DestinationHistory.size();
            if (count == 0) return;
            Dialog dialog = bridge.dialog(activity, title,
                    reportView(tr("最近の送り先 " + count + " 件を消します。",
                            "Forget " + count + (count == 1 ? " recent folder?" : " recent folders?"))),
                    tr("消す", "Clear"), tr("キャンセル", "Cancel"));
            dialog.show();
            View button = dialog.findViewById(android.R.id.button1);
            if (button == null) { dialog.dismiss(); throw new IllegalStateException("Clear button missing"); }
            button.setOnClickListener(v -> safely(() -> {
                dialog.dismiss();
                DestinationHistory.clear();
                bridge.setSummary(row[0], historyCount());
            }));
        });
    }

    private String historyCount() {
        int count = DestinationHistory.size();
        return tr(count + " 件", count + (count == 1 ? " folder" : " folders"));
    }

    private void viewSwitch() {
        switchChoice(ModSettings.SWITCH_TO_MEDIA_CATEGORY,
                tr("メディアで表示するカテゴリ", "Category for Show as media"), new String[]{"auto", "ask"},
                new String[]{tr("自動（既定）", "Automatic (default)"), tr("毎回選ぶ", "Ask every time")});
        switchChoice(ModSettings.SWITCH_ALL_TAB_TARGET,
                tr("「すべて」タブから開くフォルダ", "Folder to open from the All tab"),
                new String[]{"default", "last", "latest", "root"}, new String[]{
                    tr("カテゴリの既定フォルダ（既定）", "Category's default folder (default)"),
                    tr("最後に開いていたフォルダ", "Last opened folder"),
                    tr("そのカテゴリで最新のファイルがあるフォルダ", "Folder with the newest file"),
                    tr("内部ストレージのルート", "Internal storage root")
                });
    }

    private void storageGridColumns() {
        String[] labels = {tr("元のまま", "Original"), "1", "2", "3", "4", "5"};
        gridColumnChoice(ModSettings.GRID_STORAGE_FOLDER_COLUMNS, tr("フォルダの列数", "Folder columns"), labels);
        gridColumnChoice(ModSettings.GRID_STORAGE_FILE_COLUMNS, tr("ファイルの列数", "File columns"), labels);
    }

    private void gridColumnChoice(String key, String title, String[] labels) {
        Supplier<Integer> selected = () -> StorageGridColumns.choice(ModSettings.getInt(key, StorageGridColumns.ORIGINAL));
        Object pref = preference(title, labels[selected.get()]);
        bridge.setKey(pref, key);
        bridge.setClick(pref, listener(bridge.clickType(), () -> choices(title, labels, selected.get(), which -> {
            ModSettings.putInt(key, which);
            bridge.setSummary(pref, labels[which]);
        })));
        bridge.addTo(screen, pref);
    }

    private void switchChoice(String key, String title, String[] values, String[] labels) {
        Supplier<Integer> selected = () -> Math.max(0, java.util.Arrays.asList(values).indexOf(
                key.equals(ModSettings.SWITCH_TO_MEDIA_CATEGORY)
                        ? ModSettings.switchToMediaCategory() : ModSettings.switchAllTabTarget()));
        Object pref = preference(title, labels[selected.get()]);
        bridge.setKey(pref, key);
        bridge.setClick(pref, listener(bridge.clickType(), () -> choices(title, labels, selected.get(), which -> {
            ModSettings.setSwitchChoice(key, values[which]);
            bridge.setSummary(pref, labels[which]);
        })));
        bridge.addTo(screen, pref);
    }

    private Object listener(Class<?> type, Runnable action) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            try {
                if (method.getDeclaringClass() == Object.class) {
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    return "FilesPlus preference listener";
                }
                action.run();
            } catch (Throwable t) { hookError(t); }
            return null;
        });
    }

    private void toggle(Object group, String title, String summary, String key, boolean fallback) {
        Object pref = bridge.newSwitch(context);
        bridge.prepare(pref);
        bridge.setKey(pref, key);
        bridge.setTitle(pref, title);
        if (summary != null) bridge.setSummary(pref, summary);
        bridge.setChecked(pref, ModSettings.getBool(key, fallback));
        Class<?> type = bridge.changeType();
        Object listener = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            try {
                if (method.getDeclaringClass() == Object.class) {
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    return "FilesPlus switch listener";
                }
                // The app's change dispatch never applies the value itself (it always reports "not accepted"),
                // so the switch is updated here, the same way the app's own listeners do.
                boolean checked = (Boolean) args[1];
                ModSettings.putBool(key, checked);
                bridge.setChecked(pref, checked);
            } catch (Throwable t) { hookError(t); }
            return null;
        });
        bridge.setChange(pref, listener);
        bridge.addTo(group, pref);
    }

    private void skip(String title, String key) {
        Object pref = preference(title, seconds(skipValue(key)));
        bridge.setKey(pref, key);
        bridge.setClick(pref, listener(bridge.clickType(), () -> safely(() -> {
            int current = skipValue(key);
            int selected = current == 3 ? 0 : current == 5 ? 1 : current == 10 ? 2 : 3;
            choices(title, new String[]{seconds(3), seconds(5), seconds(10),
                    tr("カスタム（1〜600秒）", "Custom (1–600 seconds)")}, selected, which -> {
                if (which == 3) input(title, String.valueOf(current), InputType.TYPE_CLASS_NUMBER, value -> {
                    int number;
                    try { number = Integer.parseInt(value.trim()); } catch (NumberFormatException e) { number = 0; }
                    if (number < 1 || number > 600)
                        return tr("1〜600の整数を入力してください", "Enter a whole number from 1 to 600");
                    ModSettings.putInt(key, number);
                    bridge.setSummary(pref, seconds(number));
                    return null;
                });
                else {
                    int value = new int[]{3, 5, 10}[which];
                    ModSettings.putInt(key, value);
                    bridge.setSummary(pref, seconds(value));
                }
            });
        })));
        bridge.addTo(screen, pref);
    }

    private interface SaveInput { String save(String value); }
    private interface Choose { void select(int index); }

    /** The settings patch replaces this stub with the native Material single-choice builder. */
    public static Dialog nativeChoices(Context context, CharSequence title, CharSequence[] items, int selected,
            android.content.DialogInterface.OnClickListener listener) {
        throw new IllegalStateException("Native single-choice dialog is unavailable");
    }

    private void choices(String title, String[] items, int selected, Choose action) {
        Dialog dialog = bridge.choices(activity, title, items, selected, (d, index) -> safely(() -> {
            d.dismiss();
            action.select(index);
        }));
        dialog.show();
    }

    /** The original new-folder layout supplies both TextInputLayout and TextInputEditText. */
    private void input(String title, String value, int type, SaveInput save) {
        View view = LayoutInflater.from(activity).inflate(resource("new_folder_content", "layout"), null);
        EditText edit = view.findViewById(resource("folder_name_edit_text", "id"));
        if (edit == null) throw new IllegalStateException("Original input missing");
        // setSingleLine replaces the transformation method, so it runs before setInputType; the layout's
        // "new folder" hint is replaced by the field's own title.
        edit.setSingleLine(true);
        edit.setInputType(type);
        edit.setHint(title);
        if ((type & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD)
            edit.setTransformationMethod(PasswordTransformationMethod.getInstance());
        edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        edit.setText(value);
        edit.selectAll();
        Dialog dialog = bridge.dialog(activity, title, view, tr("保存", "Save"), tr("キャンセル", "Cancel"));
        dialog.show();
        View positive = dialog.findViewById(android.R.id.button1);
        if (positive == null) { dialog.dismiss(); throw new IllegalStateException("Original positive button missing"); }
        positive.setOnClickListener(v -> safely(() -> {
            String error = save.save(edit.getText().toString());
            if (error == null) dialog.dismiss();
            else edit.setError(error);
        }));
    }

    private int resource(String name, String kind) {
        int id = activity.getResources().getIdentifier(name, kind, activity.getPackageName());
        if (id == 0) throw new IllegalStateException("Missing original resource " + kind + "/" + name);
        return id;
    }

    private void report(String title, String text, boolean share) {
        TextView body = new TextView(activity);
        body.setText(text);
        body.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        Dialog dialog = bridge.dialog(activity, title, scroll, tr("操作", "Actions"), tr("閉じる", "Close"));
        dialog.show();
        View button = dialog.findViewById(android.R.id.button1);
        if (button == null) { dialog.dismiss(); throw new IllegalStateException("Original report button missing"); }
        button.setOnClickListener(v -> safely(() ->
                choices(title, new String[]{tr("コピー", "Copy"), tr("共有", "Share")}, -1, index -> {
                    if (index == 0) copy(title, text);
                    else share(title, text);
                })));
    }

    private void copy(String title, String text) {
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText(title, text));
        toast(tr("コピーしました", "Copied"));
    }

    private void share(String title, String text) {
        activity.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, text), tr("共有", "Share")));
    }

    /** FilesPlus trash (DESIGN 5.12.5): open it, and how many days items are kept. */
    private void trash() {
        row(screen, tr("FilesPlus のゴミ箱を開く", "Open the FilesPlus trash"),
                tr("フォルダタブから削除したフォルダなど", "Folders deleted from the folder tabs, and more"),
                () -> TrashHooks.open(activity));
        String title = tr("ゴミ箱に残す日数", "Days to keep in the trash");
        int[] values = {7, 30, 60};
        String[] labels = {tr("7 日", "7 days"), tr("30 日（既定）", "30 days (default)"), tr("60 日", "60 days")};
        Supplier<Integer> selected = () -> {
            int days = ModSettings.trashRetentionDays();
            return days == 7 ? 0 : days == 60 ? 2 : 1;
        };
        Object pref = preference(title, labels[selected.get()]);
        bridge.setKey(pref, ModSettings.TRASH_RETENTION_DAYS);
        bridge.setClick(pref, listener(bridge.clickType(), () -> choices(title, labels, selected.get(), which -> {
            ModSettings.setTrashRetentionDays(values[which]);
            bridge.setSummary(pref, labels[which]);
        })));
        bridge.addTo(screen, pref);
    }

    private void thumbnails() {
        toggle(screen, tr("動画のサムネイルを保存", "Cache video thumbnails"), null,
                ModSettings.THUMBS_VIDEO_CACHE, true);
        Object usage = thumbnailUsage();
        String title = tr("キャッシュの上限", "Cache limit");
        String[] labels = {"100 MB", "250 MB", "500 MB", "1,000 MB"};
        List<Integer> limits = List.of(100, 250, 500, 1000);
        Supplier<Integer> selected = () -> {
            int index = limits.indexOf(ModSettings.getInt(ModSettings.THUMBS_VIDEO_LIMIT_MB, 500));
            return index < 0 ? 2 : index;
        };
        Object limitRow = row(screen, title, labels[selected.get()], null);
        bridge.setClick(limitRow, listener(bridge.clickType(), () -> choices(title, labels, selected.get(), which -> {
            ModSettings.putInt(ModSettings.THUMBS_VIDEO_LIMIT_MB, limits.get(which));
            bridge.setSummary(limitRow, labels[which]);
            VideoThumbHooks.applyLimit(japanese, text -> updateThumbnailUsage(usage, text));
        })));
        String clear = tr("動画のサムネイルキャッシュを消去", "Clear video thumbnail cache");
        row(screen, clear, null, () -> {
            TextView message = new TextView(activity);
            message.setText(tr("保存した動画のサムネイルをすべて消去しますか？",
                    "Clear all saved video thumbnails?"));
            Dialog dialog = bridge.dialog(activity, clear, message, tr("消去", "Clear"), tr("キャンセル", "Cancel"));
            dialog.show();
            View positive = dialog.findViewById(android.R.id.button1);
            if (positive == null) { dialog.dismiss(); throw new IllegalStateException("Clear button missing"); }
            positive.setOnClickListener(view -> safely(() -> {
                dialog.dismiss();
                VideoThumbHooks.clear(japanese, text -> updateThumbnailUsage(usage, text));
            }));
        });
    }

    private Object thumbnailUsage() {
        Object row = row(screen, tr("動画のサムネイルキャッシュ", "Video thumbnail cache"),
                tr("使用量を確認中…", "Checking usage…"), null);
        VideoThumbHooks.usage(japanese, text -> updateThumbnailUsage(row, text));
        return row;
    }

    private void updateThumbnailUsage(Object row, String text) {
        activity.runOnUiThread(() -> safely(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) bridge.setSummary(row, text);
        }));
    }

    private void diagnostics() {
        String crash = app.filesplus.extension.CrashLog.last();
        if (crash != null) {
            String firstLine = crash.split("\n", 2)[0];
            row(screen, tr("前回のクラッシュ", "Last crash"), firstLine,
                    () -> report(tr("前回のクラッシュ", "Last crash"), crash, true));
            row(screen, tr("クラッシュの記録をコピー", "Copy crash record"), null, () -> copy("Last crash", crash));
            row(screen, tr("クラッシュの記録を消す", "Dismiss crash record"), null, () -> {
                app.filesplus.extension.CrashLog.clear();
                activity.getWindow().getDecorView().post(activity::recreate);
            });
        }
        row(screen, tr("クリップボードのフック", "Clipboard hooks"),
                app.filesplus.extension.clip.ClipHooks.installedHooks(), null);
        Clipboard.State clip = Clipboard.get(activity);
        row(screen, tr("クリップボード", "Clipboard"),
                clip.isEmpty() ? tr("空", "Empty") : clip.mode.name() + " (" + clip.items.size() + ")", null);
        app.filesplus.extension.move.Destination lastFolder = DestinationHistory.last();
        row(screen, tr("送る", "Send to"), tr("履歴 " + DestinationHistory.size() + " 件、先頭 ",
                        DestinationHistory.size() + " in history, first ")
                + (lastFolder == null ? "-" : lastFolder.fullName()) + tr("、", ", ")
                + app.filesplus.extension.clip.ClipHooks.sendSummary(japanese), null);
        if (TrashHooks.installed()) trashDiagnostics();
        row(screen, tr("プレビューの長押しフック", "Preview long-press hook"),
                PreviewHooks.longPressInstalled() ? tr("適用済み", "Installed") : tr("未適用", "Not installed"),
                null);
        row(screen, tr("表示の切り替えのフック", "Switch view hooks"),
                ViewSwitch.hookStatus(japanese), null);
        row(screen, tr("ストレージブラウザのグリッド列数フック", "Storage grid columns hooks"),
                StorageGridColumns.installed() ? tr("適用済み", "Installed") : tr("未適用", "Not installed"), null);
        row(screen, tr("グリッドの動画の名前のフック", "Video names in storage grid hook"),
                app.filesplus.extension.browse.VideoTileNames.installed()
                        ? tr("適用済み", "Installed") : tr("未適用", "Not installed"), null);
        row(screen, tr("GIF を動画として再生", "GIF as video"),
                app.filesplus.extension.media.gif.GifHooks.summary(japanese), null);
        row(screen, tr("再生エンジン（VLC）", "Playback engine (VLC)"),
                app.filesplus.extension.media.vlc.VlcHooks.summary(japanese), null);
        row(screen, tr("圧縮ファイルのフック", "Archives filter hooks"),
                app.filesplus.extension.browse.ArchiveFilter.installed()
                        ? tr("適用済み", "Installed") : tr("未適用", "Not installed"), null);
        boolean videoThumbs = VideoThumbHooks.installed();
        row(screen, tr("動画のサムネイルフック", "Video thumbnail cache hooks"),
                videoThumbs ? tr("適用済み", "Installed") : tr("未適用", "Not installed"), null);
        if (videoThumbs) {
            thumbnailUsage();
            String title = tr("動画のサムネイルテスト", "Video thumbnail test");
            row(screen, title, null, () -> {
                toast(tr("テスト中…", "Testing…"));
                VideoThumbHooks.selfTest(japanese, text -> activity.runOnUiThread(() -> safely(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) report(title, text, true);
                })));
            });
        }
        boolean smbRoots = app.filesplus.extension.smb.SmbRoots.installed();
        row(screen, tr("SMB のストレージブラウザフック", "SMB storage browser hooks"),
                smbRoots ? tr("適用済み", "Installed") : tr("未適用", "Not installed"), null);
        if (smbRoots) {
            row(screen, tr("SMB をストレージブラウザで開く", "Open SMB in the storage browser"),
                    null, () -> app.filesplus.extension.smb.SmbRoots.openFirst(activity));
            row(screen, tr("壊れた SMB 引数を試す", "Try a broken SMB argument"), null, () -> {
                boolean refused = app.filesplus.extension.smb.SmbRoots.selfTestBrokenRoot(activity);
                DiagLog.i("smb", "Broken SMB argument refused: " + refused);
                toast(refused ? tr("成功: 起動を拒否", "PASS: refused") : tr("失敗: 起動を拒否せず", "FAIL: not refused"));
            });
        }
        deviceReport = deviceReport();
        row(screen, tr("端末情報", "Device information"), deviceReport, () -> report(pageTitle(), deviceReport, true));
        Object codecs = row(screen, tr("動画デコーダー", "Video decoders"),
                tr("動画デコーダーを確認中…", "Checking video decoders…"),
                () -> report(tr("動画デコーダー", "Video decoders"), decoderReport, true));
        row(screen, tr("SMB テスト", "SMB test"),
                tr("接続・一覧・先頭 1 KB の読み取りを確かめます", "Checks connect, listing and a 1 KB read"),
                () -> activity.startActivity(intent(activity, "smb").putExtra("filesplus_smb_test", true)));
        addOriginalScreenTests();
        row(screen, tr("貼り付けの判定テスト", "Paste rules test"),
                tr("一時フォルダで、クリップボードと貼り付けの規則を確かめます",
                        "Checks the clipboard and the paste rules in a temporary folder"),
                this::runPasteTest);
        safetyTest();
        app.filesplus.extension.ops.PasteUndo.Record undo = app.filesplus.extension.ops.PasteUndo.last();
        row(screen, tr("直前の貼り付けを元に戻す", "Undo the last paste"),
                undo == null ? tr("戻せる貼り付けはありません", "Nothing to undo")
                        : undo.entries.size() + tr(" 件（", (undo.entries.size() == 1 ? " item (" : " items (")) + undo.destination
                        + tr("）", ")"),
                () -> {
                    app.filesplus.extension.ops.PasteUndo.Record now = app.filesplus.extension.ops.PasteUndo.last();
                    app.filesplus.extension.move.PasteUndoRunner.undo(activity.getApplicationContext(),
                            now == null ? null : now.token,
                            text -> android.widget.Toast.makeText(activity.getApplicationContext(), text,
                                    android.widget.Toast.LENGTH_LONG).show());
                });
        String crossVolumeCopy = app.filesplus.extension.foldertabs.TabMove.lastCrossVolumeCopy();
        row(screen, tr("ボリューム間コピーの結果", "Last cross-volume copy"),
                crossVolumeCopy == null ? tr("記録なし", "No copy yet") : crossVolumeCopy, null);
        Context app = activity.getApplicationContext();
        operationDiagnostics(app);
        row(screen, tr("テキストで共有", "Share as text"), null, () ->
                share(pageTitle(), deviceReport + "\n\n" + decoderReport + "\n\n" + logReport()
                        + (crash == null ? "" : "\n\nLast crash:\n"
                                + (crash.length() > 12_000 ? crash.substring(0, 12_000) + "\n…" : crash))));
        row(screen, tr("ログを消去", "Clear log"), null, DiagLog::clear);
        row(screen, tr("ログ", "Log"), tr("タップで表示（新しい順）", "Tap to show (newest first)"),
                () -> report(tr("診断ログ", "Diagnostic log"), logReport(), true));
        row(screen, tr("ログをコピー", "Copy log"), null, () -> copy("Diagnostic log", logReport()));
        Object smb = category("SMB");
        bridge.addTo(screen, smb);
        row(smb, tr("現在の SMB の状態", "Live SMB activity"), null, () ->
                report("SMB", SmbDiagnostics.liveReport(), true));
        String copyThreads = tr("スレッドの状態をコピー", "Copy thread dump");
        row(smb, copyThreads, null, () -> copy(copyThreads, SmbDiagnostics.threadReport()));
        new Thread(() -> {
            String result;
            try { result = decoderReport(); }
            catch (Throwable t) { hookError(t); result = tr("動画デコーダー情報を取得できません。", "Video decoder information unavailable."); }
            String text = result;
            activity.runOnUiThread(() -> safely(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                decoderReport = text;
                bridge.setSummary(codecs, text);
            }));
        }, "ModKit-diagnostics").start();
    }

    private void trashDiagnostics() {
        String title = tr("FilesPlus のゴミ箱", "FilesPlus trash");
        Object summary = row(screen, title, tr("読み込み中…", "Loading…"), null);
        TrashHooks.summary(activity, japanese, text -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) bridge.setSummary(summary, text);
        });
        String test = tr("ゴミ箱の自己テスト", "Trash self test");
        row(screen, test, tr("内部ストレージの一時フォルダで、戻す・完全に削除・期限を確かめます",
                "Checks restore, permanent delete and expiry in a temporary folder"), () -> {
            toast(tr("テスト中…", "Testing…"));
            TrashHooks.selfTest(activity, text -> {
                DiagLog.i("trash", "Trash self test:\n" + text);
                if (!activity.isFinishing() && !activity.isDestroyed()) report(test, text, true);
            });
        });
        String purge = tr("期限切れを今すぐ削除", "Remove expired items now");
        row(screen, purge, null, () -> TrashHooks.purgeNow(activity, text -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) toast(text);
        }));
    }

    private void operationDiagnostics(Context app) {
        String title = tr("操作の記録", "Operation log");
        String unfinished = tr("未完了・要確認", "Unfinished operations");
        row(screen, title, null, () -> readOperationDiagnostics(app, false, info -> copy(title, info.log)));
        Object preference = preference(unfinished, tr("読み込み中…", "Loading…"));
        bridge.setClick(preference, listener(bridge.clickType(), () -> readOperationDiagnostics(app, false, info -> {
            bridge.setSummary(preference, info.summary);
            ScrollView scroll = new ScrollView(activity);
            TextView body = new TextView(activity);
            body.setText(info.unfinished);
            body.setTextIsSelectable(true);
            scroll.addView(body);
            Dialog dialog = bridge.dialog(activity, unfinished, scroll, tr("コピー", "Copy"),
                    tr("もう一度回復する", "Recover again"));
            dialog.show();
            View copyDetails = dialog.findViewById(android.R.id.button1);
            View recover = dialog.findViewById(android.R.id.button2);
            if (copyDetails == null || recover == null) {
                dialog.dismiss();
                throw new IllegalStateException("Original report buttons missing");
            }
            copyDetails.setOnClickListener(v -> safely(() -> copy(unfinished, info.unfinished)));
            recover.setOnClickListener(v -> safely(() -> {
                dialog.dismiss();
                readOperationDiagnostics(app, true, result -> bridge.setSummary(preference, result.summary));
            }));
        })));
        bridge.addTo(screen, preference);
        readOperationDiagnostics(app, false, info -> bridge.setSummary(preference, info.summary));
    }

    private void readOperationDiagnostics(Context app, boolean retry,
                                          java.util.function.Consumer<OperationJournal.Info> action) {
        OperationJournal.diagnostics(app, japanese, retry, info -> activity.runOnUiThread(() -> safely(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) action.accept(info);
        })));
    }

    /** Runs the clipboard / paste rules self test off the UI thread and shows the PASS / FAIL lines in a dialog. */
    private void runPasteTest() {
        toast(tr("テスト中…", "Testing…"));
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            String result;
            try { result = PasteSelfTest.runDevice(app); }
            catch (Throwable t) { hookError(t); result = "FAIL unexpected exception: " + t; }
            String text = result;
            DiagLog.i("clip", "Paste rules test:\n" + text);
            activity.runOnUiThread(() -> safely(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                report(tr("貼り付けの判定テスト", "Paste rules test"), text, true);
            }));
        }, "ModKit-paste-test").start();
    }

    /** Safety test (DESIGN 10.13): asks first, because it writes about 100 MB to each volume for a moment. */
    private void safetyTest() {
        String title = tr("安全確認テスト", "Safety test");
        String last = SafetyTest.lastSummary(activity, japanese);
        Object row = preference(title, last != null ? last
                : tr("この端末でコピー・移動・写真の一覧・ゴミ箱が正しく動くかと、速さを確かめます",
                        "Checks copying, moving, the photo list and the trash on this phone, and measures speed"));
        bridge.setClick(row, listener(bridge.clickType(), () -> safely(() -> {
            Dialog dialog = bridge.dialog(activity, title, reportView(tr(
                    "内部ストレージと SD カードに、それぞれ一時的に約 100 MB を書きます。写真のテスト用に「Pictures」に"
                            + "一時フォルダを作り、終わったら全部消します。今あるファイルには触りません。1 分ほどかかります。",
                    "Writes about 100 MB to the internal storage and the SD card for a moment, and makes a temporary folder "
                            + "with test pictures in \"Pictures\". Everything is removed at the end; your files are not "
                            + "touched. Takes about a minute.")), tr("開始", "Start"), tr("キャンセル", "Cancel"));
            dialog.show();
            View button = dialog.findViewById(android.R.id.button1);
            if (button == null) { dialog.dismiss(); throw new IllegalStateException("Start button missing"); }
            button.setOnClickListener(v -> safely(() -> {
                dialog.dismiss();
                startSafetyTest(title, row);
            }));
        })));
        bridge.addTo(screen, row);
        safetyRow = row;
        safetyPage = new WeakReference<>(this);
        String lastResult = tr("前回の安全確認テストの結果", "Last safety test result");
        row(screen, lastResult, null, () -> {
            String text = SafetyTest.lastReport(activity);
            if (text == null) toast(tr("まだありません", "None yet"));
            else report(lastResult, text, true);
        });
    }

    /** The newest diagnostics page: a rotated screen gets the result of the test its predecessor started. */
    private static WeakReference<SettingsPages> safetyPage = new WeakReference<>(null);
    private Object safetyRow;

    private static void safetyTestDone(Context app, boolean japanese, String title, String text) {
        SettingsPages page = safetyPage.get();
        if (page == null || page.activity.isFinishing() || page.activity.isDestroyed()) {
            Toast.makeText(app, japanese ? "安全確認テストが終わりました。結果は 診断 →「前回の安全確認テストの結果」にあります"
                    : "Safety test finished. See Diagnostics → Last safety test result", Toast.LENGTH_LONG).show();
            return;
        }
        page.safely(() -> {
            page.bridge.setSummary(page.safetyRow, SafetyTest.lastSummary(app, japanese));
            page.report(title, text, true);
        });
    }

    private void startSafetyTest(String title, Object row) {
        Context app = activity.getApplicationContext();
        boolean ja = japanese;
        SafetyTest.Start start = SafetyTest.start(app, ja, text -> safetyTestDone(app, ja, title, text));
        if (start == SafetyTest.Start.STARTED) bridge.setSummary(row, SafetyTest.lastSummary(app, japanese));
        toast(start == SafetyTest.Start.STARTED ? tr("テスト中…", "Testing…")
                : start == SafetyTest.Start.RUNNING ? tr("テスト中です", "The test is already running")
                : tr("ほかの操作が終わってから始めてください", "Wait until the running paste has finished"));
    }

    private void addOriginalScreenTests() {
        row(screen, tr("DCIM をストレージブラウザで開く（2 段）", "Open DCIM in storage browser (2-level stack)"),
                null, () -> OriginalScreens.openStorage(activity, OriginalScreens.stackFor(activity,
                        new File(Environment.getExternalStorageDirectory(), "DCIM")), false));
        row(screen, tr("画像を Camera タブでメディアブラウザに開く", "Open Images → Camera tab in media browser"),
                null, () -> OriginalScreens.openMedia(activity, Category.IMAGES, "Camera", false));
        row(screen, tr("フォルダを選ぶ（選んだパスを表示）", "Pick a folder (shows the picked path in a Toast)"),
                null, () -> OriginalScreens.pickFolder(activity, REQUEST_PICK_FOLDER));
        row(screen, tr("壊れた引数を試す（開かず、Toast が出るはず）", "Try a broken param (must not launch, must toast)"),
                null, () -> {
                    boolean refused = OriginalScreens.selfTestBrokenParam(activity);
                    DiagLog.i("screens", "Broken param refused: " + refused);
                    toast(refused ? tr("成功: 起動を拒否", "PASS: refused") : tr("失敗: 起動を拒否せず", "FAIL: not refused"));
                });
        row(screen, "ScreenArgs.deviceSelfTest()", null, () -> {
            String result = ScreenArgs.deviceSelfTest() + "\n" + ScreenArgs.selfTest();
            DiagLog.i("screens", result);
            report("ScreenArgs", result, true);
        });
    }

    private void smb() {
        if (activity.getIntent().getBooleanExtra("filesplus_smb_test", false)) {
            editConnection(null, null, true);
            return;
        }
        String id = activity.getIntent().getStringExtra("filesplus_connection");
        if (id != null) {
            SmbConnection connection = SmbConnectionStore.get(id);
            if (connection == null && !activity.getIntent().getBooleanExtra("filesplus_smb_new", false)) {
                throw new IllegalStateException("Connection no longer exists");
            }
            editConnection(connection, id, false);
            return;
        }
        SMB_LISTS.put(activity, SmbRoots.revision());
        SmbRoots.trackActivities(activity);
        for (SmbConnection connection : SmbConnectionStore.all()) {
            Object pref = row(screen, connection.label(), smbSummary(connection), () -> activity.startActivity(
                    intent(activity, "smb").putExtra("filesplus_connection", connection.id)));
            WeakReference<SettingsPages> owner = new WeakReference<>(this);
            SmbSwipe.register(pref, restore -> {
                SettingsPages pages = owner.get();
                if (pages == null) restore.run();
                else pages.confirmDelete(connection, restore);
            });
        }
        row(screen, tr("接続先を追加", "Add a connection"), null, () -> activity.startActivity(
                intent(activity, "smb").putExtra("filesplus_connection", SmbConnection.newId())
                        .putExtra("filesplus_smb_new", true)));
    }

    public static void refreshSmbList(Activity host) {
        try {
            Long shown = SMB_LISTS.get(host);
            if (shown != null && shown != SmbRoots.revision() && !host.isFinishing() && !host.isDestroyed()) {
                SMB_LISTS.remove(host);
                host.recreate();
            }
        } catch (Throwable t) { hookError(t); }
    }

    private void confirmDelete(SmbConnection connection, Runnable restore) {
        Dialog dialog = bridge.dialog(activity, tr("接続先の削除", "Delete connection"),
                reportView(tr("「" + connection.label() + "」を削除します。保存したパスワードも消えます。",
                        "Delete \"" + connection.label() + "\"? The saved password is removed too.")),
                tr("削除", "Delete"), tr("キャンセル", "Cancel"));
        dialog.setOnDismissListener(d -> restore.run());
        dialog.show();
        View button = dialog.findViewById(android.R.id.button1);
        if (button == null) { dialog.dismiss(); throw new IllegalStateException("Delete button missing"); }
        button.setOnClickListener(v -> safely(() -> {
            dialog.dismiss();
            SMB_WRITES.execute(() -> SmbConnectionStore.delete(connection.id));
        }));
    }

    private interface FieldValue { void set(String value); }

    private void field(String title, Supplier<String> value, int type, FieldValue save,
            boolean secret, ConnectionEditor editor) {
        Object pref = preference(title, secret ? null : value.get());
        bridge.setClick(pref, listener(bridge.clickType(), () -> safely(() -> input(title, value.get(), type, typed -> {
            save.set(typed);
            if (!secret) bridge.setSummary(pref, typed);
            editor.changed();
            return null;
        }))));
        bridge.addTo(screen, pref);
    }

    private void editConnection(SmbConnection existing, String id, boolean testOnly) {
        ConnectionEditor editor = new ConnectionEditor(existing, id, testOnly);
        SmbConnectionForm form = editor.form;
        int text = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        field(tr("ホスト", "Host"), () -> form.host, text | InputType.TYPE_TEXT_VARIATION_URI,
                v -> form.host = v, false, editor);
        field(tr("ユーザー（空欄でゲスト）", "User (blank for guest)"), () -> form.user, text,
                v -> form.user = v, false, editor);
        String passwordTitle = editor.hasPassword
                ? tr("パスワード（空欄で変更しない）", "Password (blank keeps it)") : tr("パスワード", "Password");
        field(passwordTitle, () -> "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                v -> form.password = v, true, editor);
        field(tr("表示名（任意）", "Display name (optional)"), () -> form.name, text,
                v -> form.name = v, false, editor);
        field(tr("ポート", "Port"), () -> form.port, InputType.TYPE_CLASS_NUMBER, v -> form.port = v, false, editor);
        field(tr("共有名（空欄なら共有の一覧）", "Share name (blank lists shares)"), () -> form.share, text,
                v -> form.share = v, false, editor);
        field(tr("開始フォルダ（共有名が空なら 共有名/フォルダ）", "Start folder (share/folder when no share name)"),
                () -> form.start, text, v -> form.start = v, false, editor);
        field(tr("ドメイン（任意）", "Domain (optional)"), () -> form.domain, text, v -> form.domain = v, false, editor);
        Object open = row(screen, tr("開く場所", "Open at"), openAt(form), null);
        bridge.setClick(open, listener(bridge.clickType(), () -> safely(() -> choices(tr("開く場所", "Open at"),
                new String[]{tr("開始フォルダ", "Start folder"), tr("前回開いていたフォルダ", "Last folder")},
                form.openStart ? 0 : 1, selected -> {
                    form.openStart = selected == 0;
                    bridge.setSummary(open, openAt(form));
                    editor.changed();
                }))));
        editor.status = row(screen, tr("状態", "Status"), "", null);
        editor.showError(form.error(existing, editor.hasPassword, !testOnly));
        row(screen, tr("接続テスト", "Connection test"), null, editor::test);
        if (!testOnly && existing == null) editor.refreshAfterFirstSave();
    }

    private String openAt(SmbConnectionForm form) {
        return form.openStart ? tr("開始フォルダ", "Start folder") : tr("前回開いていたフォルダ", "Last folder");
    }

    private static final class ConnectionEdit {
        final SmbConnection connection;
        final String password;
        final int revision;

        ConnectionEdit(SmbConnection connection, String password, int revision) {
            this.connection = connection;
            this.password = password;
            this.revision = revision;
        }
    }

    /** UI-thread draft state. Valid field changes are saved in order with the same connection id. */
    private final class ConnectionEditor {
        final SmbConnectionForm form;
        final boolean testOnly;
        SmbConnection saved;
        Object status;
        final ArrayDeque<ConnectionEdit> edits = new ArrayDeque<>();
        ConnectionEdit writing;
        boolean hasPassword;
        boolean testing;
        int revision;
        int statusRevision;

        ConnectionEditor(SmbConnection existing, String id, boolean testOnly) {
            form = new SmbConnectionForm(existing, id);
            saved = existing;
            this.testOnly = testOnly;
            hasPassword = existing != null && SmbConnectionStore.hasPassword(existing.id);
        }

        void refreshAfterFirstSave() {
            // A rotated editor can be built before the previous activity's first write has committed.
            SMB_WRITES.execute(() -> {
                if (SmbConnectionStore.get(form.id) == null) return;
                activity.runOnUiThread(() -> safely(() -> {
                    if (revision == 0 && !activity.isFinishing() && !activity.isDestroyed()) activity.recreate();
                }));
            });
        }

        void changed() {
            if (testOnly) {
                revision++;
                showError(form.error(null, false, false));
                return;
            }
            ConnectionEdit ahead = edits.isEmpty() ? writing : edits.peekLast();
            SmbConnection expected = ahead == null ? saved : ahead.connection;
            boolean expectedPassword = ahead == null ? hasPassword : !ahead.connection.user.isEmpty();
            SmbConnectionForm.Error error = form.error(expected, expectedPassword, true);
            if (error != null) {
                statusRevision = ++revision;
                showError(error);
                return;
            }
            SmbConnection next = form.connection();
            String password = next.user.isEmpty() || form.password.isEmpty() ? null : form.password;
            if (!SmbConnectionForm.needsSave(next, expected, password)) {
                if (ahead != null) statusRevision = ahead.revision;
                if (!testing) summary(ahead == null ? tr("保存しました", "Saved") : tr("保存中…", "Saving…"));
                return;
            }
            if (password != null) form.password = "";
            statusRevision = ++revision;
            edits.addLast(new ConnectionEdit(next, password, statusRevision));
            summary(tr("保存中…", "Saving…"));
            persist();
        }

        void persist() {
            if (writing != null || edits.isEmpty()) return;
            ConnectionEdit edit = edits.removeFirst();
            writing = edit;
            SmbConnection previous = saved;
            SMB_WRITES.execute(() -> {
                // The same launch ID identifies the draft across rotation. Read behind the older queued write.
                SmbConnection baseline = previous == null ? SmbConnectionStore.get(edit.connection.id) : previous;
                boolean storedPassword = baseline != null && SmbConnectionStore.hasPassword(baseline.id);
                SmbConnectionForm.Error error = SmbConnectionForm.passwordError(
                        edit.connection, edit.password != null, baseline, storedPassword);
                String password = edit.connection.user.isEmpty() ? "" : edit.password;
                boolean success = error == null && (!SmbConnectionForm.needsSave(edit.connection, baseline, edit.password)
                        || SmbConnectionStore.save(edit.connection, password, baseline));
                activity.runOnUiThread(() -> safely(() -> {
                    writing = null;
                    saved = success ? edit.connection : baseline;
                    hasPassword = success && password != null ? !password.isEmpty() : storedPassword;
                    if (edit.revision == statusRevision) {
                        if (!success && edit.password != null) form.password = edit.password;
                        if (error != null) showError(error);
                        else summary(success ? tr("保存しました", "Saved")
                                : tr("保存できませんでした。保存データとパスワードを確認してください",
                                        "Could not save. Check saved data and password."));
                    }
                    persist();
                }));
            });
        }

        boolean showError(SmbConnectionForm.Error error) {
            if (error == null) {
                summary("");
                return false;
            }
            switch (error) {
                case HOST: summary(tr("ホストを入力してください", "Enter a host")); break;
                case PORT: summary(tr("ポートは1〜65535です", "Port must be 1–65535")); break;
                case SHARE: summary(tr("共有名に / や \\ は使えません", "No / or \\ in a share name")); break;
                case PATH: summary(tr("開始フォルダを確認してください", "Check the start folder")); break;
                case PASSWORD: summary(tr("パスワードを入力してください", "Enter the password")); break;
                case CHANGED_CREDENTIALS:
                    summary(tr("ホスト・ユーザーを変えたときはパスワードを入力してください",
                            "Enter the password when the host or user changes"));
                    break;
            }
            return true;
        }

        void summary(String value) {
            if (!activity.isFinishing() && !activity.isDestroyed()) bridge.setSummary(status, value);
        }

        void test() {
            if (writing != null) {
                summary(tr("保存中です。少し待ってからもう一度お試しください。", "Saving… try again in a moment"));
                return;
            }
            if (testing || showError(form.error(saved, hasPassword, !testOnly))) return;
            SmbConnection connection = form.connection();
            SmbConnection stored = saved;
            String password = form.password;
            int tested = revision;
            testing = true;
            summary(tr("接続中… 最大で1分ほどかかります", "Connecting… this may take up to a minute"));
            new Thread(() -> {
                String result;
                try {
                    result = testOnly ? SmbTester.run(connection.host, connection.port, connection.user, password,
                            connection.domain, connection.share, connection.startPath)
                            : runSmbConnectionTest(connection, password, stored);
                } catch (Throwable t) { result = smbErrorText(t); }
                String message = result;
                activity.runOnUiThread(() -> safely(() -> {
                    testing = false;
                    if (tested != revision || activity.isFinishing() || activity.isDestroyed()) return;
                    summary(message);
                    report(tr("SMB テストの結果", "SMB test result"), message, true);
                }));
            }, "ModKit-smb-test").start();
        }
    }

    private View reportView(String text) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextIsSelectable(true);
        return view;
    }

    private int skipValue(String key) {
        return ModSettings.SKIP_DOUBLE_TAP_SEC.equals(key) ? ModSettings.skipDoubleTapSec() : ModSettings.skipButtonSec();
    }

    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }
    private String seconds(int number) { return number + tr("秒", " seconds"); }
    private String tr(String ja, String en) { return japanese ? ja : en; }
    private String yesNo(boolean value) { return value ? tr("はい", "Yes") : tr("いいえ", "No"); }
    private void safely(Runnable action) {
        try { action.run(); }
        catch (Throwable t) {
            hookError(t);
            toast(t instanceof IllegalArgumentException ? t.getMessage()
                    : tr("操作に失敗しました。診断ログを確認してください。", "Action failed. See diagnostic log."));
        }
    }
    private String smbSummary(SmbConnection c) {
        StringBuilder line = new StringBuilder(c.host);
        if (c.port != 445) line.append(':').append(c.port);
        if (c.hasShare()) line.append('/').append(c.share);
        if (!c.startPath.isEmpty()) line.append('/').append(c.startPath);
        line.append(" · ").append(c.user.isEmpty() ? tr("ゲスト", "Guest") : c.user);
        if (!c.user.isEmpty() && !SmbConnectionStore.hasPassword(c.id)) {
            line.append(" · ").append(tr("パスワード未入力", "no password"));
        }
        return line.toString();
    }

    private String runSmbConnectionTest(SmbConnection c, String typedPassword, SmbConnection existing) {
        // A throwaway id keeps the test away from the pooled session of the saved connection.
        SmbConnection probe = new SmbConnection(SmbConnection.newId(), c.displayName, c.host, c.port, c.share,
                c.startPath, c.user, c.domain, c.openWhere, "");
        String password = null;
        if (!c.user.isEmpty()) {
            password = !typedPassword.isEmpty() ? typedPassword
                    : (existing == null ? null : SmbConnectionStore.password(existing.id));
            // Never guess an empty password: repeated failed logons can lock the account.
            if (password == null) return tr("パスワードを入力してください", "Enter the password");
        }
        long started = System.currentTimeMillis();
        try {
            SmbVfs vfs = new SmbVfs(probe, password);
            List<SmbEntry> entries = vfs.list(probe.startPath);
            vfs.stat(probe.startPath);
            // No share and no start folder: the entries are the server's shares.
            boolean shareList = !probe.hasShare() && probe.startPath.isEmpty();
            StringBuilder result = new StringBuilder("OK: ").append(entries.size())
                    .append(shareList ? tr(" 件の共有", " shares") : tr(" 件", " entries"));
            if (shareList && !entries.isEmpty()) {
                result.append(" (");
                for (int i = 0; i < entries.size() && i < 5; i++) result.append(i > 0 ? ", " : "").append(entries.get(i).name);
                result.append(entries.size() > 5 ? ", …)" : ")");
            }
            SmbEntry firstFile = null;
            for (SmbEntry entry : entries) {
                if (!entry.isDir) {
                    firstFile = entry;
                    break;
                }
            }
            if (firstFile != null) {
                try (InputStream in = vfs.openRead(SmbPath.join(probe.startPath, firstFile.name), 0)) {
                    int count = in.read(new byte[1024]);
                    result.append(tr("、先頭 ", ", read ")).append(Math.max(count, 0)).append(" bytes (")
                            .append(firstFile.name).append(')');
                } catch (Throwable t) {
                    result.append(tr("、読み取り失敗: ", ", read failed: ")).append(SmbErrors.describe(t));
                }
            }
            return result.append(" · ").append(System.currentTimeMillis() - started).append(" ms").toString();
        } catch (Throwable t) {
            DiagLog.i("smb", "Connection test failed: " + SmbErrors.describe(t));
            return smbErrorText(t);
        } finally {
            SmbSessionPool.close(probe.id);
        }
    }

    /** A short, readable one-liner for a failure; the technical detail follows in parentheses. */
    private String smbErrorText(Throwable t) {
        String detail = " (" + SmbErrors.describe(t) + ")";
        if (SmbErrors.isPasswordMissing(t)) return tr("パスワードが読めません。入力し直してください", "Password unreadable, please re-enter");
        if (SmbErrors.isShareListUnavailable(t)) {
            return tr("サーバーが共有の一覧を返しませんでした。共有名を入力してください",
                    "The server did not list its shares. Enter the share name") + detail;
        }
        if (SmbErrors.isAuthFailure(t)) return tr("ユーザー名またはパスワードが違います", "Wrong user name or password") + detail;
        if (SmbErrors.hasStatus(t, "STATUS_BAD_NETWORK_NAME")) return tr("共有名が見つかりません", "Share not found") + detail;
        if (SmbErrors.isNotFound(t)) return tr("開始フォルダが見つかりません", "Start folder not found") + detail;
        if (SmbErrors.isUnreachable(t)) return tr("サーバーに接続できません", "Cannot reach the server") + detail;
        return tr("失敗", "Failed") + detail;
    }

    private String deviceReport() {
        String version;
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            version = info.versionName + " (" + info.getLongVersionCode() + ")";
        } catch (Throwable t) {
            DiagLog.e("diagnostics", "Cannot read app version", t);
            version = tr("取得不可", "Unavailable");
        }
        return tr("メーカー / モデル: ", "Manufacturer / model: ") + Build.MANUFACTURER + " / " + Build.MODEL
                + "\nAndroid: " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")"
                + "\n" + tr("対応 ABI: ", "Supported ABIs: ") + String.join(", ", Build.SUPPORTED_ABIS)
                + "\n" + tr("アプリの ABI: ", "App ABI: ") + appAbi()
                + "\n" + tr("アプリ: ", "App: ") + activity.getPackageName() + "\n" + tr("バージョン: ", "Version: ") + version;
    }

    private String decoderReport() {
        StringBuilder report = new StringBuilder(tr("動画デコーダー", "Video decoders"));
        String[] types = {"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"};
        MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
        for (String type : types) {
            report.append("\n\n").append(type);
            boolean found = false;
            for (MediaCodecInfo info : infos) {
                if (info.isEncoder()) continue;
                for (String supported : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(supported)) continue;
                    found = true;
                    report.append("\n\n").append(info.getName());
                    try {
                        report.append("\n").append(tr("ハードウェア: ", "Hardware: ")).append(yesNo(info.isHardwareAccelerated()))
                                .append(" / ").append(tr("ソフトウェア: ", "Software: ")).append(yesNo(info.isSoftwareOnly()));
                        MediaCodecInfo.VideoCapabilities video = info.getCapabilitiesForType(supported).getVideoCapabilities();
                        if (video == null) throw new IllegalStateException("No video capabilities");
                        report.append("\n").append(tr("最大幅 × 高さ（各上限）: ", "Max width × height (individual limits): "))
                                .append(video.getSupportedWidths().getUpper()).append(" × ")
                                .append(video.getSupportedHeights().getUpper());
                        probe(report, video, 1920, 1080, 60);
                        probe(report, video, 2560, 1440, 30);
                        probe(report, video, 3840, 2160, 30);
                    } catch (Throwable t) {
                        DiagLog.e("diagnostics", "Cannot read " + info.getName() + " / " + type, t);
                        report.append("\n").append(tr("機能情報を取得できません", "Capabilities unavailable"));
                    }
                }
            }
            if (!found) report.append("\n").append(tr("デコーダーなし", "No decoder found"));
        }
        return report.toString();
    }

    private void probe(StringBuilder report, MediaCodecInfo.VideoCapabilities video, int width, int height, int rate) {
        report.append("\n").append(width).append('×').append(height).append('@').append(rate).append(": ");
        try {
            report.append(yesNo(video.areSizeAndRateSupported(width, height, rate)));
        } catch (Throwable t) {
            DiagLog.e("diagnostics", "Cannot query size/rate " + width + "x" + height + "@" + rate, t);
            report.append(tr("不明", "Unknown"));
        }
    }

    private String logReport() {
        List<String> entries = DiagLog.snapshot();
        Collections.reverse(entries);
        return entries.isEmpty() ? tr("ログはありません", "No log entries") : String.join("\n\n", entries);
    }

    private String appAbi() {
        try {
            String dir = activity.getApplicationInfo().nativeLibraryDir;
            return (android.os.Process.is64Bit() ? "64bit" : "32bit")
                    + (dir == null ? "" : " (" + dir.substring(dir.lastIndexOf('/') + 1) + ")");
        } catch (Throwable t) {
            DiagLog.e("diagnostics", "Cannot read app ABI", t);
            return "?";
        }
    }

}
