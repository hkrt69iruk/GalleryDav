package com.muort.gallerydav.sync;

import com.muort.gallerydav.BuildConfig;

/**
 * 日志闸门。
 *
 * 正式发布版（VERBOSE_LOGS=false）所有 logcat 输出和 gdav-debug.txt 全部关掉：
 * 相册进程的 logcat 里不该有毒模块自己的噪音。
 *
 * 需要抓现场时重新打一个测试包即可：
 *   gradlew :app:assembleRelease -PverboseLogs=true
 * 签名与正式包一致，可以直接覆盖安装。
 *
 * BuildConfig.VERBOSE_LOGS 是 static final 常量，R8 会把整个分支连同字符串拼接一起删掉，
 * 所以发布版里连日志参数都不会被求值。
 */
public final class Lg {

    private Lg() {
    }

    public static boolean on() {
        return BuildConfig.VERBOSE_LOGS;
    }

    public static void i(String tag, String msg) {
        if (BuildConfig.VERBOSE_LOGS) {
            android.util.Log.i(tag, msg);
        }
    }

    public static void w(String tag, String msg) {
        if (BuildConfig.VERBOSE_LOGS) {
            android.util.Log.w(tag, msg);
        }
    }

    public static void e(String tag, String msg) {
        if (BuildConfig.VERBOSE_LOGS) {
            android.util.Log.e(tag, msg);
        }
    }

    public static void e(String tag, String msg, Throwable t) {
        if (BuildConfig.VERBOSE_LOGS) {
            android.util.Log.e(tag, msg, t);
        }
    }
}
