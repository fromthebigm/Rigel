package ui.wk;

public final class DownloadSafetyTest {
    public static void main(String[] args) {
        require(FFMWKWebView.safeDownloadFileName("../../etc/passwd").equals("passwd"), "relative traversal");
        require(FFMWKWebView.safeDownloadFileName("/tmp/evil").equals("evil"), "absolute path");
        require(FFMWKWebView.safeDownloadFileName("a/b\\c").equals("c"), "mixed separators");
        require(FFMWKWebView.safeDownloadFileName("..").equals("download"), "dot dot");
        require(FFMWKWebView.safeDownloadFileName(".").equals("download"), "dot");
        require(FFMWKWebView.safeDownloadFileName("bad\nname.txt").equals("bad_name.txt"), "control char");
        require(!FFMWKWebView.safeDownloadFileName("x".repeat(500) + ".txt").isBlank(), "long name blank");
        require(FFMWKWebView.safeDownloadFileName("x".repeat(500) + ".txt")
                .codePointCount(0, FFMWKWebView.safeDownloadFileName("x".repeat(500) + ".txt").length()) <= 180,
                "long name not capped");
        System.out.println("Download filename safety passed: traversal, absolute, separators, controls, dots, length");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
