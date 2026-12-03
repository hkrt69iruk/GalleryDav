package com.muort.gallerydav.sync;

import android.content.Context;
import android.text.TextUtils;

import com.muort.gallerydav.Prefs;

import java.io.IOException;
import java.io.InputStream;
import java.util.Calendar;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 一次同步运行：扫描 MediaStore -> 比对账本 -> 上传到 WebDAV。 */
public final class SyncEngine {

    /** 同步模式下一轮最多删多少个远端文件，剩下的下一轮继续。 */
    private static final int DELETE_BUDGET = 500;

    public interface Callback {
        /**
         * done 从 0 开始自增；current 是当前文件名。
         * total 为 0 表示总数未知（1.5.1 起是流式扫描，不再预先知道总数）。
         */
        void onProgress(int done, int total, String current);

        boolean isCancelled();
    }

    public static final class Result {
        public int total;
        public int uploaded;
        public int skipped;
        public int filtered;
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

        // 只认「当前连接」：切换后本轮读到的就是新连接，不会混用两条线路
        Prefs.Conn conn = Prefs.current(context);
        if (!conn.configured()) {
            r.message = "未配置 WebDAV 地址";
            return r;
        }
        final WebDavClient client = new WebDavClient(context, conn.url, conn.user, conn.pass,
                conn.insecure);
        final Ledger ledger = new Ledger(context, Prefs.ledgerName(conn.id));

        Set<String> backupAlbums = Prefs.backupAlbumKeys(context);
        final Run st = new Run(context, client, Prefs.root(context), ledger, cb, r, backupAlbums);
        st.snap = ledger.snapshot();
        st.now = System.currentTimeMillis();

        MediaScanner.Scan scan = MediaScanner.stream(context, Prefs.includeVideos(context), st);
        r.total = scan.count;
        Diag.log(context, "scan(视频=" + Prefs.includeVideos(context) + ")", MediaScanner.lastDiag());
        if (r.total == 0) {
            r.message = "没有可同步的媒体（MediaStore 返回 0 条）";
            return r;
        }

