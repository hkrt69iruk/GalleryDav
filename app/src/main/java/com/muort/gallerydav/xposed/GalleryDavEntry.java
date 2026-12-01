package com.muort.gallerydav.xposed;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import com.muort.gallerydav.sync.Lg;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 相册 WebDAV 同步 · LSPosed / Vector 现代 API 102 入口。
 *
 * 注入进 com.coloros.gallery3d 后做三件事：
 * 1. 启动 Toast 证明注入成功（仅主进程）；
 * 2. 在相册「设置」页注入「WebDAV 相册同步」入口，点击打开本模块的配置界面；
 * 3. 云同步探针：把 CloudSyncManager.transferFile 的实际入参打到 logcat，
 *    用于验证「方案 A 影子同步」的可行性（只读、不改任何行为）。
 */
public class GalleryDavEntry extends XposedModule {

    public static final String TAG = "GalleryDav";
    public static final String TARGET_PKG = "com.coloros.gallery3d";

    private final AtomicBoolean attachHooked = new AtomicBoolean(false);
    private final AtomicBoolean businessInstalled = new AtomicBoolean(false);
    private volatile ClassLoader appLoader;
    private volatile int hookCount;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        // no-op
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!TARGET_PKG.equals(param.getPackageName())) {
            return;
        }
        hookApplicationAttach();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!TARGET_PKG.equals(param.getPackageName())) {
            return;
        }
        ClassLoader loader = param.getClassLoader();
        if (loader != null) {
            appLoader = loader;
        }
        installBusinessHooks(loader, null);
    }

    // ======================= Application.attach 兜底 + Toast 证明 =======================

    private void hookApplicationAttach() {
        if (!attachHooked.compareAndSet(false, true)) {
            return;
        }
        Method attach = findAttachMethod();
        if (attach == null) {
            Lg.e(TAG, "找不到 Application.attach(Context)");
            return;
        }
        try {
            attach.setAccessible(true);
            hook(attach)
                    .setId("gd_application_attach")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object arg = chain.getArg(0);
                            if (arg instanceof Context) {
                                Context ctx = (Context) arg;
                                onApplicationReady(ctx);
                            }
                        } catch (Throwable t) {
                            Lg.e(TAG, "attach 回调异常", t);
                        }
                        return result;
                    });
        } catch (Throwable t) {
            Lg.e(TAG, "挂钩 Application.attach 失败", t);
            attachHooked.set(false);
        }
    }

    private Method findAttachMethod() {
        for (Method m : Application.class.getDeclaredMethods()) {
            if (!"attach".equals(m.getName()) || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length > 0 && Context.class.isAssignableFrom(p[0])) {
                return m;
            }
        }
        // 老一点的实现挂在 ContextWrapper 上
        try {
            return ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void onApplicationReady(Context ctx) {
        if (ctx == null) {
            return;
        }
        if (ctx.getClassLoader() != null) {
            appLoader = ctx.getClassLoader();
        }
        boolean mainProcess = isMainProcess();
        Lg.i(TAG, "Application ready, mainProcess=" + mainProcess);
        installBusinessHooks(ctx.getClassLoader(), ctx);
        if (mainProcess) {
            try {
                com.muort.gallerydav.sync.SyncDaemon.start(ctx);
            } catch (Throwable t) {
                Lg.e(TAG, "启动同步守护线程失败", t);
            }
        }
    }

    private boolean isMainProcess() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentProcessName");
            Object name = m.invoke(null);
            return name == null || TARGET_PKG.equals(name);
        } catch (Throwable t) {
            return true;
        }
    }

    // ======================= 业务 hook =======================

    private void installBusinessHooks(ClassLoader loader, Context ctx) {
        if (loader == null) {
            return;
        }
        if (!businessInstalled.compareAndSet(false, true)) {
            return;
        }
        try {
            hookCount += SettingsInjector.install(this, loader);
        } catch (Throwable t) {
            Lg.e(TAG, "设置页注入失败", t);
        }
        try {
            hookCount += CloudSyncProbe.install(this, loader);
        } catch (Throwable t) {
            Lg.e(TAG, "云同步探针挂载失败", t);
        }
        Lg.i(TAG, "已安装 hook 数: " + hookCount);
    }

    public int currentHookCount() {
        return hookCount;
    }
}
