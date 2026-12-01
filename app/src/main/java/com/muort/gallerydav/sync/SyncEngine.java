package com.muort.gallerydav.sync;

import android.content.Context;
import android.text.TextUtils;

import com.muort.gallerydav.Prefs;

import java.io.InputStream;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/** 一次同步运行：扫描 MediaStore -> 比对账本 -> 上传到 WebDAV。 */
public final class SyncEngine {

    /** 单次运行最多排进多少条（相册几万张也能一次排完，真正的量以 MediaStore 返回为准）。 */
    public static final int SCAN_LIMIT = 50000;

    public interface Callback {
        /** done 从 0 开始自增；current 是当前文件名。 */
        void onProgress(int done, int total, String current);

        boolean isCancelled();
    }

    public static final class Result {
        public int total;
        public int uploaded;
        public int skipped;
        public int failed;
        public String message = "";

        @Override
        public String toString() {
            return message;
        }
    }

    private SyncEngine() {
    }

    public static Result run(Context context, Callback cb) {
        Result r = new Result();
        if (!Prefs.configured(context)) {
            r.message = "未配置 WebDAV 地址";
            return r;
        }

        WebDavClient client = new WebDavClient(Prefs.url(context), Prefs.user(context), Prefs.pass(context));
        String root = Prefs.root(context);
        Ledger ledger = new Ledger(context);

        List<MediaScanner.Item> items = MediaScanner.query(context, Prefs.includeVideos(context), SCAN_LIMIT);
        r.total = items.size();
        Diag.log(context, "scan(视频=" + Prefs.includeVideos(context) + ")", MediaScanner.lastDiag());
        if (items.isEmpty()) {
            r.message = "没有可同步的媒体（MediaStore 返回 0 条，诊断见 Download/gdav-debug.txt）";
            return r;
        }

        String lastError = null;
        java.util.Map<Long, Ledger.Entry> snap = ledger.snapshot();
        long now = System.currentTimeMillis();
        int done = 0;
        for (MediaScanner.Item item : items) {
            if (cb != null && cb.isCancelled()) {
                r.message = "已取消";
                break;
            }
            done++;
            String album = albumOf(item);
            String[] ymd = ymd(item.bestTimestamp());
            String remoteDir = root + "/" + album + "/" + ymd[0] + "/" + ymd[1];
            String remotePath = remoteDir + "/" + fileNameOf(item);

            Ledger.Entry old = snap.get(item.id);
            boolean same = old != null
                    && old.state == Ledger.STATE_OK
                    && old.size == item.size
                    && old.mtime == item.dateModified
                    && remotePath.equals(old.remote);
            // 失败过的条目在退避期内直接跳过，不要每次事件都硬怼一遍
            boolean cooling = old != null
                    && old.state == Ledger.STATE_FAILED
                    && old.retryAt > now;
            if (same || cooling) {
                r.skipped++;
                if (cb != null) {
                    cb.onProgress(done, items.size(), item.name);
                }
                continue;
            }

            try {
                if (!client.ensureDirs(remoteDir)) {
                    throw new IllegalStateException("无法创建远端目录 " + remoteDir);
                }
                try (InputStream in = context.getContentResolver().openInputStream(item.uri())) {
                    if (in == null) {
                        throw new IllegalStateException("无法读取本地文件");
                    }
                    client.put(remotePath, in, item.size, item.mime);
                }
                ledger.markOk(item.id, item.size, item.dateModified, remotePath);
                r.uploaded++;
            } catch (Throwable t) {
                r.failed++;
                lastError = shortError(t);
                ledger.markFailed(item.id, item.size, item.dateModified, remotePath, lastError);
            }
            if (cb != null) {
                cb.onProgress(done, items.size(), item.name);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("扫描 ").append(r.total)
                .append(" · 上传 ").append(r.uploaded)
                .append(" · 跳过 ").append(r.skipped)
                .append(" · 失败 ").append(r.failed);
        if (r.failed > 0 && lastError != null) {
            sb.append("（").append(lastError).append("）");
        }
        r.message = sb.toString();
        Diag.log(context, "result", r.message);
        return r;
    }

    /** 只发一次「连通性 + 认证」探针，用于设置页自检。 */
    public static String probe(Context context) {
        try {
            WebDavClient client = new WebDavClient(Prefs.url(context), Prefs.user(context), Prefs.pass(context));
            int code = client.probe();
            if (code == 200 || code == 207) {
                return "连接成功（HTTP " + code + "）";
            }
            if (code == 401) {
                return "认证失败（401），检查用户名/密码";
            }
            if (code == 404) {
                return "路径不存在（404），检查地址是否包含正确的根路径";
            }
            return "服务器返回 HTTP " + code;
        } catch (Throwable t) {
            return "连接失败：" + shortError(t);
        }
    }

    static String albumOf(MediaScanner.Item item) {
        String album = item.bucket;
        if (TextUtils.isEmpty(album) && !TextUtils.isEmpty(item.relativePath)) {
            String[] parts = item.relativePath.split("/");
            album = parts.length > 0 ? parts[parts.length - 1] : "";
        }
        if (TextUtils.isEmpty(album)) {
            album = "Others";
        }
        return sanitize(album);
    }

    static String[] ymd(long seconds) {
        Calendar c = Calendar.getInstance();
        if (seconds > 0) {
            c.setTimeInMillis(seconds * 1000L);
        }
        return new String[]{
                String.valueOf(c.get(Calendar.YEAR)),
                String.format(Locale.US, "%02d", c.get(Calendar.MONTH) + 1)
        };
    }

    static String fileNameOf(MediaScanner.Item item) {
        String name = sanitize(item.name);
        if (name.isEmpty()) {
            name = "media_" + item.id;
        }
        return name;
    }

    /** 去掉远端不允许的字符，避免路径注入与目录错乱。 */
    static String sanitize(String s) {
        if (s == null) {
            return "";
        }
        String out = s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (out.startsWith(".")) {
            out = "_" + out.substring(1);
        }
        if (out.length() > 120) {
            int dot = out.lastIndexOf('.');
            String ext = dot > 0 && out.length() - dot <= 8 ? out.substring(dot) : "";
            out = out.substring(0, 120 - ext.length()) + ext;
        }
        return out;
    }

    static String shortError(Throwable t) {
        String m = t.getClass().getSimpleName() + ": " + t.getMessage();
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}
