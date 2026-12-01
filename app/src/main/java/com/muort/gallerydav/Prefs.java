package com.muort.gallerydav;

import android.content.Context;
import android.content.SharedPreferences;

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
        return sp(c).getString(K_URL, "");
    }

    public static String user(Context c) {
        return sp(c).getString(K_USER, "");
    }

    public static String pass(Context c) {
        return sp(c).getString(K_PASS, "");
    }

    /** 远端根目录，形如 /GalleryDav，末尾不带斜杠。 */
    public static String root(Context c) {
        String r = sp(c).getString(K_ROOT, "/GalleryDav");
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

    public static void save(Context c, String url, String user, String pass, String root,
                            boolean wifiOnly, boolean chargeOnly, boolean videos, boolean enabled) {
        sp(c).edit()
                .putString(K_URL, url.trim())
                .putString(K_USER, user)
                .putString(K_PASS, pass)
                .putString(K_ROOT, root.trim())
                .putBoolean(K_WIFI_ONLY, wifiOnly)
                .putBoolean(K_CHARGE_ONLY, chargeOnly)
                .putBoolean(K_VIDEOS, videos)
                .putBoolean(K_ENABLED, enabled)
                .apply();
    }
}
