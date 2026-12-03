package com.muort.gallerydav.sync;

import android.content.ContentUris;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.text.TextUtils;

import com.muort.gallerydav.Prefs;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 云端 → 本地：把 WebDAV 上「相册里还没有的」图片 / 视频拉回相册。
 *
 * 1.6.0 新增。规则：
 * - 只处理图片 / 视频扩展名，其它文件（文档、压缩包等）忽略；
 * - 远端路径落在「远端根目录」之外的一律忽略；
 * - 已经下载过（down 表里 size+mtime 一致）→ 跳过，不会重复拉；
 * - 由本模块上传上去的文件（files 表里 remote 相同）→ 跳过，避免自己跟自己同步；
 * - 落地目录 `Pictures/GalleryDav/...`（沿用远端的 相册/年/月 结构），
 *   写完后用 MediaScannerConnection 让相册立刻看到；
 * - 下载下来的文件在 files 账本里标成 `down:` 前缀，上传引擎会跳过，
 *   否则它会被当成新照片再传回云端形成副本。
 */
public final class SyncDown {

    /** 单轮最多下载多少个，剩下的下一轮继续（首轮可能是整库，避免一次跑太久）。 */
    private static final int BUDGET = 500;

    /** 本地落地根目录（相对 Pictures）。 */
    static final String SUBDIR = "GalleryDav";

    public static final class Result {
        public int remoteFiles;
        public int downloaded;
        public int skipped;
        public int failed;
        public String lastError;
        public boolean listed;
    }

    private SyncDown() {
    }

    public static Result run(Context ctx, SyncEngine.Callback cb, Ledger ledger) {
        Result r = new Result();
        Prefs.Conn conn = Prefs.current(ctx);
        WebDavClient client = new WebDavClient(ctx, conn.url, conn.user, conn.pass,
                conn.insecure);
        String root = Prefs.root(ctx);

        java.util.List<WebDavClient.Entry> all;
        try {
            all = client.listTree(root);
            r.listed = true;
        } catch (Throwable t) {
            r.lastError = SyncEngine.shortError(t);
            Diag.log(ctx, "down-list-err", String.valueOf(t));
            return r;
        }

        java.util.Set<String> uploaded = new java.util.HashSet<>();
        for (Ledger.Entry e : ledger.snapshot().values()) {
            if (e.state == Ledger.STATE_OK && e.remote != null
                    && !e.remote.startsWith(Ledger.DOWN_PREFIX)) {
                uploaded.add(e.remote);
            }
        }

        String rootPrefix = root.endsWith("/")
                ? root.substring(0, root.length() - 1) : root;
        int total = all.size();
        int done = 0;
        for (WebDavClient.Entry e : all) {
            done++;
            if (cb != null && cb.isCancelled()) {
                break;
            }
            if (e.dir || e.size <= 0) {
                continue;
            }
            String rel = e.path;
            if (!rootPrefix.isEmpty() && rel.startsWith(rootPrefix)) {
                rel = rel.substring(rootPrefix.length());
            }
            if (!rel.startsWith("/") || rel.length() <= 1) {
                continue;   // 不在远端根目录下
            }
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            if (name.isEmpty() || name.startsWith(".")) {
                continue;
            }
            String mime = mimeOf(name);
            if (mime == null) {
                continue;   // 不是图片 / 视频，忽略
            }
            r.remoteFiles++;
            if (uploaded.contains(e.path)) {
                r.skipped++;    // 是我们自己传上去的
                continue;
            }
            if (ledger.downSeen(e.path, e.size, e.mtime)) {
                r.skipped++;
                continue;
            }
            if (r.downloaded >= BUDGET) {
                continue;
            }
            try {
                downloadOne(ctx, client, ledger, e, rel, mime);
                r.downloaded++;
            } catch (Throwable t) {
                r.failed++;
                r.lastError = SyncEngine.shortError(t);
                Diag.log(ctx, "down-err", e.path + " → " + t);
            }
            if (cb != null) {
                cb.onProgress(done, total, name);
            }
        }
        Diag.log(ctx, "down-result", "远端文件 " + r.remoteFiles
                + " · 下载 " + r.downloaded + " · 跳过 " + r.skipped + " · 失败 " + r.failed);
        return r;
    }

    private static void downloadOne(Context ctx, WebDavClient client, Ledger ledger,
                                    WebDavClient.Entry e, String rel, String mime)
            throws Exception {
        File root = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES), SUBDIR);
        String dirPart = rel.substring(0, rel.lastIndexOf('/'));
        File dir = new File(root, sanitizePath(dirPart));
        if (!dir.exists() && !dir.mkdirs()) {
            throw new java.io.IOException("无法创建目录 " + dir);
        }
        String name = sanitizeSegment(rel.substring(rel.lastIndexOf('/') + 1));
        File target = new File(dir, name);

        // 同名同大小已存在：只补记录，不重复下载
        if (target.exists() && target.length() == e.size) {
            ledger.putDown(e.path, e.size, e.mtime, target.getAbsolutePath());
            return;
        }
        if (target.exists()) {
            target = uniqueFile(dir, name);
        }

        File tmp = new File(dir, "." + target.getName() + ".gdav-part");
        long written;
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(tmp), 64 * 1024)) {
            written = client.download(e.path, os);
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw t;
        }
        if (e.size > 0 && written != e.size) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("长度不一致：" + written + "/" + e.size);
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("无法写入 " + target);
        }

        final String path = target.getAbsolutePath();
        final long len = target.length();
        final long mtime = e.mtime;
        final String remote = e.path;
        ledger.putDown(remote, len, mtime, path);
        try {
            MediaScannerConnection.scanFile(ctx, new String[]{path}, new String[]{mime},
                    (scannedPath, uri) -> {
                        if (uri == null) {
                            return;
                        }
                        try {
                            long id = ContentUris.parseId(uri);
                            if (id > 0) {
                                ledger.markOwned(id, len, mtime, remote);
                            }
                        } catch (Throwable ignored) {
                        }
                    });
        } catch (Throwable t) {
            Diag.log(ctx, "down-scan-err", path + " → " + t);
        }
    }

    private static File uniqueFile(File dir, String name) {
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 2; i < 1000; i++) {
            File f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) {
                return f;
            }
        }
        return new File(dir, base + " (" + System.currentTimeMillis() + ")" + ext);
    }

    private static String sanitizePath(String relDir) {
        String[] segs = relDir.split("/");
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (s.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(sanitizeSegment(s));
        }
        return sb.toString();
    }

    private static String sanitizeSegment(String s) {
        String out = SyncEngine.sanitize(s);
        return out.isEmpty() ? "_" : out;
    }

    /** 按扩展名判断媒体类型；不是图片/视频返回 null。 */
    static String mimeOf(String name) {
        String lower = name.toLowerCase(Locale.US);
        int dot = lower.lastIndexOf('.');
        if (dot < 0) {
            return null;
        }
        String ext = lower.substring(dot + 1);
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "heic":
            case "heif":
                return "image/heic";
            case "gif":
                return "image/gif";
            case "bmp":
                return "image/bmp";
            case "dng":
                return "image/x-adobe-dng";
            case "avif":
                return "image/avif";
            case "mp4":
                return "video/mp4";
            case "m4v":
                return "video/x-m4v";
            case "mov":
                return "video/quicktime";
            case "3gp":
                return "video/3gpp";
            case "mkv":
                return "video/x-matroska";
            case "webm":
                return "video/webm";
            case "avi":
                return "video/x-msvideo";
            default:
                return null;
        }
    }

    static boolean isVideo(String mime) {
        return mime != null && mime.startsWith("video/");
    }
}
