package app.filesplus.extension.browse;

import java.util.List;
import java.util.stream.IntStream;

public final class PreviewStartIndexSelfTest {
    public static void main(String[] args) {
        List<Integer> laterWindow = IntStream.range(50, 150).boxed().toList();
        List<String> firstWindow = List.of("a", "b", "video");
        check("one leading file trimmed", 51,
                PreviewStartIndex.absoluteIndex(50, laterWindow, 51, 50, 0));
        check("seven folders and a spacer, no trim", 2,
                PreviewStartIndex.absoluteIndex(2, firstWindow, "video", 0, 7));
        check("file missing", 88,
                PreviewStartIndex.absoluteIndex(88, laterWindow, 151, 50, 0));
        check("window starts in the folder section", 2,
                PreviewStartIndex.absoluteIndex(1, firstWindow, "video", 5, 7));
        System.out.println("Preview start index: ALL PASS (4 checks)");
    }

    private static void check(String label, int expected, int actual) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
        System.out.println("PASS " + label);
    }
}
