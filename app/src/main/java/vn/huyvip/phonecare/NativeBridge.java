package vn.huyvip.phonecare;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Cầu nối giữa giao diện và Android. NGUYÊN TẮC AN TOÀN:
 *  - Không bao giờ xóa thẳng file của khách: mọi thứ đi vào "Thùng rác" (khôi phục được 7 ngày).
 *  - Chỉ đụng tới vùng lưu trữ chung, KHÔNG đụng Android/, DCIM, Pictures, Documents, Music, Movies (trừ khi khách tự chọn file).
 *  - Không root, không hack: chỉ dùng API chính thức + quyền do khách tự cấp.
 */
public class NativeBridge {
    private static final long DAY = 24L * 3600 * 1000;
    private static final long TRASH_KEEP_MS = 7 * DAY;
    private static final Set<String> STD_DIRS = new HashSet<>(Arrays.asList(
            "android", "dcim", "pictures", "download", "downloads", "documents", "music", "movies", "podcasts",
            "ringtones", "alarms", "notifications", "audiobooks", "recordings", "screenshots"));

    private final Activity act;
    private final WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private final SharedPreferences sp;
    private final File root = Environment.getExternalStorageDirectory();
    private final File trashDir = new File(root, "HuyPhoneCare_Trash");
    private final String pkg;

    public NativeBridge(Activity a, WebView w) {
        act = a; web = w; pkg = a.getPackageName();
        sp = a.getSharedPreferences("hpc", Context.MODE_PRIVATE);
    }

    public void shutdown() { ex.shutdownNow(); }

    public void purgeOldTrashAsync() { ex.execute(() -> { try { purgeOld(); } catch (Throwable ignored) {} }); }

    // =====================================================================
    // Cầu nối JS
    // =====================================================================
    @JavascriptInterface
    public String sync(String m, String a) {
        try {
            JSONObject args = (a == null || a.isEmpty()) ? new JSONObject() : new JSONObject(a);
            switch (m) {
                case "deviceId": return new JSONObject().put("id", deviceId()).toString();
                case "perms": return perms().toString();
                case "info": return info().toString();
                case "openPerm": return openPerm(args.optString("name")).toString();
                case "openSettings": return openSettings(args.optString("action")).toString();
                case "openUrl": return openUrl(args.optString("url")).toString();
                case "appInfo": return appInfo(args.optString("pkg")).toString();
                case "uninstall": return uninstall(args.optString("pkg")).toString();
                case "share": return share(args.optString("text")).toString();
                case "getAnim": return getAnim().toString();
                case "getTimeout": return getTimeout().toString();
                default: return new JSONObject().put("err", "unknown").toString();
            }
        } catch (Throwable t) { return err(t); }
    }

    @JavascriptInterface
    public void async(final String id, final String m, final String a) {
        ex.execute(() -> {
            String out;
            try {
                JSONObject args = (a == null || a.isEmpty()) ? new JSONObject() : new JSONObject(a);
                switch (m) {
                    case "scanJunk": out = scanJunk().toString(); break;
                    case "cleanJunk": out = cleanJunk(args.optJSONArray("cats")).toString(); break;
                    case "largeFiles": out = largeFiles(args.optLong("minMB", 100)).toString(); break;
                    case "duplicates": out = duplicates().toString(); break;
                    case "trashFiles": out = trashFiles(args.optJSONArray("paths")).toString(); break;
                    case "trashDup": out = trashDup(args.optJSONArray("groups")).toString(); break;
                    case "trashList": out = trashList().toString(); break;
                    case "trashRestore": out = trashRestore(args.optString("id")).toString(); break;
                    case "trashEmpty": out = trashEmpty().toString(); break;
                    case "boost": out = boost(args.optJSONArray("keep")).toString(); break;
                    case "appStats": out = appStats().toString(); break;
                    case "setAnim": out = setAnim((float) args.optDouble("scale", 0.5)).toString(); break;
                    case "restoreAnim": out = restoreAnim().toString(); break;
                    case "setTimeout": out = setTimeout(args.optInt("ms", 30000)).toString(); break;
                    case "restoreTimeout": out = restoreTimeout().toString(); break;
                    default: out = new JSONObject().put("err", "unknown").toString();
                }
            } catch (Throwable t) { out = err(t); }
            final String payload = out;
            ui.post(() -> web.evaluateJavascript("window.__nat&&window.__nat(" + JSONObject.quote(id) + "," + JSONObject.quote(payload) + ")", null));
        });
    }

