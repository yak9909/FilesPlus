package app.filesplus.extension.browse;

import app.filesplus.extension.DiagLog;

import java.util.List;

/** Maps a tapped file to its position in the gallery's file-only order. */
public final class PreviewStartIndex {
    private PreviewStartIndex() {}

    static int absoluteIndex(int nativeIndex, List<?> files, Object file, int offset, int folderTotal) {
        int localIndex = files.indexOf(file);
        return localIndex < 0 ? nativeIndex : Math.max(0, offset - folderTotal) + localIndex;
    }

    public static int fix(int nativeIndex, List<?> files, Object file, int offset, int folderTotal) {
        try {
            int fixedIndex = absoluteIndex(nativeIndex, files, file, offset, folderTotal);
            if (fixedIndex != nativeIndex) {
                // File-only windows have no spacer. A valid native index then differs
                // from the absolute index by exactly the number of trimmed files.
                String removed = offset >= folderTotal && nativeIndex >= offset - folderTotal
                        && fixedIndex > nativeIndex ? ", removed=" + (fixedIndex - nativeIndex) : "";
                DiagLog.i("PreviewStartIndex", "start index " + nativeIndex + " -> " + fixedIndex
                        + ", window offset=" + offset + ", folder total=" + folderTotal + removed);
            }
            return fixedIndex;
        } catch (Throwable t) {
            hookError(t);
            return nativeIndex;
        }
    }

    public static void hookError(Throwable t) {
        try {
            DiagLog.e("PreviewStartIndex", "Could not fix the preview start index", t);
        } catch (Throwable ignored) {
            // Preserve the native launch even if diagnostics fail.
        }
    }
}
