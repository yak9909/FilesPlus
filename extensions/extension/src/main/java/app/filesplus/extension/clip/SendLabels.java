package app.filesplus.extension.clip;

import java.util.List;
import java.util.Locale;

/** Texts of the send-to dialog (DESIGN §5.13). Plain Java, so it is tested on the JVM. */
final class SendLabels {
    private SendLabels() {}

    static String menu(boolean ja) { return ja ? "送る" : "Send to…"; }

    static String other(boolean ja) { return ja ? "ほかのフォルダを選ぶ…" : "Choose another folder…"; }

    static String title(boolean ja) { return ja ? "送り先" : "Send to"; }

    /**
     * One dialog row: "name (place)". The place is the parent folder's name, or the volume's name when the parent is
     * a volume root. A volume root itself is shown by its volume name. {@code roots} index 0 is the internal storage,
     * the others are SD cards in order.
     */
    static String row(String path, List<String> roots, boolean ja) {
        String clean = trim(path);
        int volume = indexOf(roots, clean);
        if (volume >= 0) return volumeName(volume, ja);
        int slash = clean.lastIndexOf('/');
        String name = clean.substring(slash + 1);
        String parent = slash <= 0 ? "" : clean.substring(0, slash);
        if (parent.isEmpty()) return clean;
        int parentVolume = indexOf(roots, parent);
        String place = parentVolume >= 0 ? volumeName(parentVolume, ja) : parent.substring(parent.lastIndexOf('/') + 1);
        return ja ? name + "（" + place + "）" : name + " (" + place + ")";
    }

    private static String volumeName(int index, boolean ja) {
        if (index == 0) return ja ? "内部ストレージ" : "Internal storage";
        String card = ja ? "SD カード" : "SD card";
        return index == 1 ? card : card + " " + index;
    }

    private static int indexOf(List<String> roots, String path) {
        String key = path.toLowerCase(Locale.ROOT);
        for (int i = 0; i < roots.size(); i++) {
            if (trim(roots.get(i)).toLowerCase(Locale.ROOT).equals(key)) return i;
        }
        return -1;
    }

    private static String trim(String path) {
        String out = path == null ? "" : path;
        while (out.length() > 1 && out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }
}