        // ---- 同步模式：本地删掉的，云端一起删（直删） ----
        // 只有「游标真的走到尾」才敢删：没走完 / 被取消时，"没扫到"不代表"已删除"。
        int remoteDeleted = 0;
        int delFailed = 0;
        String deleteSkipped = null;
        boolean syncMode = Prefs.syncMode(context);
        if (syncMode) {
            if (backupAlbums != null || Prefs.hasBackupAlbumFilter(context)) {
                deleteSkipped = "启用了相册筛选";
            } else if (!scan.complete || scan.cancelled) {
                deleteSkipped = "扫描未完成";
            } else {
                java.util.Map<Long, Ledger.Entry> after = ledger.snapshot();
                for (java.util.Map.Entry<Long, Ledger.Entry> e : after.entrySet()) {
                    Ledger.Entry le = e.getValue();
                    if (le.state != Ledger.STATE_OK || le.remote == null || le.remote.isEmpty()) {
                        continue;
                    }
                    if (st.alive.contains(e.getKey())) {
                        continue;
                    }
                    if (remoteDeleted >= DELETE_BUDGET) {
                        break;
                    }
                    if (Prefs.hasBackupAlbumFilter(context)) {
                        deleteSkipped = "启用了相册筛选";
                        break;
                    }
                    // 下载回来的条目 remote 带 down: 前缀，真正要删的是前缀后面那段
                    boolean owned = le.remote.startsWith(Ledger.DOWN_PREFIX);
                    String remote = owned
                            ? le.remote.substring(Ledger.DOWN_PREFIX.length()) : le.remote;
                    try {
                        client.delete(remote);
                        ledger.remove(e.getKey());
                        if (owned) {
                            ledger.removeDown(remote);
                        }
                        remoteDeleted++;
                    } catch (Throwable t) {
                        delFailed++;
                        Diag.log(context, "del-remote-err", remote + " → " + shortError(t));
                    }
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        if (scan.cancelled) {
            sb.append("已取消 · ");
        }
        sb.append("扫描 ").append(r.total)
                .append(" · 上传 ").append(r.uploaded)
                .append(" · 跳过 ").append(r.skipped)
                .append(" · 失败 ").append(r.failed);
        if (backupAlbums != null) {
            sb.append(" · 相册筛选跳过 ").append(r.filtered);
        }
        if (syncMode) {
            if (deleteSkipped != null) {
                sb.append(" · 删远端已暂停（").append(deleteSkipped).append('）');
            }
            if (deleteSkipped == null || remoteDeleted > 0 || delFailed > 0) {
                sb.append(" · 删远端 ").append(remoteDeleted);
                if (delFailed > 0) {
                    sb.append("（失败 ").append(delFailed).append("）");
                }
            }
        }
        if (r.failed > 0 && st.lastError != null) {
            sb.append("（").append(st.lastError).append("）");
        }
        r.message = sb.toString();
        Diag.log(context, "result", r.message);
        return r;
    }

    /** 承载一次运行的中间状态，同时也是扫描回调：边扫边传，不把整个相册攒进内存。 */
    private static final class Run implements MediaScanner.Sink {
        final Context ctx;
        final WebDavClient client;
        final String root;
        final Ledger ledger;
        final Callback cb;
        final Result r;
        final Set<String> backupAlbums;
        final java.util.Set<Long> alive = new java.util.HashSet<>();

        java.util.Map<Long, Ledger.Entry> snap = java.util.Collections.emptyMap();
        long now;
        int done;
        String lastError;

        Run(Context ctx, WebDavClient client, String root, Ledger ledger, Callback cb, Result r,
            Set<String> backupAlbums) {
            this.ctx = ctx;
            this.client = client;
            this.root = root;
            this.ledger = ledger;
            this.cb = cb;
            this.r = r;
            this.backupAlbums = backupAlbums;
        }

        @Override
        public boolean onItem(MediaScanner.Item item) {
            if (cb != null && cb.isCancelled()) {
                return false;
            }
            done++;
            alive.add(item.id);
            if (backupAlbums != null && !backupAlbums.contains(backupAlbumKey(item))) {
                r.filtered++;
                return true;
            }

            String album = albumOf(item);
            String[] ymd = ymd(item.bestTimestamp());
            String remoteDir = root + "/" + album + "/" + ymd[0] + "/" + ymd[1];
            String remotePath = remoteDir + "/" + fileNameOf(item);

            Ledger.Entry old = snap.get(item.id);
            // 下载回来的文件：账本里带 down: 前缀，或就躺在下载落地目录里 → 不再往云端传
            if (Ledger.isOwned(old) || underDownloadDir(item.relativePath)) {
                r.skipped++;
                progress(item);
                return true;
            }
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
                progress(item);
                return true;
            }

            try {
                if (!client.ensureDirs(remoteDir)) {
                    throw new IllegalStateException("无法创建远端目录 " + remoteDir);
                }
                final android.net.Uri uri = item.uri();
                final long size = item.size;
                final String mime = item.mime;
                client.put(remotePath, new WebDavClient.Body() {
                    @Override
                    public InputStream open() throws IOException {
                        InputStream in = ctx.getContentResolver().openInputStream(uri);
                        if (in == null) {
                            throw new IOException("无法读取本地文件");
                        }
                        return in;
                    }

                    @Override
                    public long length() {
                        return size;
                    }

                    @Override
                    public String mime() {
                        return mime;
                    }
                });
                ledger.markOk(item.id, item.size, item.dateModified, remotePath);
                r.uploaded++;
            } catch (Throwable t) {
                r.failed++;
                lastError = shortError(t);
                ledger.markFailed(item.id, item.size, item.dateModified, remotePath, lastError);
            }
            progress(item);
            return true;
        }

        private void progress(MediaScanner.Item item) {
            if (cb != null) {
                cb.onProgress(done, 0, item.name);
            }
        }
    }

    /** 设置页可选择相册，即使当前关闭了视频上传。键用于筛选，值用于展示。 */
    public static Map<String, String> listBackupAlbums(Context context) {
        Map<String, String> albums = new TreeMap<>();
        MediaScanner.stream(context, true, item -> {
            if (!underDownloadDir(item.relativePath)) {
                String key = backupAlbumKey(item);
                albums.putIfAbsent(key, key.startsWith("path:") ? key.substring(5) : albumOf(item));
            }
            return true;
        });
        return albums;
    }

    static String backupAlbumKey(MediaScanner.Item item) {
        String path = backupAlbumPath(item.relativePath);
        if (!path.isEmpty()) {
            return "path:" + path;
        }
        return "bucket:" + (TextUtils.isEmpty(item.bucket) ? "" : item.bucket);
    }

    private static String backupAlbumPath(String path) {
        if (path == null) {
            return "";
        }
        int start = 0;
        int end = path.length();
        while (start < end && path.charAt(start) == '/') {
            start++;
        }
        while (end > start && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(start, end);
    }

    /** 下载落地目录（Pictures/GalleryDav）里的文件不参与上传，防止自己跟自己同步。 */
    static boolean underDownloadDir(String relativePath) {
        if (relativePath == null) {
            return false;
        }
        return relativePath.toLowerCase(Locale.US)
                .startsWith("pictures/gallerydav");
    }

    /** 只发一次「连通性 + 认证」探针，用于设置页自检。 */
    public static String probe(Context context) {
        try {
            WebDavClient client = new WebDavClient(context, Prefs.url(context),
                    Prefs.user(context), Prefs.pass(context), Prefs.insecureTls(context));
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
