package app.filesplus.extension.diag;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;

import app.filesplus.extension.foldertabs.FolderTrash;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.Journal;
import app.filesplus.extension.ops.SafetyFolders;
import app.filesplus.extension.ops.SafetyReport;
import app.filesplus.extension.ops.SafetyScenes;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * What MediaStore on this phone does with the engine's renames and with its own trash (DESIGN 10.13, 9 #11, #12,
 * #14). Works only on pictures this test made, in this run's folders. Blocking: runs on the safety test's thread.
 */
final class SafetyMedia {
    private static final Uri FILES = MediaStore.Files.getContentUri("external");
    private static final int IMAGE = MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE;
    private static final int SCAN_SECONDS = 30;

    private static final class Row {
        long id;
        String path;
        int type;
        long size;
        int trashed;

        @Override public String toString() {
            return new File(path).getName() + " type=" + type + " size=" + size + (trashed != 0 ? " trashed" : "");
        }
    }

    private final Context app;
    private final Fs fs;
    private final Journal journal;
    private final SafetyReport report;
    private final Random random = new Random();

    SafetyMedia(Context app, Fs fs, Journal journal, SafetyReport report) {
        this.app = app;
        this.fs = fs;
        this.journal = journal;
        this.report = report;
    }

    private String tr(String ja, String en) { return report.tr(ja, en); }

    /** #11: a file and a folder renamed onto their reservation, as a paste does. */
    void reservation(SafetyScenes.Place place, String visible, String label) throws Exception {
        String name = label + "#11 " + tr("予約の上へのファイルの確定", "file onto its reservation");
        String from = folder(visible, "file-from");
        String to = folder(visible, "file-to");
        byte[] png = picture();
        String source = fs.child(from, "a.png");
        SafetyScenes.write(fs, source, png);
        SafetyScenes.Moved moved = SafetyScenes.transfer(fs, journal, Journal.PathKind.COPY, source, place.volume,
                place.removable, to, place.volume, place.removable);
        String target = fs.child(to, "a.png");
        report.info(name + tr("（直後の行）", " (rows right after)"), below(to).toString());
        boolean scanned = scan(Collections.singletonList(target));
        List<Row> rows = below(to);
        report.info(name + tr("（スキャンのあとの行）", " (rows after the scan)"), rows.toString());
        report.check(name + tr(": 画像の行がちょうど 1 つ", ": exactly one picture row"),
                moved.error == null && scanned && exact(rows, target, png.length), why(moved, scanned, rows));
        int temporary = exact(moved.item.temporary()).size();
        report.check(name + tr(": 一時ファイルの行が残らない", ": no row of the temporary file"), temporary == 0,
                temporary + " row(s)");

        name = label + "#11 " + tr("予約の上へのフォルダの確定", "folder onto its reservation");
        String parent = folder(visible, "folder-from");
        String destination = folder(visible, "folder-to");
        String folder = fs.child(parent, "F");
        fs.mkdir(folder);
        List<String> pictures = Arrays.asList("b.png", "c.png");
        List<String> before = new ArrayList<>();
        for (String picture : pictures) {
            before.add(fs.child(folder, picture));
            SafetyScenes.write(fs, fs.child(folder, picture), png);
        }
        scanned = scan(before);
        // TabMove reads the children MediaStore knows before the rename, then scans the old and the new paths.
        List<String> known = FolderTrash.mediaPathsOf(app, new File(folder));
        // No source volume: if the rename ever fell back to a copy, the engine must not use the real trash.
        moved = SafetyScenes.transfer(fs, journal, Journal.PathKind.RENAME, folder, null, place.removable,
                destination, place.volume, place.removable);
        String renamed = fs.child(destination, "F");
        report.info(name + tr("（直後の行）", " (rows right after)"),
                tr("前 ", "old ") + below(folder) + tr("、後 ", ", new ") + below(renamed));
        List<String> paths = new ArrayList<>();
        paths.add(folder);
        paths.addAll(known);
        paths.add(renamed);
        for (String child : known) paths.add(renamed + child.substring(folder.length()));
        scanned &= scan(paths);
        rows = below(renamed);
        boolean ok = moved.error == null && scanned && known.size() == 2 && rows.size() == 2;
        for (String picture : pictures) {
            List<Row> one = exact(fs.child(renamed, picture));
            ok &= one.size() == 1 && one.get(0).type == IMAGE && one.get(0).size == png.length;
        }
        report.check(name + tr(": 中の画像の行が新しいパスに 1 つずつ", ": one picture row each at the new path"), ok,
                why(moved, scanned, rows) + ", known before " + known.size());
        List<Row> old = below(folder);
        report.check(name + tr(": 古いパスの行がない", ": no rows at the old path"), old.isEmpty(), old.toString());
    }

