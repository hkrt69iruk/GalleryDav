package com.muort.gallerydav.xposed;

import com.muort.gallerydav.sync.Lg;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 云同步探针（方案 A 的可行性验证）。
 *
 * 只读、只打日志，不改变任何原有行为：把 CloudSyncManager.transferFile(...) 的
 * 实参（CloudIOFile 的路径 / MD5 / 大小 / module / 是否缩略图）打到 logcat，
 * 用来确认「能否蹭相册自己的上传事件」。
 *
 * 抓日志：adb logcat -s GalleryDav
 */
final class CloudSyncProbe {

    private static final String MGR = "com.heytap.cloudkit.libsync.ext.CloudSyncManager";
    private static final String FILE_CLS = "com.heytap.cloudkit.libsync.service.CloudIOFile";
    private static final String TYPE_CLS = "com.heytap.cloudkit.libsync.service.CloudIOType";
    private static final int MAX_LOG = 400;

    private static final AtomicInteger COUNT = new AtomicInteger();
    private static volatile Class<?> fileCls;
    private static volatile boolean typeDumped;

    private CloudSyncProbe() {
    }

    static int install(XposedModule module, ClassLoader cl) {
        Class<?> mgr;
        try {
            mgr = Class.forName(MGR, false, cl);
        } catch (Throwable t) {
            Lg.w(GalleryDavEntry.TAG, "未找到 CloudSyncManager，方案 A 探针跳过");
            return 0;
        }
        try {
            fileCls = Class.forName(FILE_CLS, false, cl);
        } catch (Throwable ignored) {
            fileCls = null;
        }

        int n = 0;
        for (Method m : mgr.getDeclaredMethods()) {
            if (!"transferFile".equals(m.getName())) {
                continue;
            }
            try {
                m.setAccessible(true);
                module.hook(m)
                        .setId("gd_cloud_transfer_" + m.getParameterCount())
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                logCall(chain);
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        });
                n++;
                Lg.i(GalleryDavEntry.TAG, "云同步探针已挂: " + m);
            } catch (Throwable t) {
                Lg.e(GalleryDavEntry.TAG, "云同步探针挂载失败: " + m, t);
            }
        }
        return n;
    }

    private static void logCall(XposedInterface.Chain chain) {
        int seq = COUNT.incrementAndGet();
        if (seq > MAX_LOG) {
            return;
        }
        dumpTypeConstants();

        StringBuilder sb = new StringBuilder("transferFile#").append(seq).append(' ');
        Executable ex = chain.getExecutable();
        int pc = ex == null ? 0 : ex.getParameterCount();
        for (int i = 0; i < pc; i++) {
            Object arg = chain.getArg(i);
            if (arg == null) {
                sb.append("arg").append(i).append("=null ");
                continue;
            }
            Class<?> c = fileCls;
            if (c != null && c.isInstance(arg)) {
                appendFile(sb, arg);
            } else {
                sb.append("arg").append(i).append('=').append(brief(arg)).append(' ');
            }
        }
        Lg.i(GalleryDavEntry.TAG, sb.toString());
    }

    private static void appendFile(StringBuilder sb, Object file) {
        sb.append("type=").append(call(file, "getType"));
        sb.append(" thumb=").append(call(file, "isThumbnail"));
        sb.append(" size=").append(call(file, "getFileSize"));
        sb.append(" md5=").append(call(file, "getMd5"));
        sb.append(" module=").append(call(file, "getModule"));
        sb.append(" zone=").append(call(file, "getZone"));
        sb.append(" path=").append(call(file, "getFilePath"));
        sb.append(" uri=").append(call(file, "getFileUri"));
    }

    private static Object call(Object target, String method) {
        try {
            Method m = target.getClass().getMethod(method);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return "-";
        }
    }

    /** 把 CloudIOType 的静态常量名与值打一次，用于把 type 数字翻译成 upload/download。 */
    private static void dumpTypeConstants() {
        if (typeDumped) {
            return;
        }
        typeDumped = true;
        try {
            Class<?> t = fileCls == null
                    ? null
                    : fileCls.getClassLoader().loadClass(TYPE_CLS);
            if (t == null) {
                return;
            }
            StringBuilder sb = new StringBuilder("CloudIOType 常量: ");
            for (Field f : t.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    sb.append(f.getName()).append('=');
                    Object inner = call(v, "getType");
                    sb.append("-".equals(inner) ? String.valueOf(v) : inner).append(' ');
                } catch (Throwable ignored) {
                }
            }
            Lg.i(GalleryDavEntry.TAG, sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static String brief(Object o) {
        String s;
        try {
            s = String.valueOf(o);
        } catch (Throwable t) {
            s = o.getClass().getName();
        }
        return s.length() > 80 ? s.substring(0, 80) + "…" : s;
    }
}
