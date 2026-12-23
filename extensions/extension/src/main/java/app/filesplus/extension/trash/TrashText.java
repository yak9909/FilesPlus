package app.filesplus.extension.trash;

import android.content.Context;

import app.filesplus.extension.settings.SettingsHooks;

/** Toast and dialog texts of the FilesPlus trash, in Japanese and English. */
final class TrashText {
    private TrashText() {}

    static boolean ja(Context context) { return SettingsHooks.isJapanese(context); }

    static String restored(Context context, int restored, int renamed, int failed) {
        boolean ja = ja(context);
        StringBuilder text = new StringBuilder(ja ? restored + " 件を元に戻しました"
                : "Restored " + restored + (restored == 1 ? " item" : " items"));
        if (renamed > 0) text.append(ja ? "（" + renamed + " 件は名前を変えました）" : " (" + renamed + " renamed)");
        if (failed > 0) text.append(ja ? "。" + failed + " 件は戻せませんでした（診断を確認してください）"
                : ". " + failed + " could not be restored (see Diagnostics)");
        return text.toString();
    }

    static String deleted(Context context, boolean ok, int left) {
        boolean ja = ja(context);
        if (!ok) return ja ? "完全に削除できませんでした（診断を確認してください）" : "Could not delete (see Diagnostics)";
        if (left > 0) return ja ? "完全に削除しました。確認のあとに増えたものは残しました（" + left + " 件）"
                : "Deleted permanently. Items added after the confirmation were kept (" + left + ")";
        return ja ? "完全に削除しました" : "Deleted permanently";
    }

    static String empty(Context context) {
        return ja(context) ? "FilesPlus のゴミ箱は空です" : "The FilesPlus trash is empty";
    }

    static String entry(Context context) { return ja(context) ? "FilesPlus のゴミ箱" : "FilesPlus trash"; }

    static String restore(Context context) { return ja(context) ? "元に戻す" : "Restore"; }

    static String restoreAll(Context context) { return ja(context) ? "すべて元に戻す" : "Restore all"; }

    static String deletePermanently(Context context) { return ja(context) ? "完全に削除" : "Delete permanently"; }
}