    private static String err(Throwable t) {
        try { return new JSONObject().put("err", String.valueOf(t.getClass().getSimpleName() + ": " + t.getMessage())).toString(); }
        catch (Exception e) { return "{\"err\":\"loi\"}"; }
    }

    // =====================================================================
    // Thông tin máy + quyền
    // =====================================================================
    private String deviceId() throws Exception {
        String aid = Settings.Secure.getString(act.getContentResolver(), Settings.Secure.ANDROID_ID);
        if (aid == null) aid = "0";
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest((aid + "|HPC1|" + pkg).getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(String.format(Locale.US, "%02X", d[i] & 0xff));
        return sb.toString();
    }

    private JSONObject perms() throws Exception {
        JSONObject o = new JSONObject();
        boolean files;
        if (Build.VERSION.SDK_INT >= 30) files = Environment.isExternalStorageManager();
        else files = act.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        o.put("files", files);
        o.put("usage", hasUsage());
        o.put("write", Settings.System.canWrite(act));
        PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
        o.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(pkg));
        o.put("secure", act.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED);
        return o;
    }

    @SuppressWarnings("deprecation")
    private boolean hasUsage() {
        try {
            AppOpsManager ao = (AppOpsManager) act.getSystemService(Context.APP_OPS_SERVICE);
            int mode = ao.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), pkg);
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) { return false; }
    }

    private JSONObject info() throws Exception {
        JSONObject o = new JSONObject();
        ActivityManager am = (ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        o.put("ramTotal", mi.totalMem).put("ramFree", mi.availMem);
        try {
            StatFs fs = new StatFs(root.getPath());
            o.put("stTotal", fs.getTotalBytes()).put("stFree", fs.getAvailableBytes());
        } catch (Throwable t) { o.put("stTotal", 0).put("stFree", 0); }
        Intent b = act.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            o.put("bat", sc > 0 ? Math.round(lv * 100f / sc) : -1);
            int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            o.put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL);
            o.put("health", b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0));
            o.put("temp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            o.put("volt", b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0));
            String tech = b.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
            o.put("tech", tech == null ? "" : tech);
        }
        o.put("model", Build.MANUFACTURER + " " + Build.MODEL).put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT);
        o.put("cores", Runtime.getRuntime().availableProcessors());
        return o;
    }

    // =====================================================================
    // Mở màn hình cấp quyền / cài đặt (tất cả đều do KHÁCH tự bấm đồng ý)
    // =====================================================================
    private void start(final Intent i) {
        ui.post(() -> {
            try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); act.startActivity(i); }
            catch (Throwable t) {
                try { Intent f = new Intent(Settings.ACTION_SETTINGS); f.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); act.startActivity(f); } catch (Throwable ignored) {}
            }
        });
    }

    private JSONObject openPerm(String name) throws Exception {
        Uri me = Uri.parse("package:" + pkg);
        switch (name) {
            case "files":
                if (Build.VERSION.SDK_INT >= 30) start(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, me));
                else ui.post(() -> act.requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 13));
                break;
            case "usage": start(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, me)); break;
            case "write": start(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, me)); break;
            case "battery": start(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, me)); break;
            default: return new JSONObject().put("ok", false);
        }
        return new JSONObject().put("ok", true);
    }

    private JSONObject openSettings(String action) throws Exception {
        if (action == null || !action.startsWith("android.settings.")) return new JSONObject().put("ok", false);
        start(new Intent(action));
        return new JSONObject().put("ok", true);
    }

    private JSONObject openUrl(String url) throws Exception {
        if (url == null || !url.startsWith("https://")) return new JSONObject().put("ok", false);
        start(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        return new JSONObject().put("ok", true);
    }

    private JSONObject appInfo(String p) throws Exception {
        if (p == null || p.isEmpty()) return new JSONObject().put("ok", false);
        start(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + p)));
        return new JSONObject().put("ok", true);
    }

    private JSONObject uninstall(String p) throws Exception {
        if (p == null || p.isEmpty()) return new JSONObject().put("ok", false);
        try {
            ApplicationInfo ai = act.getPackageManager().getApplicationInfo(p, 0);
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return new JSONObject().put("ok", false).put("err", "system");
        } catch (Exception e) { return new JSONObject().put("ok", false); }
        start(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + p))); // Android tự hỏi xác nhận
        return new JSONObject().put("ok", true);
    }

    private JSONObject share(String text) throws Exception {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, text);
        start(Intent.createChooser(i, "Chia sẻ"));
        return new JSONObject().put("ok", true);
    }

    // =====================================================================
    // QUÉT / DỌN RÁC AN TOÀN → THÙNG RÁC
    // =====================================================================
    private static final String[] CATS = {"thumbs", "temp", "partial", "apk", "empty"};

    private static String ext(String n) {
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    private boolean isSymlink(File f) {
        try { return Files.isSymbolicLink(f.toPath()); } catch (Throwable t) { return true; }
    }

    /** Tên danh mục của một file (hoặc null nếu KHÔNG phải rác). */
    private String classify(File f, boolean inThumbs, long now) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        long age = now - f.lastModified();
        if (inThumbs) return "thumbs";
        String e = ext(n);
        if ((e.equals("tmp") || e.equals("temp") || e.equals("log") || e.equals("dmp")) && age > DAY) return "temp";
        if ((e.equals("crdownload") || e.equals("part") || e.equals("download") || e.equals("opdownload")) && age > 3 * DAY) return "partial";
        if (e.equals("apk") && age > DAY) return "apk";
        return null;
    }

    private static class Walk {
        long deadline; int budget = 300000;
        Map<String, List<File>> files = new HashMap<>();
        Map<String, Long> bytes = new HashMap<>();
        List<File> emptyDirs = new ArrayList<>();
    }

    private boolean skipDir(File d, int depth) {
        String n = d.getName();
        if (depth == 0 && n.equalsIgnoreCase("android")) return true;
        if (d.equals(trashDir)) return true;
        if (n.startsWith(".") && !n.equalsIgnoreCase(".thumbnails")) return true; // thư mục ẩn thường là dữ liệu riêng của app
        return isSymlink(d);
    }

    /** Trả về true nếu thư mục rỗng sau khi duyệt. */
    private boolean walkJunk(File dir, int depth, boolean inThumbs, Walk w, long now) {
        if (System.currentTimeMillis() > w.deadline || w.budget <= 0 || depth > 9) return false;
        File[] list = dir.listFiles();
        if (list == null) return false;
        boolean empty = list.length == 0;
        boolean allGone = true;
        for (File f : list) {
            if (--w.budget <= 0) return false;
            if (f.isDirectory()) {
                if (skipDir(f, depth)) { allGone = false; continue; }
                boolean th = inThumbs || f.getName().equalsIgnoreCase(".thumbnails");
                boolean e = walkJunk(f, depth + 1, th, w, now);
                if (e) {
                    String lname = f.getName().toLowerCase(Locale.ROOT);
                    boolean standard = STD_DIRS.contains(lname) && depth == 0;
                    if (!standard && now - f.lastModified() > 2 * DAY) w.emptyDirs.add(f); else allGone = false;
                } else allGone = false;
            } else if (f.isFile() && !isSymlink(f)) {
                String c = classify(f, inThumbs, now);
                if (c == null) { allGone = false; continue; }
                w.files.computeIfAbsent(c, k -> new ArrayList<>()).add(f);
                w.bytes.merge(c, f.length(), Long::sum);
            } else allGone = false;
        }
        return empty;
    }

    private Walk doScan() {
        Walk w = new Walk();
        w.deadline = System.currentTimeMillis() + 25000;
        walkJunk(root, 0, false, w, System.currentTimeMillis());
        return w;
    }

    private JSONObject scanJunk() throws Exception {
        if (!perms().getBoolean("files")) return new JSONObject().put("err", "need_files");
        Walk w = doScan();
        JSONArray cats = new JSONArray();
        long total = 0;
        for (String c : CATS) {
            JSONArray sample = new JSONArray();
            int count; long bytes;
            if (c.equals("empty")) {
                count = w.emptyDirs.size(); bytes = 0;
                for (int i = 0; i < Math.min(30, count); i++) sample.put(rel(w.emptyDirs.get(i)));
            } else {
                List<File> l = w.files.get(c);
                count = l == null ? 0 : l.size(); bytes = w.bytes.containsKey(c) ? w.bytes.get(c) : 0;
                if (l != null) for (int i = 0; i < Math.min(30, l.size()); i++) sample.put(rel(l.get(i)));
            }
            total += bytes;
            cats.put(new JSONObject().put("id", c).put("count", count).put("bytes", bytes).put("sample", sample));
        }
        return new JSONObject().put("cats", cats).put("total", total);
    }

    private String rel(File f) {
        String p = f.getAbsolutePath(), r = root.getAbsolutePath();
        return p.startsWith(r) ? p.substring(r.length()) : p;
    }

    private JSONObject cleanJunk(JSONArray wanted) throws Exception {
        if (!perms().getBoolean("files")) return new JSONObject().put("err", "need_files");
        Set<String> want = new HashSet<>();
        if (wanted != null) for (int i = 0; i < wanted.length(); i++) want.add(wanted.getString(i));
        Walk w = doScan(); // quét lại ngay lúc dọn: không tin danh sách cũ
        int moved = 0, failed = 0, dirs = 0; long bytes = 0;
        for (String c : CATS) {
            if (!want.contains(c)) continue;
            if (c.equals("empty")) {
                for (File d : w.emptyDirs) {
                    String[] ls = d.list();
                    if (ls != null && ls.length == 0 && d.delete()) dirs++; // chỉ xóa thư mục RỖNG thật sự
                }
                continue;
            }
            List<File> l = w.files.get(c);
            if (l == null) continue;
            for (File f : l) {
                long sz = f.length();
                if (moveToTrash(f)) { moved++; bytes += sz; } else failed++;
            }
        }
        return new JSONObject().put("moved", moved).put("failed", failed).put("dirs", dirs).put("bytes", bytes);
    }

    // =====================================================================
    // File lớn + trùng lặp (khách tự chọn)
    // =====================================================================
    private void walkAll(File dir, int depth, List<File> out, long minBytes, long deadline, int[] budget) {
        if (System.currentTimeMillis() > deadline || budget[0] <= 0 || depth > 9) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (--budget[0] <= 0) return;
            if (f.isDirectory()) {
                if (skipDir(f, depth)) continue;
                walkAll(f, depth + 1, out, minBytes, deadline, budget);
            } else if (f.isFile() && !isSymlink(f) && f.length() >= minBytes) {
                out.add(f);
            }
        }
    }

    private JSONObject fileJson(File f) throws Exception {
        return new JSONObject().put("path", f.getAbsolutePath()).put("rel", rel(f)).put("name", f.getName())
                .put("size", f.length()).put("mtime", f.lastModified());
    }

    private JSONObject largeFiles(long minMB) throws Exception {
        if (!perms().getBoolean("files")) return new JSONObject().put("err", "need_files");
        List<File> l = new ArrayList<>();
        walkAll(root, 0, l, Math.max(20, minMB) * 1024 * 1024, System.currentTimeMillis() + 25000, new int[]{300000});
        Collections.sort(l, (a, b) -> Long.compare(b.length(), a.length()));
        JSONArray arr = new JSONArray();
        for (int i = 0; i < Math.min(60, l.size()); i++) arr.put(fileJson(l.get(i)));
        return new JSONObject().put("files", arr);
    }

    private String fullHash(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format(Locale.US, "%02x", x & 0xff));
            return sb.toString();
        } catch (Throwable t) { return null; }
    }

    private JSONObject duplicates() throws Exception {
        if (!perms().getBoolean("files")) return new JSONObject().put("err", "need_files");
        long deadline = System.currentTimeMillis() + 45000;
        List<File> l = new ArrayList<>();
        walkAll(root, 0, l, 200 * 1024, deadline, new int[]{300000});
        Map<Long, List<File>> bySize = new HashMap<>();
        for (File f : l) { if (f.length() <= 150L * 1024 * 1024) bySize.computeIfAbsent(f.length(), k -> new ArrayList<>()).add(f); }
        List<JSONObject> groups = new ArrayList<>();
        long hashed = 0;
        for (Map.Entry<Long, List<File>> e : bySize.entrySet()) {
            if (e.getValue().size() < 2) continue;
            if (System.currentTimeMillis() > deadline || hashed > 3L * 1024 * 1024 * 1024) break;
            Map<String, List<File>> byHash = new HashMap<>();
            for (File f : e.getValue()) {
                String h = fullHash(f); hashed += f.length();
                if (h != null) byHash.computeIfAbsent(h, k -> new ArrayList<>()).add(f);
            }
            for (List<File> g : byHash.values()) {
                if (g.size() < 2) continue;
                Collections.sort(g, Comparator.comparingLong(File::lastModified)); // cũ nhất = bản gốc, được giữ
                JSONArray fs = new JSONArray();
                for (File f : g) fs.put(fileJson(f));
                groups.add(new JSONObject().put("size", e.getKey()).put("files", fs).put("waste", e.getKey() * (g.size() - 1)));
            }
        }
        Collections.sort(groups, (a, b) -> Long.compare(b.optLong("waste"), a.optLong("waste")));
        JSONArray arr = new JSONArray();
        for (int i = 0; i < Math.min(40, groups.size()); i++) arr.put(groups.get(i));
        return new JSONObject().put("groups", arr);
    }

    /** Kiểm tra đường dẫn do giao diện gửi lên: phải nằm trong bộ nhớ chung, không phải Android/ và không phải thùng rác. */
    private File safeFile(String path) {
        try {
            File f = new File(path).getCanonicalFile();
            File r = root.getCanonicalFile();
            String fp = f.getPath(), rp = r.getPath() + File.separator;
            if (!fp.startsWith(rp)) return null;
            String relp = fp.substring(rp.length());
            if (relp.toLowerCase(Locale.ROOT).startsWith("android" + File.separator)) return null;
            if (f.getPath().startsWith(trashDir.getCanonicalPath() + File.separator)) return null;
            if (!f.isFile() || isSymlink(new File(path))) return null;
            return f;
        } catch (Throwable t) { return null; }
    }

    private JSONObject trashFiles(JSONArray paths) throws Exception {
        if (!perms().getBoolean("files")) return new JSONObject().put("err", "need_files");
        int moved = 0, failed = 0; long bytes = 0;
        if (paths != null) for (int i = 0; i < paths.length(); i++) {
            File f = safeFile(paths.getString(i));
            if (f == null) { failed++; continue; }
            long sz = f.length();
            if (moveToTrash(f)) { moved++; bytes += sz; } else failed++;
        }
        return new JSONObject().put("moved", moved).put("failed", failed).put("bytes", bytes);
    }

    private JSONObject trashDup(JSONArray groups) throws Exception {
        if (!perms().getBoolean("files")) return new JSONObject().put("err", "need_files");
        int moved = 0, failed = 0; long bytes = 0;
        if (groups != null) for (int g = 0; g < groups.length(); g++) {
            JSONObject grp = groups.getJSONObject(g);
            JSONArray all = grp.getJSONArray("all"), sel = grp.getJSONArray("sel");
            Set<String> selected = new HashSet<>();
            for (int i = 0; i < sel.length(); i++) selected.add(sel.getString(i));
            int remaining = 0;
            for (int i = 0; i < all.length(); i++) if (!selected.contains(all.getString(i)) && new File(all.getString(i)).isFile()) remaining++;
            for (int i = 0; i < sel.length(); i++) {
                if (remaining < 1) { remaining++; failed++; continue; } // luôn giữ lại ít nhất 1 bản
                File f = safeFile(sel.getString(i));
                if (f == null) { failed++; continue; }
                long sz = f.length();
                if (moveToTrash(f)) { moved++; bytes += sz; } else failed++;
            }
        }
        return new JSONObject().put("moved", moved).put("failed", failed).put("bytes", bytes);
    }

    // =====================================================================
    // THÙNG RÁC (khôi phục được 7 ngày)
    // =====================================================================
    private File indexFile() { return new File(trashDir, "index.json"); }

    private JSONArray readIndex() {
        try {
            File f = indexFile();
            if (!f.isFile()) return new JSONArray();
            byte[] b = Files.readAllBytes(f.toPath());
            return new JSONArray(new String(b, "UTF-8"));
        } catch (Throwable t) { return new JSONArray(); }
    }

    private void writeIndex(JSONArray a) {
        try { Files.write(indexFile().toPath(), a.toString().getBytes("UTF-8")); } catch (Throwable ignored) {}
    }

    private boolean moveToTrash(File f) {
        try {
            if (!trashDir.exists() && !trashDir.mkdirs()) return false;
            File nm = new File(trashDir, ".nomedia");
            if (!nm.exists()) { try { nm.createNewFile(); } catch (Throwable ignored) {} }
            String id = System.currentTimeMillis() + "_" + Integer.toHexString((int) (Math.random() * 0xffffff));
            File dir = new File(trashDir, id);
            if (!dir.mkdirs()) return false;
            File dst = new File(dir, f.getName());
            long size = f.length();
            if (!f.renameTo(dst)) { dir.delete(); return false; } // không đổi tên được thì KHÔNG đụng vào file
            JSONArray idx = readIndex();
            idx.put(new JSONObject().put("id", id).put("orig", f.getAbsolutePath()).put("name", f.getName()).put("size", size).put("at", System.currentTimeMillis()));
            writeIndex(idx);
            return true;
        } catch (Throwable t) { return false; }
    }

    private JSONObject trashList() throws Exception {
        JSONArray idx = readIndex(), keep = new JSONArray();
        long total = 0;
        for (int i = 0; i < idx.length(); i++) {
            JSONObject o = idx.getJSONObject(i);
            File d = new File(trashDir, o.getString("id") + File.separator + o.getString("name"));
            if (!d.exists()) continue;
            keep.put(o); total += o.optLong("size");
        }
        if (keep.length() != idx.length()) writeIndex(keep);
        return new JSONObject().put("items", keep).put("total", total).put("days", 7);
    }

    private JSONObject trashRestore(String id) throws Exception {
        JSONArray idx = readIndex(), left = new JSONArray();
        boolean ok = false;
        for (int i = 0; i < idx.length(); i++) {
            JSONObject o = idx.getJSONObject(i);
            if (!"*".equals(id) && !o.getString("id").equals(id)) { left.put(o); continue; }
            File src = new File(trashDir, o.getString("id") + File.separator + o.getString("name"));
            File dst = new File(o.getString("orig"));
            try {
                File par = dst.getParentFile();
                if (par != null && !par.exists()) par.mkdirs();
                if (dst.exists()) dst = new File(par, "(khoi phuc) " + dst.getName());
                if (src.exists() && src.renameTo(dst)) { ok = true; new File(trashDir, o.getString("id")).delete(); }
                else left.put(o);
            } catch (Throwable t) { left.put(o); }
        }
        writeIndex(left);
        return new JSONObject().put("ok", ok).put("left", left.length());
    }

    private void deleteTree(File f) {
        File[] c = f.listFiles();
        if (c != null) for (File x : c) { if (!isSymlink(x)) deleteTree(x); else x.delete(); }
        f.delete();
    }

    private JSONObject trashEmpty() throws Exception {
        int n = 0;
        File[] l = trashDir.listFiles();
        if (l != null) for (File f : l) { if (f.isDirectory()) { deleteTree(f); n++; } }
        writeIndex(new JSONArray());
        return new JSONObject().put("deleted", n);
    }

    private void purgeOld() throws Exception {
        if (!trashDir.exists()) return;
        JSONArray idx = readIndex(), left = new JSONArray();
        long now = System.currentTimeMillis();
        for (int i = 0; i < idx.length(); i++) {
            JSONObject o = idx.getJSONObject(i);
            if (now - o.optLong("at") > TRASH_KEEP_MS) deleteTree(new File(trashDir, o.getString("id")));
            else left.put(o);
        }
        writeIndex(left);
    }

    // =====================================================================
    // GIẢI PHÓNG RAM: chỉ dừng tiến trình NỀN của app người dùng cài (API chính thức)
    // =====================================================================
    private Set<String> protectedPkgs() {
        Set<String> s = new HashSet<>();
        s.add(pkg);
        PackageManager pm = act.getPackageManager();
        try {
            Intent h = new Intent(Intent.ACTION_MAIN); h.addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo r : pm.queryIntentActivities(h, 0)) s.add(r.activityInfo.packageName);
        } catch (Throwable ignored) {}
        try {
            String ime = Settings.Secure.getString(act.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            if (ime != null) { ComponentName c = ComponentName.unflattenFromString(ime); if (c != null) s.add(c.getPackageName()); }
        } catch (Throwable ignored) {}
        for (String key : new String[]{"enabled_accessibility_services", "enabled_notification_listeners"}) {
            try {
                String v = Settings.Secure.getString(act.getContentResolver(), key);
                if (v != null) for (String part : v.split(":")) { ComponentName c = ComponentName.unflattenFromString(part); if (c != null) s.add(c.getPackageName()); }
            } catch (Throwable ignored) {}
        }
        return s;
    }

    private long freeRam() {
        ActivityManager am = (ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.availMem;
    }

    private JSONObject boost(JSONArray keepArr) throws Exception {
        Set<String> keep = protectedPkgs();
        if (keepArr != null) for (int i = 0; i < keepArr.length(); i++) keep.add(keepArr.getString(i));
        PackageManager pm = act.getPackageManager();
        ActivityManager am = (ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE);
        long before = freeRam();
        int tried = 0;
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;  // không đụng app hệ thống
            if (keep.contains(ai.packageName)) continue;
            if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue;
            try { am.killBackgroundProcesses(ai.packageName); tried++; } catch (Throwable ignored) {}
        }
        try { Thread.sleep(900); } catch (InterruptedException ignored) {}
        long after = freeRam();
        return new JSONObject().put("tried", tried).put("before", before).put("after", after).put("freed", Math.max(0, after - before));
    }

    // =====================================================================
    // Thống kê ứng dụng (cần quyền "Truy cập sử dụng")
    // =====================================================================
    private JSONObject appStats() throws Exception {
        boolean usage = hasUsage();
        if (!usage) return new JSONObject().put("err", "need_usage");
        PackageManager pm = act.getPackageManager();
        StorageStatsManager ssm = (StorageStatsManager) act.getSystemService(Context.STORAGE_STATS_SERVICE);
        UsageStatsManager usm = (UsageStatsManager) act.getSystemService(Context.USAGE_STATS_SERVICE);
        long now = System.currentTimeMillis();
        Map<String, UsageStats> us = usm.queryAndAggregateUsageStats(now - 120 * DAY, now);
        List<JSONObject> list = new ArrayList<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
            if (ai.packageName.equals(pkg)) continue;
            if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue;
            JSONObject o = new JSONObject();
            o.put("pkg", ai.packageName).put("name", String.valueOf(pm.getApplicationLabel(ai)));
            long size = -1, cache = -1;
            try {
                StorageStats st = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, Process.myUserHandle());
                size = st.getAppBytes() + st.getDataBytes(); cache = st.getCacheBytes();
            } catch (Throwable ignored) {}
            o.put("size", size).put("cache", cache);
            UsageStats u = us == null ? null : us.get(ai.packageName);
            long last = u == null ? 0 : u.getLastTimeUsed();
            o.put("last", last);
            list.add(o);
        }
        Collections.sort(list, (a, b) -> Long.compare(b.optLong("size"), a.optLong("size")));
        JSONArray arr = new JSONArray();
        for (int i = 0; i < Math.min(150, list.size()); i++) arr.put(list.get(i));
        return new JSONObject().put("apps", arr);
    }

    // =====================================================================
    // Tinh chỉnh tùy chọn (luôn lưu giá trị gốc và có nút khôi phục)
    // =====================================================================
    private static final String[] ANIM = {Settings.Global.WINDOW_ANIMATION_SCALE, Settings.Global.TRANSITION_ANIMATION_SCALE, Settings.Global.ANIMATOR_DURATION_SCALE};

    private JSONObject getAnim() throws Exception {
        ContentResolver cr = act.getContentResolver();
        float v = Settings.Global.getFloat(cr, ANIM[0], 1f);
        return new JSONObject().put("scale", v).put("saved", sp.contains("anim0"));
    }

    private JSONObject setAnim(float scale) throws Exception {
        if (act.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED)
            return new JSONObject().put("ok", false).put("err", "need_secure");
        if (scale < 0.25f || scale > 1f) return new JSONObject().put("ok", false);
        ContentResolver cr = act.getContentResolver();
        if (!sp.contains("anim0")) {
            SharedPreferences.Editor e = sp.edit();
            for (int i = 0; i < 3; i++) e.putFloat("anim" + i, Settings.Global.getFloat(cr, ANIM[i], 1f));
            e.apply();
        }
        for (String k : ANIM) Settings.Global.putFloat(cr, k, scale);
        return new JSONObject().put("ok", true).put("scale", scale);
    }

    private JSONObject restoreAnim() throws Exception {
        if (act.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED)
            return new JSONObject().put("ok", false).put("err", "need_secure");
        ContentResolver cr = act.getContentResolver();
        for (int i = 0; i < 3; i++) Settings.Global.putFloat(cr, ANIM[i], sp.getFloat("anim" + i, 1f));
        sp.edit().remove("anim0").remove("anim1").remove("anim2").apply();
        return new JSONObject().put("ok", true);
    }

    private JSONObject getTimeout() throws Exception {
        int v = Settings.System.getInt(act.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 60000);
        return new JSONObject().put("ms", v).put("saved", sp.contains("tmo"));
    }

    private JSONObject setTimeout(int ms) throws Exception {
        if (!Settings.System.canWrite(act)) return new JSONObject().put("ok", false).put("err", "need_write");
        if (ms < 15000 || ms > 600000) return new JSONObject().put("ok", false);
        ContentResolver cr = act.getContentResolver();
        if (!sp.contains("tmo")) sp.edit().putInt("tmo", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 60000)).apply();
        Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, ms);
        return new JSONObject().put("ok", true);
    }

    private JSONObject restoreTimeout() throws Exception {
        if (!Settings.System.canWrite(act)) return new JSONObject().put("ok", false).put("err", "need_write");
        if (sp.contains("tmo")) {
            Settings.System.putInt(act.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, sp.getInt("tmo", 60000));
            sp.edit().remove("tmo").apply();
        }
        return new JSONObject().put("ok", true);
    }
}
