package com.muort.gallerydav.sync;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

/**
 * 从 MediaStore 里按「最近修改」倒序流式取待同步的图片 / 视频。
 *
 * 1.5.1 起不再有「一次只扫 N 条」的上限：游标从头走到尾，逐条交给调用方处理，
 * 内存里不会攒下整个相册的列表。{@link Scan#complete} 表示游标是否真的走到了底，
 * 同步模式只在这个标志为 true 时才敢删远端（没走完不等于「本地已删除」）。
 *
 * 相册在部分 ColorOS 版本上对 MediaStore 的可见性不完全一样（个别机型/权限状态会让
 * 某些列或某些 volume 直接抛异常），所以这里做了「多路尝试」：
 * 先按 media_type 过滤查 files 表，再退化成不带筛选、再退化成按类型分别查 images / video。
 * 第一个拿到数据的路径胜出，全过程写进诊断日志，出现「0 条」时能直接看到原因。
 */
public final class MediaScanner {

    public static final class Item {
        public final long id;
        public final String name;
        public final long size;
        /** 秒 */
        public final long dateModified;
        /** 秒，可能为 0 */
        public final long dateTaken;
        public final String bucket;
        public final String relativePath;
        public final String mime;

        Item(long id, String name, long size, long dateModified, long dateTaken,
             String bucket, String relativePath, String mime) {
            this.id = id;
            this.name = name;
            this.size = size;
            this.dateModified = dateModified;
            this.dateTaken = dateTaken;
            this.bucket = bucket;
            this.relativePath = relativePath;
            this.mime = mime;
        }

        public Uri uri() {
            return Uri.withAppendedPath(MediaStore.Files.getContentUri("external"), String.valueOf(id));
        }

        /** 用于取「拍摄时间」的稳定时间戳（秒）。 */
        public long bestTimestamp() {
            return dateTaken > 0 ? dateTaken : dateModified;
        }
    }

    /** 每条媒体的消费者；返回 false 表示中止本轮（用户取消）。 */
    public interface Sink {
        boolean onItem(Item item);
    }

    /** 一轮扫描的概况。 */
    public static final class Scan {
        /** 实际交出去多少条 */
        public int count;
        /** 游标是否完整走到尾（中途异常或取消则为 false） */
        public boolean complete;
        /** 是否被调用方中止 */
        public boolean cancelled;
    }

    private static final StringBuilder DIAG = new StringBuilder();

    private MediaScanner() {
    }

    /** 上一次扫描做了什么（多路尝试的结果、异常、列索引）。 */
    public static String lastDiag() {
        synchronized (DIAG) {
            return DIAG.toString();
        }
    }

    private static void diag(String s) {
        synchronized (DIAG) {
            DIAG.append(s).append('\n');
        }
    }

    /**
     * 遍历相册里的全部图片 / 视频，逐条回调 sink。不设条数上限。
     *
     * @return 概况（条数、是否完整遍历、是否被取消）
     */
    public static Scan stream(Context context, boolean includeVideos, Sink sink) {
        synchronized (DIAG) {
            DIAG.setLength(0);
        }
        diag("sdk=" + Build.VERSION.SDK_INT
                + " pkg=" + context.getPackageName()
                + " uid=" + android.os.Process.myUid()
                + " allFiles=" + allFiles(context)
                + " readImages=" + granted(context, "android.permission.READ_MEDIA_IMAGES")
                + " readVideo=" + granted(context, "android.permission.READ_MEDIA_VIDEO")
                + " readExt=" + granted(context, Manifest.permission.READ_EXTERNAL_STORAGE));

        Scan sc = new Scan();
        Uri files = MediaStore.Files.getContentUri("external");
        String sort = MediaStore.MediaColumns.DATE_MODIFIED + " DESC";

        String sel = "media_type IN (" + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
                + (includeVideos ? "," + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO : "")
                + ")";

        // 只保留 media_type 这一个条件：ColorOS 的 MediaProvider 会校验 selection，
        // 多写 "AND size > 0" 会直接抛 IllegalArgumentException: Invalid token size。
        // size / 回收站状态的过滤放到 Java 侧做。
        if (walk(sc, "files+type", context, files, sel, sort, includeVideos, sink)) {
            return sc;
        }
        if (walk(sc, "files+all", context, files, null, sort, includeVideos, sink)) {
            return sc;
        }

        // 分表兜底：images 与 video 都要跑完（不能有一个命中就 return，否则漏掉视频）。
        int before = sc.count;
        walk(sc, "images", context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                null, sort, false, sink);
        if (includeVideos) {
            walk(sc, "video", context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    null, sort, true, sink);
        }
        if (sc.count > before) {
            return sc;
        }

        walk(sc, "files+nosort", context, files, null, null, includeVideos, sink);
        return sc;
    }

