package com.muort.gallerydav.sync;

import android.content.Context;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import com.muort.gallerydav.Prefs;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 跑在相册进程里的同步调度器（事件驱动 + 兜底对账）。
 *
 * 三条来源：
 * 1. 事件：注册 MediaStore 的 ContentObserver，相册里有新增/修改就 5 秒防抖后同步一次；
 * 2. 兜底：进程启动 5 秒后跑一次，之后每小时一次全量对账，补进度丢失期间漏掉的文件；
 * 3. 手动：设置页「立即同步」，无视开关与间隔，只要求已配置地址。
 *
 * 注意 Context：这个类是在 Application.attach 阶段被拉起来的，
 * 那时 getApplicationContext() 还是 null（Application 尚未绑定），
 * 所以这里只保存传进来的 base Context，用到的时候再惰性取 Application。
 */
public final class SyncDaemon {

    /** 进程起来后多久做第一次兜底对账。开机自启时网络往往还没通，留出余量。 */
    private static final long FIRST_DELAY_MS = 20_000L;
    /** 下载列目录失败后的重试间隔：开机瞬间 DNS / 路由没起来，先别急着记失败。 */
    private static final long[] DOWN_RETRY_MS = {10_000L, 30_000L, 60_000L};
    /** 网络未就绪时最多等多久；超时就硬跑，避免个别网络永远拿不到 VALIDATED 导致完全停摆。 */
    private static final long NET_WAIT_MAX_MS = 60_000L;
    /** 兜底对账周期。 */
    private static final long FALLBACK_MS = 60 * 60 * 1000L;
    /** 开了「下载云端新增」时的兜底周期：WebDAV 没有推送，只能主动轮询云端。 */
    private static final long FALLBACK_DOWNLOAD_MS = 15 * 60 * 1000L;
    /** 拍照/编辑后等多久再同步，避免连拍时频繁触发。 */
    private static final long EVENT_DEBOUNCE_MS = 5_000L;

    private static final Object LOCK = new Object();

    private static volatile boolean started;
    private static volatile boolean running;
    private static volatile String progress = "";
    private static volatile boolean waitingCondition;
    /** 还剩几次下载重试（只在「列目录失败」时消耗）。 */
    private static volatile int downRetryLeft = DOWN_RETRY_MS.length;
    /** 切换连接时请求中止当前轮：不让旧连接和新连接同时跑。 */
    private static volatile boolean abortRequested;
    /** 本轮开始等网络的时刻（elapsedRealtime，0 表示没在等）。 */
    private static volatile long netWaitSince;

    private static ScheduledExecutorService exec;
    private static ScheduledFuture<?> debounce;
    /** Application.attach 阶段拿到的 base Context，可能是 ContextImpl 而不是 Application。 */
    private static volatile Context baseCtx;
    private static volatile ContentObserver observer;

    private SyncDaemon() {
    }

    /** 正在跑时的进度文案（未在跑时为空串）。 */
    public static String progress() {
        return progress;
    }

    public static boolean isRunning() {
        return running;
    }

