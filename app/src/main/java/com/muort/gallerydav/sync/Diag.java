package com.muort.gallerydav.sync;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 诊断日志：同时写 logcat 和 /sdcard/Download/gdav-debug.txt。
 *
 * 相册进程有 MANAGE_EXTERNAL_STORAGE，所以能直接落盘到公共目录，
 * 出问题时不用 adb 也能把现场捞出来看。
 *
 * 只在测试包（-PverboseLogs=true）里生效；正式发布版整个方法直接返回，
 * 既不写文件也不进 logcat。
 */
public final class Diag {

    private static final String TAG = "GalleryDavDiag";
    private static final long MAX_BYTES = 256 * 1024;

    private static final String[] PATHS = {
            "/storage/emulated/0/Download/gdav-debug.txt",
            "/sdcard/gdav-debug.txt"
    };

    private Diag() {
    }

    public static void log(Context c, String tag, String text) {
        if (!Lg.on()) {
            return;
        }
        String line = "[" + new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date())
                + "] " + tag + "\n" + (text == null ? "" : text) + "\n";
        Lg.i(TAG, tag + " " + text);
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        for (String p : PATHS) {
            if (write(new File(p), bytes)) {
                return;
            }
        }
        try {
            File dir = c == null ? null : c.getExternalFilesDir(null);
            if (dir != null) {
                write(new File(dir, "gdav-debug.txt"), bytes);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean write(File f, byte[] bytes) {
        FileOutputStream os = null;
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            boolean append = f.exists() && f.length() + bytes.length < MAX_BYTES;
            os = new FileOutputStream(f, append);
            os.write(bytes);
            os.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
