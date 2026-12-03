package com.muort.gallerydav;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * 同步配置。
 *
 * 注意：这份配置写在**相册自己的**私有 SharedPreferences 里（进程 = 相册进程，
 * uid = 相册 uid），所以相册设置页里改完立刻生效，也不需要跨进程通道。
 */
public final class Prefs {

    private static final String NAME = "gallerydav";

    public static final String K_URL = "url";
    public static final String K_USER = "user";
    public static final String K_PASS = "pass";
    public static final String K_ROOT = "root";
    public static final String K_WIFI_ONLY = "wifi_only";
    public static final String K_CHARGE_ONLY = "charge_only";
    public static final String K_VIDEOS = "videos";
    private static final String K_BACKUP_ALBUMS = "backup_albums";
    public static final String K_ENABLED = "enabled";
    public static final String K_LAST_RESULT = "last_result";
    public static final String K_LAST_AT = "last_at";
    /** 1.6.4 起上传 / 下载分开记账。 */
    public static final String K_LAST_UP = "last_up";
    public static final String K_LAST_UP_AT = "last_up_at";
    public static final String K_LAST_DOWN = "last_down";
    public static final String K_LAST_DOWN_AT = "last_down_at";
    public static final String K_MODE = "mode";
    public static final String K_DOWNLOAD = "download";
    /** 忽略 TLS 证书校验（自签 / 内网 NAS）。 */
    public static final String K_INSECURE = "insecure_tls";
    /** 已创建过的远端目录缓存（避免重启后重复 MKCOL）。 */
    private static final String K_DIR_CACHE = "dir_cache";
    private static final String K_DIR_CACHE_AT = "dir_cache_at";

    /** 备份：只上传，远端永不删除。 */
    public static final String MODE_BACKUP = "backup";
    /** 同步：本地删除删远端，远端删除删本地。 */
    public static final String MODE_SYNC = "sync";

    private Prefs() {
    }