    private static boolean allFiles(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return Environment.isExternalStorageManager();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean granted(Context c, String perm) {
        try {
            return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 走一条查询路径，把每一行都交给 sink。
     *
     * projection 故意传 null（要全部列），列索引按名字取，某个列不存在时只影响那一项，
     * 不会让整次查询失败。
     *
     * @return 这一路是否交出了至少一条
     */
    private static boolean walk(Scan sc, String tag, Context ctx, Uri uri, String selection,
                                String sortOrder, boolean withVideo, Sink sink) {
        ContentResolver cr = ctx.getContentResolver();
        Cursor cur = null;
        int rows = 0;
        int emitted = 0;
        boolean any = false;
        sc.complete = false;
        try {
            cur = cr.query(uri, null, selection, null, sortOrder);
            if (cur == null) {
                diag(tag + ": cursor=null");
                return false;
            }
            int iId = cur.getColumnIndex("_id");
            int iName = cur.getColumnIndex("_display_name");
            int iSize = cur.getColumnIndex("_size");
            int iMod = cur.getColumnIndex("date_modified");
            int iTaken = cur.getColumnIndex("datetaken");
            int iBucket = cur.getColumnIndex("bucket_display_name");
            int iRel = cur.getColumnIndex("relative_path");
            int iMime = cur.getColumnIndex("mime_type");
            int iType = cur.getColumnIndex("media_type");
            int iTrash = cur.getColumnIndex("is_trashed");
            diag(tag + ": cols id=" + iId + " name=" + iName + " size=" + iSize
                    + " mod=" + iMod + " taken=" + iTaken + " bucket=" + iBucket
                    + " rel=" + iRel + " mime=" + iMime + " type=" + iType + " trash=" + iTrash);

            while (cur.moveToNext()) {
                rows++;
                if (iType >= 0) {
                    int t = cur.getInt(iType);
                    if (t != MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
                            && !(withVideo && t == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)) {
                        continue;
                    }
                }
                if (iTrash >= 0 && cur.getInt(iTrash) != 0) {
                    continue;
                }
                long id = iId >= 0 ? cur.getLong(iId) : -1;
                String name = iName >= 0 ? cur.getString(iName) : null;
                long size = iSize >= 0 ? cur.getLong(iSize) : -1;
                if (id <= 0 || name == null || name.isEmpty() || size <= 0) {
                    continue;
                }
                Item item = new Item(
                        id, name, size,
                        iMod >= 0 ? cur.getLong(iMod) : 0,
                        iTaken >= 0 ? cur.getLong(iTaken) : 0,
                        iBucket >= 0 ? cur.getString(iBucket) : null,
                        iRel >= 0 ? cur.getString(iRel) : null,
                        iMime >= 0 ? cur.getString(iMime) : null);
                sc.count++;
                emitted++;
                any = true;
                if (!sink.onItem(item)) {
                    sc.cancelled = true;
                    sc.complete = false;
                    break;
                }
            }
            // 没被取消、也没抛异常 = 这一路确实读到了最后一行
            if (!sc.cancelled) {
                sc.complete = true;
            }
            diag(tag + ": rows=" + rows + " emitted=" + emitted);
        } catch (Throwable t) {
            sc.complete = false;
            diag(tag + ": ERR " + t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (cur != null) {
                try {
                    cur.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return any;
    }
}
