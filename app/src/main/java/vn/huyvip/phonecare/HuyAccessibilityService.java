package vn.huyvip.phonecare;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * "Quét sâu" không cần root: tự bấm nút trong trang thông tin của từng ứng dụng (giống cách các app dọn dẹp bán trên thị trường).
 * AN TOÀN:
 *  - Chỉ chạy khi có công việc do khách bấm; không làm gì khi rảnh.
 *  - CHỈ bấm đúng nút có chữ "xóa bộ nhớ đệm / clear cache" (hoặc "buộc dừng / force stop" khi khách chọn Ngủ đông).
 *  - KHÔNG BAO GIỜ bấm "Xóa dữ liệu / Clear data / Clear storage" (bị chặn bằng danh sách cấm).
 *  - Mỗi ứng dụng có giới hạn thời gian; gặp màn hình lạ thì bỏ qua, không bấm bậy.
 *  - Khách có thể bấm Dừng bất cứ lúc nào.
 */
public class HuyAccessibilityService extends AccessibilityService {
    static volatile HuyAccessibilityService inst;

    private static final String[] DENY = {"clear data", "clear storage", "xóa dữ liệu", "xoá dữ liệu", "xóa toàn bộ", "manage space", "quản lý dung lượng", "xóa tất cả", "reset", "uninstall", "gỡ", "disable", "tắt"};
    private static final String[] STORAGE_WORDS = {"storage", "lưu trữ", "bộ nhớ"};
    private static final String[] STOP_WORDS = {"force stop", "buộc dừng", "dừng buộc", "dừng ngay"};

    private final Handler h = new Handler(Looper.getMainLooper());
    private List<String> pkgs = new ArrayList<>(), labels = new ArrayList<>();
    private String mode = "cache";
    private int idx, stage, ok, skipped, failed;
    private long stageAt;
    private volatile boolean running, done, cancel;
    private String current = "";