    public static SharedPreferences sp(Context c) {
        // Application.attach 阶段 getApplicationContext() 可能还是 null，
        // 这时直接用传进来的 base Context（同一个 uid / 同一份数据目录）
        Context base = null;
        try {
            base = c.getApplicationContext();
        } catch (Throwable ignored) {
        }
        if (base == null) {
            base = c;
        }
        return base.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static String url(Context c) {
        return current(c).url;
    }

    public static String user(Context c) {
        return current(c).user;
    }

    public static String pass(Context c) {
        return current(c).pass;
    }

    /** 远端根目录，形如 /GalleryDav，末尾不带斜杠。 */
    public static String root(Context c) {
        return normalizeRoot(current(c).root);
    }

    public static String normalizeRoot(String raw) {
        String r = raw;
        if (r == null || r.trim().isEmpty()) {
            r = "/GalleryDav";
        }
        r = r.trim();
        if (!r.startsWith("/")) {
            r = "/" + r;
        }
        while (r.endsWith("/") && r.length() > 1) {
            r = r.substring(0, r.length() - 1);
        }
        return r;
    }

    public static boolean wifiOnly(Context c) {
        return sp(c).getBoolean(K_WIFI_ONLY, true);
    }

    public static boolean chargeOnly(Context c) {
        return sp(c).getBoolean(K_CHARGE_ONLY, false);
    }

    public static boolean includeVideos(Context c) {
        return sp(c).getBoolean(K_VIDEOS, true);
    }

    /** 未设置时备份全部相册，保留旧版行为。 */
    public static Set<String> backupAlbumKeys(Context c) {
        Set<String> keys = sp(c).getStringSet(K_BACKUP_ALBUMS, null);
        return keys == null ? null : new HashSet<>(keys);
    }

    public static boolean hasBackupAlbumFilter(Context c) {
        return sp(c).contains(K_BACKUP_ALBUMS);
    }

    public static void setBackupAlbumKeys(Context c, Set<String> keys) {
        SharedPreferences.Editor editor = sp(c).edit();
        if (keys == null) {
            editor.remove(K_BACKUP_ALBUMS);
        } else {
            editor.putStringSet(K_BACKUP_ALBUMS, new HashSet<>(keys));
        }
        editor.apply();
    }

    public static boolean enabled(Context c) {
        return sp(c).getBoolean(K_ENABLED, false);
    }

    /** true = 同步模式（双向删除），false = 备份模式（只传不删）。 */
    public static boolean syncMode(Context c) {
        return MODE_SYNC.equals(sp(c).getString(K_MODE, MODE_BACKUP));
    }

    public static void setSyncMode(Context c, boolean sync) {
        sp(c).edit().putString(K_MODE, sync ? MODE_SYNC : MODE_BACKUP).apply();
    }

    /** 是否把云端新增的图片 / 视频拉回相册（默认关）。 */
    public static boolean download(Context c) {
        return sp(c).getBoolean(K_DOWNLOAD, false);
    }

    public static void setDownload(Context c, boolean on) {
        sp(c).edit().putBoolean(K_DOWNLOAD, on).apply();
    }

    /** 是否忽略 TLS 证书校验（跟着当前连接走）。 */
    public static boolean insecureTls(Context c) {
        return current(c).insecure;
    }

    public static void setInsecureTls(Context c, boolean on) {
        Conn cur = current(c);
        cur.insecure = on;
        saveConn(c, cur);
    }

    /** 已创建过的远端目录（7 天过期，相册重启后不用再逐级 MKCOL）。按连接隔离。 */
    public static java.util.Set<String> dirCache(Context c) {
        java.util.Set<String> out = new java.util.HashSet<>();
        SharedPreferences p = sp(c);
        String pre = "conn." + currentId(c) + ".";
        long at = p.getLong(pre + K_DIR_CACHE_AT, 0);
        if (at <= 0 || System.currentTimeMillis() - at > 7L * 24 * 3600 * 1000) {
            return out;
        }
        String s = p.getString(pre + K_DIR_CACHE, "");
        if (s == null || s.isEmpty()) {
            return out;
        }
        for (String each : s.split("\n")) {
            if (!each.isEmpty()) {
                out.add(each);
            }
        }
        return out;
    }

    public static synchronized void appendDirCache(Context c, java.util.Collection<String> dirs) {
        if (dirs == null || dirs.isEmpty()) {
            return;
        }
        java.util.Set<String> cur = dirCache(c);
        cur.addAll(dirs);
        // 上限 3000 条，防止长期累积把 prefs 撑大
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String d : cur) {
            if (n >= 3000) {
                break;
            }
            if (n++ > 0) {
                sb.append('\n');
            }
            sb.append(d);
        }
        String pre = "conn." + currentId(c) + ".";
        sp(c).edit()
                .putString(pre + K_DIR_CACHE, sb.toString())
                .putLong(pre + K_DIR_CACHE_AT, System.currentTimeMillis())
                .apply();
    }

    public static boolean configured(Context c) {
        return !url(c).trim().isEmpty();
    }

    public static long lastRunAt(Context c) {
        return sp(c).getLong(K_LAST_AT, 0);
    }