    /**
     * 切换连接后调用：先让正在跑的这一轮收手，再重新起一轮。
     * 保证任何时刻只有一个连接在同步（running 是单标志 + 单线程队列）。
     */
    public static void switchConnection() {
        abortRequested = true;
        final Context c = ctx();
        if (c == null || exec == null) {
            return;
        }
        try {
            exec.schedule(new Runnable() {
                private int tries;

                @Override
                public void run() {
                    if (running && tries++ < 30) {
                        try {
                            exec.schedule(this, 1000L, TimeUnit.MILLISECONDS);
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    abortRequested = false;
                    runOnce(c, false);
                }
            }, 1000L, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Diag.log(c, "switch-err", String.valueOf(t));
        }
    }

    /** 惰性解析可用 Context：优先 Application，拿不到就退回 base Context（ContextImpl 同样可用）。 */
    private static Context ctx() {
        Context c = baseCtx;
        if (c == null) {
            return null;
        }
        try {
            Context app = c.getApplicationContext();
            if (app != null) {
                return app;
            }
        } catch (Throwable ignored) {
        }
        return c;
    }

    public static void start(final Context c) {
        if (started) {
            return;
        }
        started = true;
        baseCtx = c;
        Diag.log(c, "start", "调度器启动，ctx=" + (c == null ? "null" : c.getClass().getName()));
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "gdav-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            // 自调度而不是固定周期：开了云端下载就缩短到 15 分钟，关掉就回 1 小时
            scheduleFallback(FIRST_DELAY_MS);
        } catch (Throwable t) {
            Diag.log(ctx(), "sched-err", String.valueOf(t));
        }
        watchMedia();
    }

    private static void scheduleFallback(long delayMs) {
        if (exec == null) {
            return;
        }
        try {
            exec.schedule(() -> {
                try {
                    if (shouldAutoRun()) {
                        runOnce(ctx(), false);
                    }
                } catch (Throwable ignored) {
                }
                scheduleFallback(nextFallbackDelay());
            }, Math.max(1000L, delayMs), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Diag.log(ctx(), "sched-err", String.valueOf(t));
        }
    }

    private static long nextFallbackDelay() {
        Context c = ctx();
        return c != null && Prefs.download(c) ? FALLBACK_DOWNLOAD_MS : FALLBACK_MS;
    }

    /** 监听相册内容变化：新增照片、编辑、删除都会触发。 */
    private static void watchMedia() {
        if (observer != null) {
            return;
        }
        Context c = ctx();
        if (c == null) {
            Diag.log(null, "watch-err", "Context 仍为空，稍后重试");
            return;
        }
        try {
            Handler main = new Handler(Looper.getMainLooper());
            ContentObserver ob = new ContentObserver(main) {
                @Override
                public void onChange(boolean selfChange) {
                    onMediaChanged();
                }

                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    onMediaChanged();
                }
            };
            c.getContentResolver().registerContentObserver(
                    MediaStore.Files.getContentUri("external"), true, ob);
            observer = ob;
            Diag.log(c, "watch", "已注册 MediaStore 观察者");
        } catch (Throwable t) {
            Diag.log(c, "watch-err", String.valueOf(t));
        }
    }

    /** 内容变化 → 防抖 5 秒 → 同步。连着拍多张只会触发一次。 */
    static void onMediaChanged() {
        final Context c = ctx();
        if (exec == null || c == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                if (debounce != null && !debounce.isDone()) {
                    debounce.cancel(false);
                }
                debounce = exec.schedule(() -> {
                    try {
                        Context cc = ctx() != null ? ctx() : c;
                        boolean auto = shouldAutoRun();
                        Diag.log(cc, "event", "媒体变化触发：auto=" + auto
                                + " cond=" + conditionsOk(cc));
                        if (auto) {
                            runOnce(cc, false);
                        }
                    } catch (Throwable ignored) {
                    }
                }, EVENT_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 网络/电量条件恢复后由 {@link ConditionWatcher} 回调，立刻补跑。 */
    static void onConditionRestored() {
        final Context c = ctx();
        if (c == null || exec == null) {
            return;
        }
        waitingCondition = false;
        try {
            exec.execute(() -> {
                try {
                    if (shouldAutoRun()) {
                        runOnce(ctx() != null ? ctx() : c, false);
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 设置页「立即同步」：全量扫描 + 只传有变化的，无视开关与间隔。 */
    public static void trigger(final Context c, final boolean toast) {
        downRetryLeft = DOWN_RETRY_MS.length;
        Runnable job = () -> runOnce(ctx() != null ? ctx() : c, toast);
        if (exec != null) {
            try {
                exec.execute(job);
                return;
            } catch (Throwable ignored) {
            }
        }
        Thread t = new Thread(job, "gdav-manual");
        t.setDaemon(true);
        t.start();
    }

    private static boolean shouldAutoRun() {
        Context c = ctx();
        return c != null && Prefs.enabled(c) && Prefs.configured(c);
    }

    private static boolean conditionsOk(Context c) {
        try {
            if (c == null) {
                return false;
            }
            if (Prefs.chargeOnly(c)) {
                BatteryManager bm = c.getSystemService(BatteryManager.class);
                if (bm != null && !bm.isCharging()) {
                    return false;
                }
            }
            if (Prefs.wifiOnly(c)) {
                ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
                if (cm == null) {
                    return false;
                }
                Network n = cm.getActiveNetwork();
                NetworkCapabilities cap = n == null ? null : cm.getNetworkCapabilities(n);
                if (cap == null) {
                    return false;
                }
                return cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 网络是否真的能用：默认网络存在且能力含 INTERNET + VALIDATED。
     * 开机后「Wi-Fi 图标已亮但 DNS / 路由还没通」很常见，只看传输类型会把
     * 这种瞬时状态当成真错误，于是设置页里出现莫名其妙的「下载失败」。
     */
    private static boolean networkReady(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) {
                return true;
            }
            Network n = cm.getActiveNetwork();
            if (n == null) {
                return false;
            }
            NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            if (cap == null) {
                return false;
            }
            return cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 列目录失败后按背退间隔再跑一轮（只补下载，上传那部分因为账本去重开销可忽略）。 */
    private static void scheduleDownloadRetry(final Context c, long delayMs) {
        if (exec == null) {
            return;
        }
        try {
            exec.schedule(() -> {
                try {
                    if (shouldAutoRun()) {
                        runOnce(ctx() != null ? ctx() : c, false);
                    }
                } catch (Throwable ignored) {
                }
            }, Math.max(1000L, delayMs), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Diag.log(c, "sched-err", "下载重试排程失败：" + t);
        }
    }

    private static void runOnce(Context c, boolean toast) {
        if (c == null) {
            Diag.log(null, "run-err", "Context 为空，跳过本轮");
            return;
        }
        // 上次（attach 阶段）注册失败的话，这里补一次
        watchMedia();
        synchronized (LOCK) {
            if (running) {
                return;
            }
            if (!Prefs.configured(c)) {
                if (toast) {
                    toast(c, "先填 WebDAV 地址");
                }
                return;
            }
            if (!conditionsOk(c)) {
                if (!waitingCondition) {
                    waitingCondition = true;
                    ConditionWatcher.arm(c);
                }
                if (toast) {
                    toast(c, "等网络/电量条件满足后自动继续");
                }
                return;
            }
            // 新一轮开始前先清中止标志，必须在锁内、running 置位之前
            abortRequested = false;
            running = true;
        }
        // 网络没就绪就不开跑：否则上传可能因为没有待传项而「看起来成功」，
        // 下载却会因为列目录失败记一条假错误。
        if (!networkReady(c)) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (netWaitSince == 0) {
                netWaitSince = now;
            }
            if (now - netWaitSince < NET_WAIT_MAX_MS) {
                if (!waitingCondition) {
                    waitingCondition = true;
                    ConditionWatcher.arm(c);
                }
                Diag.log(c, "run-wait", "网络未就绪，等待联网后补跑");
                if (toast) {
                    toast(c, "网络还没就绪，联网后自动继续");
                }
                synchronized (LOCK) {
                    running = false;
                }
                return;
            }
            // 等太久了：可能这网络拿不到 VALIDATED，硬跑一轮，失败交给重试机制
            Diag.log(c, "run-wait", "等网络超时，先按现状跑一轮");
        }
        netWaitSince = 0;
        waitingCondition = false;
        ConditionWatcher.disarm(c);

        try {
            SyncEngine.Result r = SyncEngine.run(c, new SyncEngine.Callback() {
                @Override
                public void onProgress(int done, int total, String current) {
                    if (total > 0) {
                        if (done == total || done % 5 == 0) {
                            progress = "同步中 " + done + "/" + total + " · " + current;
                        }
                    } else if (done == 1 || done % 5 == 0) {
                        // 流式扫描拿不到总数，只报已处理条数
                        progress = "同步中 已处理 " + done + " · " + current;
                    }
                }

                @Override
                public boolean isCancelled() {
                    return abortRequested;
                }
            });
            progress = "";
            // 切换连接时这一轮被中止：不写旧连接的结果，避免设置页显示错乱
            if (abortRequested) {
                Prefs.recordUpload(c, "已切换连接，本轮已中止");
                if (toast) {
                    toast(c, "已切换连接，本轮已中止");
                }
                return;
            }
            String message = r.message;
            // 上传 / 下载分开记账（设置页两行分开显示）
            Prefs.recordUpload(c, r.message);
            // 1.6.0：云端新增 → 本地（只在开关打开时跑，失败不影响上传结果）
            if (Prefs.download(c)) {
                try {
                    Ledger ledger = new Ledger(c, Prefs.ledgerName(Prefs.currentId(c)));
                    SyncDown.Result d = SyncDown.run(c, new SyncEngine.Callback() {
                        @Override
                        public void onProgress(int done, int total, String current) {
                            if (done % 5 == 0 || done == total) {
                                progress = "下载中 " + done + "/" + total + " · " + current;
                            }
                        }

                        @Override
                        public boolean isCancelled() {
                            return abortRequested;
                        }
                    }, ledger);
                    progress = "";
                    String dl = null;
                    if (!d.listed) {
                        // 列目录失败：多半是网络刚起来（DNS / 路由没通）或服务端瞬时 5xx。
                        // 先按背退间隔静默重试，别把假失败写进设置页覆盖上一条成功记录。
                        if (downRetryLeft > 0) {
                            long wait = DOWN_RETRY_MS[DOWN_RETRY_MS.length - downRetryLeft];
                            downRetryLeft--;
                            Diag.log(c, "down-retry", "列目录失败，" + (wait / 1000L)
                                    + " 秒后重试：" + d.lastError);
                            scheduleDownloadRetry(c, wait);
                        } else {
                            downRetryLeft = DOWN_RETRY_MS.length;
                            dl = "扫描 0 · 下载 0 · 跳过 0 · 失败 1（列目录：" + d.lastError + "）";
                        }
                    } else {
                        downRetryLeft = DOWN_RETRY_MS.length;
                        // 与上传行同构：扫描 · 下载 · 跳过 · 失败（0 也显示，便于确认跑过）
                        dl = "扫描 " + d.remoteFiles
                                + " · 下载 " + d.downloaded
                                + " · 跳过 " + d.skipped
                                + " · 失败 " + d.failed;
                    }
                    if (dl != null) {
                        Prefs.recordDownload(c, dl);
                        message = message + " · " + dl;
                    }
                } catch (Throwable t) {
                    progress = "";
                    String dl = "异常：" + SyncEngine.shortError(t);
                    Prefs.recordDownload(c, dl);
                    message = message + " · 下载" + dl;
                }
            }
            if (toast) {
                toast(c, message);
            }
        } catch (Throwable t) {
            progress = "";
            String msg = "同步异常：" + SyncEngine.shortError(t);
            Prefs.recordUpload(c, msg);
            if (toast) {
                toast(c, msg);
            }
        } finally {
            running = false;
        }
    }

    private static void toast(final Context c, final String msg) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