    @Override protected void onServiceConnected() { inst = this; }
    @Override public boolean onUnbind(Intent i) { inst = null; running = false; return super.onUnbind(i); }
    @Override public void onDestroy() { inst = null; running = false; super.onDestroy(); }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) { /* không đọc/lưu bất cứ nội dung nào */ }
    @Override public void onInterrupt() { }

    // ---------------------------------------------------------------- điều khiển
    boolean startJob(List<String> p, List<String> l, String m) {
        if (running || p.isEmpty()) return false;
        pkgs = p; labels = l; mode = "stop".equals(m) ? "stop" : "cache";
        idx = 0; stage = 0; ok = 0; skipped = 0; failed = 0; cancel = false; done = false; running = true; current = "";
        h.post(tick);
        return true;
    }

    void stopJob() { cancel = true; }

    JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("running", running).put("done", done).put("idx", Math.min(idx, pkgs.size())).put("total", pkgs.size())
                    .put("current", current).put("ok", ok).put("skipped", skipped).put("failed", failed).put("mode", mode);
        } catch (Exception ignored) { }
        return o;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            try { step(); } catch (Throwable t) { fail(); }
            if (running) h.postDelayed(this, 450);
        }
    };

    private void finish() {
        running = false; done = true;
        toast(String.format(Locale.US, "Huy Phone Care: xong (%d thành công, %d bỏ qua, %d lỗi)", ok, skipped, failed));
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Throwable ignored) { }
    }

    private void toast(String s) { try { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { } }

    private void next() {
        idx++; stage = 0; stageAt = SystemClock.uptimeMillis();
        if (idx % 6 == 0 && idx < pkgs.size()) toast("Huy Phone Care: đang xử lý " + idx + "/" + pkgs.size());
    }
    private void good() { ok++; stage = 8; stageAt = SystemClock.uptimeMillis(); }
    private void skip() { skipped++; stage = 8; stageAt = SystemClock.uptimeMillis(); }
    private void fail() { failed++; stage = 8; stageAt = SystemClock.uptimeMillis(); }

    // ---------------------------------------------------------------- máy trạng thái cho từng ứng dụng
    private void step() {
        if (cancel || idx >= pkgs.size()) { finish(); return; }
        long now = SystemClock.uptimeMillis();
        String p = pkgs.get(idx), label = labels.get(idx);
        current = label;
        AccessibilityNodeInfo root;
        switch (stage) {
            case 0: // mở trang thông tin ứng dụng
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + p));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(i);
                } catch (Throwable t) { fail(); return; }
                stage = 1; stageAt = now; break;
            case 1: // chờ đúng trang của app này (phải thấy tên app trên màn hình)
                root = getRootInActiveWindow();
                if (root != null && hasText(root, label)) {
                    if (mode.equals("stop")) { stage = 3; stageAt = now; }
                    else {
                        AccessibilityNodeInfo clr = findClear(root);
                        if (clr != null) { stage = 2; stageAt = now; }
                        else {
                            AccessibilityNodeInfo st = findStorage(root);
                            if (st != null && click(st)) { stage = 2; stageAt = now; }
                        }
                    }
                }
                if (now - stageAt > 7000) fail();
                break;
            case 2: // trang Lưu trữ: bấm "Xóa bộ nhớ đệm"
                root = getRootInActiveWindow();
                if (root != null) {
                    AccessibilityNodeInfo clr = findClear(root);
                    if (clr != null) {
                        if (clr.isEnabled()) { if (click(clr)) good(); else fail(); } else skip();
                        return;
                    }
                }
                if (now - stageAt > 7000) fail();
                break;
            case 3: // Ngủ đông: bấm "Buộc dừng"
                root = getRootInActiveWindow();
                if (root != null) {
                    AccessibilityNodeInfo st = findByWords(root, STOP_WORDS, true);
                    if (st != null) {
                        if (!st.isEnabled()) { skip(); return; }
                        if (click(st)) { stage = 4; stageAt = now; }
                        return;
                    }
                }
                if (now - stageAt > 7000) fail();
                break;
            case 4: // hộp thoại xác nhận của chính Android (nút OK)
                root = getRootInActiveWindow();
                if (root != null) {
                    List<AccessibilityNodeInfo> b = root.findAccessibilityNodeInfosByViewId("android:id/button1");
                    if (b != null && !b.isEmpty() && click(b.get(0))) { good(); return; }
                }
                if (now - stageAt > 4000) fail();
                break;
            case 8: // thoát về: Back
                if (now - stageAt > 500) { performGlobalAction(GLOBAL_ACTION_BACK); stage = 9; stageAt = now; }
                break;
            case 9:
                if (now - stageAt > 350) { performGlobalAction(GLOBAL_ACTION_BACK); next(); }
                break;
            default: fail();
        }
    }

    // ---------------------------------------------------------------- tìm nút
    private static boolean hasAny(String t, String[] words) { for (String w : words) if (t.contains(w)) return true; return false; }

    private boolean hasText(AccessibilityNodeInfo root, String label) {
        List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(label);
        return l != null && !l.isEmpty();
    }

    private static String txt(AccessibilityNodeInfo n) {
        CharSequence c = n.getText();
        if (c == null) c = n.getContentDescription();
        return c == null ? "" : c.toString().toLowerCase(Locale.ROOT).trim();
    }

    /** Nút "Xóa bộ nhớ đệm": phải có chữ cache/đệm VÀ chữ xóa/clear, và KHÔNG có từ trong danh sách cấm. */
    private AccessibilityNodeInfo findClear(AccessibilityNodeInfo root) {
        for (String q : new String[]{"cache", "đệm", "bộ nhớ tạm"}) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(q);
            if (l == null) continue;
            for (AccessibilityNodeInfo n : l) {
                String t = txt(n);
                if (t.length() > 40) continue;
                boolean cache = t.contains("cache") || t.contains("đệm") || t.contains("bộ nhớ tạm") || t.contains("tệp tạm");
                boolean verb = t.contains("clear") || t.contains("xóa") || t.contains("xoá") || t.contains("dọn");
                if (cache && verb && !hasAny(t, DENY) && clickable(n) != null) return n;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findStorage(AccessibilityNodeInfo root) {
        for (String q : STORAGE_WORDS) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(q);
            if (l == null) continue;
            for (AccessibilityNodeInfo n : l) {
                String t = txt(n);
                if (t.length() > 40 || hasAny(t, DENY) || t.contains("clear") || t.contains("xóa") || t.contains("xoá")) continue;
                if ((t.startsWith("storage") || t.startsWith("lưu trữ") || t.startsWith("bộ nhớ")) && clickable(n) != null) return n;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findByWords(AccessibilityNodeInfo root, String[] words, boolean needClickable) {
        for (String q : words) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByText(q);
            if (l == null) continue;
            for (AccessibilityNodeInfo n : l) {
                String t = txt(n);
                if (t.length() > 30 || hasAny(t, DENY)) continue;
                if (hasAny(t, words) && (!needClickable || clickable(n) != null)) return n;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo clickable(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n;
        for (int i = 0; i < 5 && c != null; i++) { if (c.isClickable()) return c; c = c.getParent(); }
        return null;
    }

    private boolean click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = clickable(n);
        return c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }
}