    public static String lastResult(Context c) {
        String msg = sp(c).getString(K_LAST_RESULT, "");
        long at = lastRunAt(c);
        if (at <= 0 || msg.isEmpty()) {
            return msg;
        }
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US);
        return "[" + f.format(new java.util.Date(at)) + "] " + msg;
    }

    public static void recordResult(Context c, String message) {
        sp(c).edit()
                .putString(K_LAST_RESULT, message)
                .putLong(K_LAST_AT, System.currentTimeMillis())
                .apply();
    }

    /** 上传阶段的结果（「上次上传」用）。 */
    public static String lastUpload(Context c) {
        String s = stamp(c, K_LAST_UP, K_LAST_UP_AT);
        return s.isEmpty() ? lastResult(c) : s;   // 老版本只有 last_result，做一次回退
    }

    public static void recordUpload(Context c, String message) {
        sp(c).edit()
                .putString(K_LAST_UP, message)
                .putLong(K_LAST_UP_AT, System.currentTimeMillis())
                .apply();
    }

    /** 下载阶段的结果（「上次下载」用）。 */
    public static String lastDownload(Context c) {
        return stamp(c, K_LAST_DOWN, K_LAST_DOWN_AT);
    }

    public static void recordDownload(Context c, String message) {
        sp(c).edit()
                .putString(K_LAST_DOWN, message)
                .putLong(K_LAST_DOWN_AT, System.currentTimeMillis())
                .apply();
    }

    private static String stamp(Context c, String kMsg, String kAt) {
        String msg = sp(c).getString(kMsg, "");
        long at = sp(c).getLong(kAt, 0);
        if (at <= 0 || msg.isEmpty()) {
            return msg;
        }
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US);
        return "[" + f.format(new java.util.Date(at)) + "] " + msg;
    }

    // ======================= 多连接（WebDAV） =======================

    private static final String K_CONN_IDS = "conn_ids";
    private static final String K_CURRENT_ID = "current_id";
    private static final String K_MIGRATED = "conn_migrated";

    /** 一条 WebDAV 连接。账本、目录缓存都按 id 隔离。 */
    public static final class Conn {
        public String id = "";
        public String name = "";
        public String url = "";
        public String user = "";
        public String pass = "";
        public String root = "/GalleryDav";
        public boolean insecure = false;

        /** 显示名：有备注用备注，没备注回落到 WebDAV。 */
        public String label() {
            if (name != null && !name.trim().isEmpty()) {
                return name.trim();
            }
            return "WebDAV";
        }

        public boolean configured() {
            return url != null && !url.trim().isEmpty();
        }
    }

    public static synchronized java.util.List<Conn> connections(Context c) {
        ensureMigrated(c);
        java.util.List<Conn> out = new java.util.ArrayList<>();
        for (String id : connIdsRaw(c)) {
            Conn x = readConn(c, id);
            if (x != null) {
                out.add(x);
            }
        }
        if (out.isEmpty()) {
            Conn x = newDefaultConn();
            saveConn(c, x);
            out.add(x);
        }
        return out;
    }

    public static Conn current(Context c) {
        java.util.List<Conn> all = connections(c);
        String cid = sp(c).getString(K_CURRENT_ID, "");
        for (Conn x : all) {
            if (x.id.equals(cid)) {
                return x;
            }
        }
        return all.get(0);
    }

    public static String currentId(Context c) {
        return current(c).id;
    }

    public static void setCurrentId(Context c, String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        sp(c).edit().putString(K_CURRENT_ID, id).apply();
    }

    public static synchronized void saveConn(Context c, Conn conn) {
        if (conn == null || conn.id == null || conn.id.isEmpty()) {
            return;
        }
        String p = "conn." + conn.id + ".";
        sp(c).edit()
                .putString(p + "name", conn.name == null ? "" : conn.name.trim())
                .putString(p + "url", conn.url == null ? "" : conn.url.trim())
                .putString(p + "user", conn.user == null ? "" : conn.user.trim())
                .putString(p + "pass", conn.pass == null ? "" : conn.pass)
                .putString(p + "root", normalizeRoot(conn.root))
                .putBoolean(p + "insecure", conn.insecure)
                .apply();
        java.util.List<String> ids = connIdsRaw(c);
        if (!ids.contains(conn.id)) {
            ids.add(conn.id);
            writeIds(c, ids);
        }
        if (sp(c).getString(K_CURRENT_ID, "").isEmpty()) {
            setCurrentId(c, conn.id);
        }
    }

    public static synchronized void deleteConn(Context c, String id) {
        if (id == null || id.isEmpty()) {
            return;
        }
        java.util.List<String> ids = connIdsRaw(c);
        if (!ids.contains(id)) {
            return;
        }
        ids.remove(id);
        sp(c).edit()
                .remove("conn." + id + ".name")
                .remove("conn." + id + ".url")
                .remove("conn." + id + ".user")
                .remove("conn." + id + ".pass")
                .remove("conn." + id + ".root")
                .remove("conn." + id + ".insecure")
                .apply();
        writeIds(c, ids);
        if (ids.isEmpty()) {
            // 最后一条也允许删：删完补一条空的默认连接，列表不会变成空的
            Conn x = newDefaultConn();
            x.id = newConnId(c);
            saveConn(c, x);
            setCurrentId(c, x.id);
            return;
        }
        if (id.equals(sp(c).getString(K_CURRENT_ID, ""))) {
            setCurrentId(c, ids.get(0));
        }
    }

    /** 新连接的 id：c2、c3… */
    public static synchronized String newConnId(Context c) {
        int max = 1;
        for (String id : connIdsRaw(c)) {
            if (id.length() > 1 && id.startsWith("c")) {
                try {
                    max = Math.max(max, Integer.parseInt(id.substring(1)));
                } catch (Throwable ignored) {
                }
            }
        }
        return "c" + (max + 1);
    }

    /** 每个连接一个账本库；第一个沿用老的 ledger.db（文件名必须完全一致，否则老记录读不到）。 */
    public static String ledgerName(String connId) {
        return connId == null || "c1".equals(connId) ? "ledger.db" : "ledger_" + connId + ".db";
    }

    private static java.util.List<String> connIdsRaw(Context c) {
        String s = sp(c).getString(K_CONN_IDS, "");
        java.util.List<String> out = new java.util.ArrayList<>();
        if (s != null && !s.isEmpty()) {
            for (String id : s.split(",")) {
                if (!id.trim().isEmpty()) {
                    out.add(id.trim());
                }
            }
        }
        return out;
    }

    private static void writeIds(Context c, java.util.List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(id);
        }
        sp(c).edit().putString(K_CONN_IDS, sb.toString()).apply();
    }

    private static Conn readConn(Context c, String id) {
        SharedPreferences p = sp(c);
        String pre = "conn." + id + ".";
        if (!p.contains(pre + "url") && !p.contains(pre + "name")) {
            return null;
        }
        Conn x = new Conn();
        x.id = id;
        x.name = p.getString(pre + "name", "");
        x.url = p.getString(pre + "url", "");
        x.user = p.getString(pre + "user", "");
        x.pass = p.getString(pre + "pass", "");
        x.root = normalizeRoot(p.getString(pre + "root", "/GalleryDav"));
        x.insecure = p.getBoolean(pre + "insecure", false);
        return x;
    }

    /** 首次运行：把老的 url/user/pass/root 迁成一个 id=c1 的连接。 */
    private static void ensureMigrated(Context c) {
        SharedPreferences p = sp(c);
        if (p.getBoolean(K_MIGRATED, false)) {
            return;
        }
        if (!connIdsRaw(c).isEmpty()) {
            p.edit().putBoolean(K_MIGRATED, true).apply();
            return;
        }
        Conn x = new Conn();
        x.id = "c1";
        x.url = p.getString(K_URL, "");
        x.user = p.getString(K_USER, "");
        x.pass = p.getString(K_PASS, "");
        x.root = normalizeRoot(p.getString(K_ROOT, "/GalleryDav"));
        x.insecure = p.getBoolean(K_INSECURE, false);
        x.name = hostLabel(x.url);
        p.edit().putBoolean(K_MIGRATED, true).apply();
        saveConn(c, x);
        setCurrentId(c, "c1");
    }

    private static Conn newDefaultConn() {
        Conn x = new Conn();
        x.id = "c1";
        x.name = "WebDAV";
        return x;
    }

    /** 老配置没有备注时，用域名尾巴当名字，比如 webdav.123pan.cn → 123pan。 */
    private static String hostLabel(String url) {
        try {
            java.net.URL u = new java.net.URL(url == null ? "" : url.trim());
            String h = u.getHost();
            if (h == null || h.isEmpty()) {
                return "WebDAV";
            }
            String[] parts = h.split("\\.");
            if (parts.length >= 2) {
                String s = parts[parts.length - 2];
                if (!s.isEmpty() && !s.matches("[0-9]+")) {
                    return s;
                }
            }
            return "WebDAV";
        } catch (Throwable t) {
            return "WebDAV";
        }
    }

    public static void save(Context c, String url, String user, String pass, String root,
                            boolean wifiOnly, boolean chargeOnly, boolean videos, boolean enabled) {
        // 兼容旧调用：连接信息写到「当前连接」上，其余开关仍是全局
        Conn cur = current(c);
        cur.url = url == null ? "" : url.trim();
        cur.user = user == null ? "" : user;
        cur.pass = pass == null ? "" : pass;
        cur.root = normalizeRoot(root);
        saveConn(c, cur);
        sp(c).edit()
                .putBoolean(K_WIFI_ONLY, wifiOnly)
                .putBoolean(K_CHARGE_ONLY, chargeOnly)
                .putBoolean(K_VIDEOS, videos)
                .putBoolean(K_ENABLED, enabled)
                .apply();
    }
}