    /** #12: the trash of MediaStore, written the way the app's own delete does it. */
    void trash(String visible, String label) throws Exception {
        String name = label + "#12 " + tr("MediaStore のゴミ箱", "MediaStore trash");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            report.skip(name, tr("Android 11 未満", "before Android 11"));
            return;
        }
        String folder = folder(visible, "trash");
        String path = fs.child(folder, "t.png");
        byte[] png = picture();
        SafetyScenes.write(fs, path, png);
        boolean scanned = scan(Collections.singletonList(path));
        List<Row> rows = exact(path);
        if (!scanned || rows.size() != 1) {
            report.check(name + tr(": 行がある", ": has a row"), false, "scan " + scanned + ", " + rows);
            return;
        }
        ContentResolver resolver = app.getContentResolver();
        // The row must be named through its own volume: through "external" the provider takes the new trash name
        // for a move to the internal storage and refuses it for an SD card.
        String mediaVolume;
        try (Cursor cursor = resolver.query(ContentUris.withAppendedId(FILES, rows.get(0).id),
                new String[]{"volume_name"}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IllegalStateException("No volume for " + path);
            mediaVolume = cursor.getString(0);
        }
        Uri uri = MediaStore.Files.getContentUri(mediaVolume, rows.get(0).id);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_TRASHED, 1);
        int updated = resolver.update(uri, values, null, null);
        Row trashed = null;
        String expires = null;
        String owner = null;
        try (Cursor cursor = resolver.query(uri, new String[]{"_id", "_data", "media_type", "_size", "is_trashed",
                "date_expires", "owner_package_name"}, includeHidden(null, null), null)) {
            if (cursor != null && cursor.moveToFirst()) {
                trashed = row(cursor);
                trashed.trashed = cursor.getInt(4);
                expires = cursor.getString(5);
                owner = cursor.getString(6);
            }
        }
        String fileName = trashed == null ? "" : new File(trashed.path).getName();
        long until = SafetyFolders.trashedExpiry(fileName, "t.png");
        report.check(name + tr(": ゴミ箱に入る", ": goes to the trash"), updated == 1 && trashed != null
                        && trashed.trashed == 1 && until > 0 && fs.lstat(trashed.path) != null && fs.lstat(path) == null,
                "updated " + updated + ", " + trashed + ", file there " + (trashed != null && fs.lstat(trashed.path) != null));
        report.info(name, tr("ファイル名 ", "file name ") + fileName + tr("、期限 ", ", expires in ") + days(until)
                + " / date_expires " + days(expires == null ? -1 : Long.parseLong(expires))
                + tr("、持ち主 ", ", owner ") + owner + tr("、全ファイルの権限 ", ", all-files access ")
                + Environment.isExternalStorageManager());
        values.put(MediaStore.MediaColumns.IS_TRASHED, 0);
        int restored = resolver.update(uri, values, null, null);
        report.check(name + tr(": 元の名前と中身に戻る", ": comes back with its name and content"),
                restored == 1 && SafetyScenes.same(fs, path, png), "updated " + restored + ", " + below(folder));
        report.info(name, tr("このテストが作ったファイルだけの結果。ほかのアプリの写真は手で確かめる",
                "this test's own file only; check other apps' photos by hand"));
    }

    /** #14: a folder with a picture renamed below .FilesPlus is no longer a picture anywhere. */
    void hidden(String volume, String visible, String work, String label) throws Exception {
        String name = label + "#14 .FilesPlus";
        String marker = fs.child(fs.child(volume, ".FilesPlus"), ".nomedia");
        report.check(name + tr(": .nomedia を作れる", ": .nomedia can be made"), fs.lstat(marker) != null, marker);
        String folder = folder(visible, "hide");
        String path = fs.child(folder, "h.png");
        SafetyScenes.write(fs, path, picture());
        boolean scanned = scan(Collections.singletonList(path));
        int shown = images(path);
        List<String> known = FolderTrash.mediaPathsOf(app, new File(folder));
        String inside = fs.child(work, "hide");
        fs.rename(folder, inside);
        // The same paths as FolderTrash.refreshMediaStore.
        List<String> paths = new ArrayList<>(known);
        paths.add(folder);
        paths.add(inside);
        scanned &= scan(paths);
        String hiddenPath = fs.child(inside, "h.png");
        int old = images(path);
        int moved = images(hiddenPath);
        report.info(name + tr("（移したあとの行）", " (rows after the move)"), below(inside).toString());
        report.check(name + tr(": 移した写真が画像に出ない", ": the moved picture is no longer listed"),
                scanned && shown == 1 && old == 0 && moved == 0, "scan " + scanned + ", before " + shown
                        + ", old path " + old + ", new path " + moved);
    }

    private String folder(String visible, String name) throws IOException {
        String folder = fs.child(visible, name);
        fs.mkdir(folder);
        return folder;
    }

    private static boolean exact(List<Row> rows, String path, long size) {
        return rows.size() == 1 && rows.get(0).path.equals(path) && rows.get(0).type == IMAGE && rows.get(0).size == size;
    }

    private static String why(SafetyScenes.Moved moved, boolean scanned, List<Row> rows) {
        return (moved.error == null ? "" : moved.error + ", ") + (scanned ? "" : "scan timed out, ") + rows;
    }

    private static String days(long seconds) {
        return seconds <= 0 ? "?" : String.format(Locale.ROOT, "%.1f d", (seconds - System.currentTimeMillis() / 1000) / 86_400.0);
    }

    /** A small PNG that is different every time. */
    private byte[] picture() {
        Bitmap bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
        for (int i = 0; i < 48 * 48; i++) bitmap.setPixel(i % 48, i / 48, random.nextInt() | Color.BLACK);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        bitmap.recycle();
        return out.toByteArray();
    }

    // ---- MediaStore ---------------------------------------------------------------------------------------

    private boolean scan(List<String> paths) throws InterruptedException { return scan(app, paths); }

    /** Scans and waits. False when the scanner did not answer in time. */
    private static boolean scan(Context app, List<String> paths) throws InterruptedException {
        if (paths.isEmpty()) return true;
        CountDownLatch done = new CountDownLatch(paths.size());
        MediaScannerConnection.scanFile(app, paths.toArray(new String[0]), null, (path, uri) -> done.countDown());
        return done.await(SCAN_SECONDS, TimeUnit.SECONDS);
    }

    private List<Row> exact(String path) { return query(app, "_data = ?", path); }

    private List<Row> below(String folder) {
        List<Row> rows = query(app, "_data LIKE ? ESCAPE '\\'", like(folder + "/"));
        rows.removeIf(row -> !row.path.startsWith(folder + "/"));
        return rows;
    }

    private static String like(String prefix) {
        return prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private int images(String path) {
        try (Cursor cursor = app.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_id"}, "_data = ?", new String[]{path}, null)) {
            if (cursor == null) throw new IllegalStateException("No answer from MediaStore");
            return cursor.getCount();
        }
    }

    /** Rows that match, including trashed and pending ones. */
    private static List<Row> query(Context app, String selection, String argument) {
        boolean r = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
        String[] columns = r ? new String[]{"_id", "_data", "media_type", "_size", "is_trashed"}
                : new String[]{"_id", "_data", "media_type", "_size"};
        List<Row> rows = new ArrayList<>();
        try (Cursor cursor = app.getContentResolver().query(FILES, columns,
                includeHidden(selection, argument), null)) {
            if (cursor == null) throw new IllegalStateException("No answer from MediaStore");
            while (cursor.moveToNext()) {
                Row row = row(cursor);
                if (r) row.trashed = cursor.getInt(4);
                if (row.path != null) rows.add(row);
            }
        }
        return rows;
    }

    private static Row row(Cursor cursor) {
        Row row = new Row();
        row.id = cursor.getLong(0);
        row.path = cursor.getString(1);
        row.type = cursor.getInt(2);
        row.size = cursor.getLong(3);
        return row;
    }

    private static Bundle includeHidden(String selection, String argument) {
        Bundle query = new Bundle();
        if (selection != null) {
            query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
            query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{argument});
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
            query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        }
        return query;
    }

    /** Rows in the test's folders whose file is gone. A file that was kept keeps its row. */
    private static List<Row> staleRows(Context app, Fs fs, String volume) throws IOException {
        List<Row> rows = query(app, "_data LIKE ? ESCAPE '\\'", like(volume + "/Pictures/" + SafetyFolders.PREFIX));
        rows.addAll(query(app, "_data LIKE ? ESCAPE '\\'", like(volume + "/.FilesPlus/selftest/")));
        rows.removeIf(row -> !SafetyFolders.owns(fs, volume, row.path));
        // The parents that finish() removed again have rows of their own.
        for (String parent : SafetyFolders.parents(fs, volume)) {
            rows.addAll(query(app, "_data = ?", parent));
        }
        List<Row> stale = new ArrayList<>();
        for (Row row : rows) if (fs.lstat(row.path) == null) stale.add(row);
        return stale;
    }

    /**
     * Drops the rows of deleted test files on one volume and returns how many of them are left. Scanning a missing path
     * removes its row; only a row that survives this is deleted by id, and only while its file is gone (I8).
     */
    static int removeRows(Context app, Fs fs, String volume) throws Exception {
        List<String> paths = new ArrayList<>();
        for (Row row : staleRows(app, fs, volume)) paths.add(row.path);
        scan(app, paths);
        for (Row row : staleRows(app, fs, volume)) {
            if (fs.lstat(row.path) == null) {
                app.getContentResolver().delete(ContentUris.withAppendedId(FILES, row.id), null, null);
            }
        }
        return staleRows(app, fs, volume).size();
    }
}
