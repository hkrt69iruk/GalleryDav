package com.muort.gallerydav.xposed;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import com.muort.gallerydav.sync.Lg;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.muort.gallerydav.Prefs;
import com.muort.gallerydav.sync.Diag;
import com.muort.gallerydav.sync.SyncDaemon;
import com.muort.gallerydav.sync.SyncEngine;
import com.muort.gallerydav.sync.WebDavClient;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 把「WebDAV 同步」整块配置注入相册自己的设置页。
 *
 * 视觉约定：
 * - 列表项用相册自带的两行样式（标题在上、当前值在下），优先 COUIPreference，
 *   拿不到就退回 androidx.preference.Preference，两者都是 title + summary 布局；
 * - 输入弹窗完全自绘（不用 AlertDialog），宽度按屏宽自适应，不会溢出屏幕；
 * - 每次交互结束清一次 RecyclerView 的选中/按下态，避免上一项一直灰着。
 */
final class SettingsInjector {

    /**
     * 相册设置页 Fragment 的候选类名。
     *
     * 第一个是 17.24.84 实测的类；后面几个是同名变体，OPPO 换版本时偶尔会把
     * SettingFragment / SettingsFragment、SettingsActivity / SettingActivity 改一改，
     * 全挂上也无所谓：真正注入时用 CAT_KEY 去重，只会注入一次。
     *
     * 万一全都对不上，install() 还有一层「挂 androidx/COUI 基类 + 按内容识别」的兜底。
     */
    private static final String[] FRAGMENTS = {
            "com.oplus.gallery.settingpage.SettingsActivity$SettingFragment",
            "com.oplus.gallery.settingpage.SettingsActivity$SettingsFragment",
            "com.oplus.gallery.settingpage.SettingActivity$SettingFragment",
            "com.oplus.gallery.settingpage.SettingsFragment",
            "com.oplus.gallery.settingpage.SettingFragment"
    };

    /** 基类兜底：子类重写 onCreatePreferences 时一定会 super 上来，钩基类能把新类名也兜住。 */
    private static final String[] BASE_FRAGMENTS = {
            "com.coui.appcompat.preference.COUIPreferenceFragment",
            "androidx.preference.PreferenceFragmentCompat"
    };

    /** 主设置页的身份特征（相册自己的分类 key，比标题文案稳）。 */
    private static final String[] MAIN_KEYS = {
            "pref_category_key_browser",
            "pref_category_key_sending",
            "pref_category_key_cloud_sync"
    };

    /** 找不到 key 时按标题认，插到「浏览」这一组之前。 */
    private static final String[] ANCHOR_TITLES = {"浏览", "同步与传输", "云服务"};

    private static final String CAT_KEY = "gdav_category";
    private static final String K_PROVIDER = "gdav_provider";
    private static final String K_URL = "gdav_url";
    private static final String K_USER = "gdav_user";
    private static final String K_PASS = "gdav_pass";
    private static final String K_ROOT = "gdav_root";
    private static final String K_MODE = "gdav_mode";
    private static final String K_DOWN = "gdav_down";
    private static final String K_WIFI = "gdav_wifi";
    private static final String K_CHARGE = "gdav_charge";
    private static final String K_VIDEO = "gdav_video";
    private static final String K_ALBUMS = "gdav_backup_albums";
    private static final String K_AUTO = "gdav_auto";
    private static final String K_SYNC = "gdav_sync_now";
    private static final String K_PROBE = "gdav_probe";
    private static final String K_STATUS = "gdav_status";
    private static final String K_STATUS_DOWN = "gdav_status_down";

    /** COUI 控件包名。ColorOS 大版本换过包名，按顺序试，末了的 androidx 一定在。 */
    private static final String[] COUI_PKGS = {
            "com.coui.appcompat.preference.",
            "com.oplus.coui.appcompat.preference.",
            "com.oplus.appcompat.preference."
    };

    /** 两行式（标题 + 值）优先，右侧带值的 COUIMenuPreference 一律不用，避免长 URL 撑破屏幕。 */
    private static final String[] ROW_SIMPLE = {"COUIPreference"};

    /**
     * 开关行：Compat 版不会自己画卡片背景（非 Compat 的 onBindViewHolder 会调
     * COUICardListHelper.setItemCardBackground，每个开关都变成一张独立圆角卡片，
     * 和上下文字项拼不到一起），所以 Compat 优先。
     */
    private static final String[] SWITCH_SIMPLE = {
            "COUISwitchPreferenceCompat",
            "COUISwitchPreference"
    };

    private static volatile Class<?> clsPref;
    private static volatile Class<?> clsGroup;
    private static volatile Class<?> clsClickListener;
    private static volatile Class<?> clsChangeListener;
    private static volatile String usedRowClass = "";
    private static volatile String usedSwitchClass = "";
    private static volatile String verCache;

    /** 「同步模式」二次确认的时间窗。 */
    private static volatile long lastModeHint;

    /** 只有这 6 个开关行才震，避免行复用后把震动带到地址、账号这些普通项上。 */
    private static final String[] HAPTIC_TITLES = {
            "同步模式", "下载云端新增", "仅 Wi-Fi 上传",
            "仅充电时后台同步", "包含视频", "自动同步"
    };
    private static final Object HAPTIC_LOCK = new Object();
    /** 列表层震动挂过的设置页实例（换了页面就重挂）。 */
    private static volatile java.lang.ref.WeakReference<Context> hapticHost;

    /** 当前注入页的配置/上下文，供「云提供商」行和第二页使用。 */
    private static volatile Cfg activeCfg;
    private static volatile Context activeCtx;
    private static volatile Object providerPref;
    /** 当前云提供商 id（暂时只有 webdav）。 */
    private static volatile String providerId = "webdav";
    /** 上次建下拉项时的连接签名（id + 备注），用来判断要不要重建列表。 */
    private static volatile String providerSig;

    /** 「上次上传」/「上次下载」两行，配合同步线程做实时刷新。 */
    private static volatile Object statusPref;
    private static volatile Object downStatusPref;
    private static volatile Context tickCtx;
    private static volatile String lastShown = "";
    private static volatile String lastShownDown = "";
    private static final Handler TICKER_HANDLER = new Handler(Looper.getMainLooper());
    private static final Runnable TICKER = new Runnable() {
        @Override
        public void run() {
            try {
                updateStatusLine();
            } catch (Throwable ignored) {
            }
            TICKER_HANDLER.postDelayed(this, 1000);
        }
    };

    private SettingsInjector() {
    }

    static int install(XposedModule module, ClassLoader cl) {
        int hooked = 0;
        for (String name : FRAGMENTS) {
            Class<?> frag;
            try {
                frag = Class.forName(name, false, cl);
            } catch (Throwable t) {
                continue;
            }
            hooked += hookFragment(module, frag, name);
            break;
        }
        if (hooked == 0) {
            // 类名全变了的兜底：挂基类，靠内容识别决定注不注
            for (String name : BASE_FRAGMENTS) {
                Class<?> base;
                try {
                    base = Class.forName(name, false, cl);
                } catch (Throwable t) {
                    continue;
                }
                hooked += hookFragment(module, base, name + "（基类兜底）");
                break;
            }
        }
        Lg.i(GalleryDavEntry.TAG, "设置页 hook 数: " + hooked);
        return hooked;
    }

    /** 在一个类上挂 onCreatePreferences / onResume / onPause，返回挂上的个数。 */
    private static int hookFragment(XposedModule module, Class<?> frag, String label) {
        int hooked = 0;
        for (Method m : frag.getDeclaredMethods()) {
            if ("onCreatePreferences".equals(m.getName()) && m.getParameterCount() == 2) {
                try {
                    m.setAccessible(true);
                    module.hook(m)
                            .setId("gd_settings_create")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    inject(chain.getThisObject());
                                } catch (Throwable t) {
                                    Lg.e(GalleryDavEntry.TAG, "注入设置页失败", t);
                                }
                                return r;
                            });
                    hooked++;
                } catch (Throwable t) {
                    Lg.e(GalleryDavEntry.TAG, "onCreatePreferences hook 失败", t);
                }
            } else if ("onResume".equals(m.getName()) && m.getParameterCount() == 0) {
                try {
                    m.setAccessible(true);
                    module.hook(m)
                            .setId("gd_settings_resume")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    if (isOurs(chain.getThisObject())) {
                                        refreshStatus(chain.getThisObject());
                                        startTicker();
                                    }
                                } catch (Throwable ignored) {
                                }
                                return r;
                            });
                    hooked++;
                } catch (Throwable t) {
                    Lg.e(GalleryDavEntry.TAG, "onResume hook 失败", t);
                }
            } else if ("onPause".equals(m.getName()) && m.getParameterCount() == 0) {
                try {
                    m.setAccessible(true);
                    module.hook(m)
                            .setId("gd_settings_pause")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                stopTicker();
                                return chain.proceed();
                            });
                    hooked++;
                } catch (Throwable t) {
                    Lg.e(GalleryDavEntry.TAG, "onPause hook 失败", t);
                }
            }
        }
        Lg.i(GalleryDavEntry.TAG, "设置页 hook 目标: " + label + " → " + hooked + " 个方法");
        return hooked;
    }

    /** 这个 Fragment 的页面上已经有我们的分组，才需要刷新状态行。 */
    private static boolean isOurs(Object fragment) {
        try {
            Object screen = screenOf(fragment);
            return screen != null && find(screen, CAT_KEY) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ======================= 注入 =======================

    private static void inject(Object fragment) throws Exception {
        if (fragment == null) {
            return;
        }
        Object screen = screenOf(fragment);
        if (screen == null) {
            return;
        }
        Object ctxObj = fragment.getClass().getMethod("getContext").invoke(fragment);
        if (!(ctxObj instanceof Context)) {
            return;
        }
        final Context ctx = (Context) ctxObj;

        ensureClasses(fragment.getClass().getClassLoader());
        if (Lg.on()) {
            dumpValuePreferences(ctx.getClassLoader());
        }
        if (find(screen, CAT_KEY) != null) {
            return;
        }
        if (!shouldInject(fragment, screen)) {
            return;
        }

        final Cfg cfg = Cfg.load(ctx);

        Object cat = category(ctx);
        if (cat == null) {
            return;
        }
        title(cat, "云同步");
        key(cat, CAT_KEY);

        // --- 云提供商（右侧显示当前连接的备注 + 上下箭头；点右侧切换，点其它进第二页） ---
        java.util.List<Prefs.Conn> conns = Prefs.connections(ctx);
        String[] connNames = new String[conns.size()];
        String[] connIds = new String[conns.size()];
        for (int i = 0; i < conns.size(); i++) {
            connNames[i] = conns.get(i).label();
            connIds[i] = conns.get(i).id;
        }
        final String curConnId = Prefs.currentId(ctx);
        final Object pProvider = menuRow(ctx, "云提供商", K_PROVIDER,
                connNames, connIds, curConnId);
        activeCfg = cfg;
        activeCtx = ctx;
        providerPref = pProvider;
        providerSig = null;
        // 先把当前这批连接记成签名，后续巡检只在连接增删改时才重建下拉项
        refreshProviderEntries(ctx, false);

        // --- 同步模式（语义对齐相册官方的「同步模式 / 备份模式」，原生开关样式） ---
        final Object pMode = boolRow(ctx, "同步模式", K_MODE,
                deletionSummary(ctx), cfg.syncMode);
        bindBool(ctx, pMode, cfg.syncMode, value -> {
            // 注意：这里一律读 Prefs（当前连接/全局），不读注入时的 cfg 镜像——
            // 切换「云提供商」后 cfg 已经过期，用旧值判断会把旧连接的字段写回去。
            if (value && !Prefs.syncMode(ctx)) {
                // 开启是破坏性动作：10 秒内再点一次才生效
                long now = System.currentTimeMillis();
                if (now - lastModeHint > 10_000L) {
                    lastModeHint = now;
                    toast(ctx, "再点一次确认开启：本地删除会直接删掉云端文件");
                    return false;
                }
                lastModeHint = 0;
            }
            Prefs.setSyncMode(ctx, value);
            toast(ctx, value ? deletionSummary(ctx) : "备份模式：云端只增不删");
            return true;
        });

        // --- 下载云端新增（1.6.0） ---
        final Object pDown = boolRow(ctx, "下载云端新增", K_DOWN,
                "拉取云端新增的图片和视频", cfg.download);
        bindBool(ctx, pDown, cfg.download, value -> {
            Prefs.setDownload(ctx, value);
            toast(ctx, value ? "已开启：下次同步会拉取云端新增" : "已关闭云端下载");
            return true;
        });

        // --- 开关项 ---
        final Object pWifi = boolRow(ctx, "仅 Wi-Fi 上传", K_WIFI,
                "移动数据下不传输", cfg.wifi);
        bindBool(ctx, pWifi, cfg.wifi, value -> {
            Prefs.sp(ctx).edit().putBoolean(Prefs.K_WIFI_ONLY, value).apply();
            return true;
        });

        final Object pCharge = boolRow(ctx, "仅充电时后台同步", K_CHARGE,
                "不充电时暂停后台同步", cfg.charge);
        bindBool(ctx, pCharge, cfg.charge, value -> {
            Prefs.sp(ctx).edit().putBoolean(Prefs.K_CHARGE_ONLY, value).apply();
            return true;
        });

        final Object pVideo = boolRow(ctx, "包含视频", K_VIDEO,
                "视频也参与同步", cfg.videos);
        bindBool(ctx, pVideo, cfg.videos, value -> {
            Prefs.sp(ctx).edit().putBoolean(Prefs.K_VIDEOS, value).apply();
            return true;
        });

        final Object pAlbums = row(ctx);
        title(pAlbums, "备份相册");
        key(pAlbums, K_ALBUMS);
        summary(pAlbums, backupAlbumsSummary(ctx));
        click(ctx, pAlbums, () -> loadBackupAlbums(ctx, pAlbums, pMode));

        final Object pAuto = boolRow(ctx, "自动同步", K_AUTO,
                "拍照或保存后自动上传", cfg.enabled);
        bindBool(ctx, pAuto, cfg.enabled, value -> {
            Prefs.sp(ctx).edit().putBoolean(Prefs.K_ENABLED, value).apply();
            toast(ctx, value ? "自动同步已开启" : "自动同步已关闭");
            return true;
        });

        // --- 操作项 ---
        final Object pSync = row(ctx);
        title(pSync, "立即同步");
        key(pSync, K_SYNC);
        summary(pSync, "点此执行一次");
        click(ctx, pSync, () -> {
            if (!Prefs.configured(ctx)) {
                toast(ctx, "请先填写 WebDAV 地址");
                return;
            }
            if (SyncDaemon.isRunning()) {
                toast(ctx, "同步正在进行中");
                return;
            }
            SyncDaemon.trigger(ctx, true);
            toast(ctx, "已开始同步，完成后会提示");
            startTicker();
        });

        final Object pProbe = row(ctx);
        title(pProbe, "测试连接");
        key(pProbe, K_PROBE);
        summary(pProbe, "点此校验地址与账号");
        click(ctx, pProbe, () -> {
            Prefs.Conn pc = Prefs.current(ctx);
            if (pc.url == null || pc.url.trim().isEmpty()) {
                toast(ctx, "请先填写 WebDAV 地址");
                return;
            }
            toast(ctx, "正在连接…");
            final String url = pc.url;
            final String user = pc.user;
            final String pass = pc.pass;
            new Thread(() -> {
                String result;
                try {
                    WebDavClient client = new WebDavClient(ctx, url, user, pass, pc.insecure);
                    int code = client.probe();
                    result = "连接成功（HTTP " + code + "）";
                } catch (Throwable t) {
                    result = "连接失败：" + t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : " " + t.getMessage());
                }
                final String r = result;
                new Handler(Looper.getMainLooper()).post(() -> {
                    summary(pProbe, r);
                    toast(ctx, r);
                });
            }, "gdav-probe").start();
        });

        final Object pStatus = row(ctx);
        title(pStatus, "上次上传");
        key(pStatus, K_STATUS);
        summary(pStatus, cfg.status.isEmpty() ? "尚未运行" : cfg.status);
        click(ctx, pStatus, () -> {
            String prog = SyncDaemon.progress();
            String s = !prog.isEmpty() && !prog.startsWith("下载中") ? prog : Prefs.lastUpload(ctx);
            summary(pStatus, s.isEmpty() ? "尚未运行" : s);
        });

        final Object pStatusDown = row(ctx);
        title(pStatusDown, "上次下载");
        key(pStatusDown, K_STATUS_DOWN);
        summary(pStatusDown, downloadText(ctx));
        click(ctx, pStatusDown, () -> {
            String prog = SyncDaemon.progress();
            String s = prog.startsWith("下载中") ? prog : Prefs.lastDownload(ctx);
            summary(pStatusDown, s.isEmpty() ? downloadText(ctx) : s);
        });

        statusPref = pStatus;
        downStatusPref = pStatusDown;
        tickCtx = ctx;
        lastShown = "";
        lastShownDown = "";

        // --- 组装 ---
        // 注意顺序：COUI 的分组必须先 attach 到页面，再往里塞子项，
        // 反过来（先塞子项再挂分组）会直接抛异常，整块就消失了。
        Object[] rows = {pProvider, pMode, pDown, pWifi, pCharge, pVideo, pAlbums, pAuto, pSync, pProbe,
                pStatus, pStatusDown};

        // 位置：优先按相册自己的分类 key 定位（比标题文案稳），插到「浏览」分组之前，
        // 也就是「同步与传输」后面，比挂在页面最底部合理。
        int at = anchorIndex(screen);
        // 页面末尾常挂无标题的空白占位项（给列表底部留白），排在它后面会多出一大块空白，
        // 所以追加到底部时先把这些占位项摘走，插完再挂回去。
        java.util.List<Object> tail = new java.util.ArrayList<>();
        if (at < 0) {
            at = preferenceCount(screen);
            for (int i = at - 1; i >= 0; i--) {
                Object p = preferenceAt(screen, i);
                if (p == null) {
                    break;
                }
                if (str(p, "getKey").startsWith("gdav_") || !str(p, "getTitle").isEmpty()
                        || !str(p, "getSummary").isEmpty()) {
                    break;
                }
                tail.add(0, p);
                at = i;
            }
            for (Object p : tail) {
                remove(screen, p);
            }
        }

        try {
            insertAt(screen, cat, at);
        } catch (Throwable t) {
            Diag.log(ctx, "insert-err", "插入失败，退回追加：" + t);
        }
        if (find(screen, CAT_KEY) == null) {
            add(screen, cat);
        }
        for (Object p : tail) {
            add(screen, p);
        }
        for (Object p : rows) {
            try {
                add(cat, p);
            } catch (Throwable t) {
                Diag.log(ctx, "row-err", "挂子项失败：" + t);
            }
        }
        Diag.log(ctx, "prefs", "insertAt=" + at + " tail=" + tail.size() + "\n" + treeDump(screen));
        startTicker();
        Lg.i(GalleryDavEntry.TAG, "相册 " + galleryVersion(ctx) + " 已注入云同步配置（11 项，样式="
                + usedRowClass + "/" + usedSwitchClass + "，位置=" + at + "，尾部占位=" + tail.size() + "）");
    }

    /** 诊断：把「右侧带值」的 Preference 候选类打出来（仅测试包）。 */
    private static void dumpValuePreferences(ClassLoader cl) {
        String[] names = {
                "COUIListPreference", "COUIListPreferenceCompat", "COUIMenuPreference",
                "COUIMenuPreferenceCompat", "COUISummaryPreference", "COUIValuePreference",
                "COUIEntryPreference", "COUIRightTextPreference", "COUIDropDownPreference"
        };
        for (String simple : names) {
            for (String pkg : COUI_PKGS) {
                String n = pkg + simple;
                try {
                    Class<?> c = Class.forName(n, false, cl);
                    StringBuilder sb = new StringBuilder("类存在 ").append(n).append(" :");
                    for (Method m : c.getMethods()) {
                        String mn = m.getName();
                        if ((mn.startsWith("set") || mn.startsWith("get"))
                                && (mn.contains("Value") || mn.contains("Text") || mn.contains("Entries")
                                || mn.contains("Right") || mn.contains("Summary") || mn.contains("Arrow"))) {
                            sb.append(' ').append(mn).append('/').append(m.getParameterTypes().length);
                        }
                    }
                    Lg.i(GalleryDavEntry.TAG, sb.toString());
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            Class<?> c = Class.forName("androidx.preference.ListPreference", false, cl);
            Lg.i(GalleryDavEntry.TAG, "类存在 androidx.preference.ListPreference: "
                    + java.util.Arrays.toString(c.getConstructors()));
        } catch (Throwable ignored) {
        }
        Lg.i(GalleryDavEntry.TAG, "候选探测结束");
    }


    private static String galleryVersion(Context ctx) {
        String v = verCache;
        if (v != null) {
            return v;
        }
        try {
            v = ctx.getPackageManager().getPackageInfo("com.coloros.gallery3d", 0).versionName;
        } catch (Throwable t) {
            v = "?";
        }
        verCache = v;
        return v;
    }

    // ======================= 「上次同步」实时刷新 =======================

    /** 每秒刷一次「上次同步」，同步进行中会持续显示 done/total。 */
    private static void startTicker() {
        if (statusPref == null) {
            return;
        }
        TICKER_HANDLER.removeCallbacks(TICKER);
        TICKER_HANDLER.post(TICKER);
    }

    private static void stopTicker() {
        TICKER_HANDLER.removeCallbacks(TICKER);
    }

    private static void updateStatusLine() {
        Object up = statusPref;
        Object down = downStatusPref;
        Context c = tickCtx;
        if (c == null || (up == null && down == null)) {
            return;
        }
        String prog = SyncDaemon.progress();
        boolean downloading = prog.startsWith("下载中");

        String upText = downloading || prog.isEmpty()
                ? upFallback(c) : prog;
        String downText = downloading ? prog
                : (Prefs.download(c) ? (Prefs.lastDownload(c).isEmpty() ? "尚未运行" : Prefs.lastDownload(c))
                : "未开启");

        if (up != null && !upText.equals(lastShown)) {
            lastShown = upText;
            summary(up, upText);
        }
        if (down != null && !downText.equals(lastShownDown)) {
            lastShownDown = downText;
            summary(down, downText);
        }
    }

    private static String upFallback(Context c) {
        String r = Prefs.lastUpload(c);
        return r.isEmpty() ? "尚未运行" : r;
    }

    /** 「上次下载」这一行的默认文案。 */
    private static String downloadText(Context c) {
        if (!Prefs.download(c)) {
            String last = Prefs.lastDownload(c);
            return last.isEmpty() ? "未开启" : last + "（当前关闭）";
        }
        String last = Prefs.lastDownload(c);
        return last.isEmpty() ? "尚未运行" : last;
    }

    private static void refreshStatus(Object fragment) throws Exception {
        Object screen = screenOf(fragment);
        if (screen == null) {
            return;
        }
        Object ctxObj = fragment.getClass().getMethod("getContext").invoke(fragment);
        if (ctxObj instanceof Context) {
            clearSelection((Context) ctxObj);
        }
        Object p = find(screen, K_STATUS);
        Object pd = find(screen, K_STATUS_DOWN);
        if (!(ctxObj instanceof Context)) {
            return;
        }
        Context cc = (Context) ctxObj;
        String prog = SyncDaemon.progress();
        String upText = !prog.isEmpty() && !prog.startsWith("下载中") ? prog : upFallback(cc);
        String downText = prog.startsWith("下载中") ? prog : downloadText(cc);
        if (p != null && !upText.isEmpty()) {
            summary(p, upText);
        }
        if (pd != null && !downText.isEmpty()) {
            summary(pd, downText);
        }
    }

    // ======================= 构造设置项（两行式） =======================

    private static Object row(Context ctx) {
        for (String simple : ROW_SIMPLE) {
            Object o = tryCoui(simple, ctx);
            if (o != null) {
                if (usedRowClass.isEmpty()) {
                    usedRowClass = o.getClass().getName();
                }
                return o;
            }
        }
        Object o = tryNew("androidx.preference.Preference", ctx);
        if (o != null && usedRowClass.isEmpty()) {
            usedRowClass = "androidx.preference.Preference";
        }
        return o;
    }

    /** 按 COUI 的几个包名依次找类；全部不存在返回 null。 */
    private static Object tryCoui(String simple, Context ctx) {
        for (String pkg : COUI_PKGS) {
            Object o = tryNew(pkg + simple, ctx);
            if (o != null) {
                return o;
            }
        }
        return null;
    }

    /** 相册原生开关行（COUISwitchPreference），拿不到就退回两行式。 */
    private static Object boolRow(Context ctx, String title0, String key0, String desc, boolean initial) {
        Object o = switchRow(ctx);
        boolean sw = o != null;
        if (o == null) {
            o = row(ctx);
        }
        if (o == null) {
            return null;
        }
        if (sw) {
            // 关键：绝不能让它自己去 SharedPreferences 读写。
            // 相册设置页的默认 prefs 里同名字段可能是 String，
            // TwoStatePreference.setChecked → getPersistedBoolean 会 ClassCastException 直接把相册打崩。
            setPersistent(o, false);
        }
        title(o, title0);
        key(o, key0);
        summary(o, sw ? desc : (initial ? "开" : "关"));
        return o;
    }

    private static void setPersistent(Object pref, boolean persistent) {
        try {
            pref.getClass().getMethod("setPersistent", boolean.class).invoke(pref, persistent);
        } catch (Throwable t) {
            // 退路：直接改字段，避免个别版本没有公开方法
            try {
                java.lang.reflect.Field f = null;
                Class<?> c = pref.getClass();
                while (c != null && f == null) {
                    try {
                        f = c.getDeclaredField("mPersistent");
                    } catch (NoSuchFieldException ignored) {
                        c = c.getSuperclass();
                    }
                }
                if (f != null) {
                    f.setAccessible(true);
                    f.setBoolean(pref, persistent);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 给注入的开关行补系统触感反馈。
     *
     * 相册原生开关（COUISwitch）点击时会自己震一下，我们运行时反射造出来的行拿不到
     * 相册那套 COUI 触感封装，所以一直是死的。这里挂 Preference.setOnBindViewHolderListener，
     * 在每次 RecyclerView 绑定时拿到行容器，给它加一个「不消费事件」的 OnTouchListener：
     * 手指抬起且没有明显滑动时调 performHapticFeedback，事件本身继续往下传给开关，
     * 点击逻辑和按压态都不受影响。
     *
     * 拿不到 setOnBindViewHolderListener（极老版本）时静默跳过，只失去震动，功能不变。
     */
    private static void hapticOnRow(final Context ctx, final Object pref) {
        if (pref == null) {
            return;
        }
        // 列表层挂载：COUI 的开关没有 setOnBindViewHolderListener，靠 RecyclerView 的
        // attach 回调覆盖，滚动出来的行也能生效。
        ensureListHaptic(ctx);
        try {
            Method setter = findMethod(pref.getClass(), "setOnBindViewHolderListener", 1);
            if (setter == null) {
                // COUI 的开关类没有这个接口，震动由 ensureListHaptic 的列表层兜住
                Lg.w(GalleryDavEntry.TAG, "无 setOnBindViewHolderListener，走列表层震动");
                return;
            }
            Class<?> itf = setter.getParameterTypes()[0];
            Object listener = Proxy.newProxyInstance(itf.getClassLoader(), new Class<?>[]{itf},
                    (proxy, method, args) -> {
                        // onBindViewHolder(holder, disabled) / onPostBindViewHolder(holder)
                        if (args != null && args.length > 0 && args[0] != null) {
                            try {
                                Object holder = args[0];
                                java.lang.reflect.Field f = findField(holder.getClass(), "itemView");
                                View row = f == null ? null : (View) f.get(holder);
                                if (row != null) {
                                    attachTapHaptic(row);
                                }
                            } catch (Throwable t) {
                                Lg.e(GalleryDavEntry.TAG, "开关行震动挂载失败", t);
                            }
                        }
                        return null;
                    });
            setter.invoke(pref, listener);
        } catch (Throwable t) {
            Lg.e(GalleryDavEntry.TAG, "设置开关震动失败", t);
        }
    }

    /**
     * 列表层挂载：从 Activity 的 DecorView 里找到设置页的 RecyclerView，
     * 给已存在的每一行和之后 attach 上来的每一行都挂 OnTouchListener。
     * 拿到 COUI 的开关类没有 androidx 绑定回调时靠这条生效。
     */
    private static void ensureListHaptic(final Context ctx) {
        if (ctx == null) {
            return;
        }
        synchronized (HAPTIC_LOCK) {
            if (hapticHost != null && hapticHost.get() != ctx) {
                hapticHost = null;   // 换了新的设置页实例，重新挂
            }
            if (hapticHost != null) {
                return;
            }
            hapticHost = new java.lang.ref.WeakReference<>(ctx);
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> bindListHaptic(ctx, 0), 300L);
    }

    private static void bindListHaptic(final Context ctx, int attempt) {
        try {
            if (!(ctx instanceof android.app.Activity)) {
                Lg.w(GalleryDavEntry.TAG, "列表层震动：ctx 不是 Activity");
                return;
            }
            View root = ((android.app.Activity) ctx).getWindow().getDecorView();
            ViewGroup rv = findRecycler(root, 0);
            if (rv == null) {
                if (attempt < 8) {
                    new Handler(Looper.getMainLooper()).postDelayed(
                            () -> bindListHaptic(ctx, attempt + 1), 300L);
                } else {
                    Lg.w(GalleryDavEntry.TAG, "列表层震动：没找到 RecyclerView");
                }
                return;
            }
            for (int i = 0; i < rv.getChildCount(); i++) {
                attachTapHaptic(rv.getChildAt(i));
            }
            watchRows(ctx, rv);
            Method add = findMethod(rv.getClass(), "addOnChildAttachStateChangeListener", 1);
            if (add != null) {
                Class<?> itf = add.getParameterTypes()[0];
                add.invoke(rv, Proxy.newProxyInstance(itf.getClassLoader(), new Class<?>[]{itf},
                        (proxy, method, args) -> {
                            if (method.getName().startsWith("onChildAttached")
                                    && args != null && args.length > 0 && args[0] instanceof View) {
                                attachTapHaptic((View) args[0]);
                            }
                            return null;
                        }));
            }
            Lg.i(GalleryDavEntry.TAG, "列表层震动已挂载，当前行数 " + rv.getChildCount());
        } catch (Throwable t) {
            Lg.e(GalleryDavEntry.TAG, "列表层震动失败", t);
        }
    }

    /** 递归找 RecyclerView（不直接引用 androidx 类，靠类名判断）。 */
    private static ViewGroup findRecycler(View v, int depth) {
        if (v == null || depth > 32) {
            return null;
        }
        if (v.getClass().getName().endsWith("RecyclerView") && v instanceof ViewGroup) {
            return (ViewGroup) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ViewGroup r = findRecycler(g.getChildAt(i), depth + 1);
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    /** 行容器上加一次性感反馈：抬起且未滑动才震，滚动列表时不会乱震。 */
    private static void attachTapHaptic(final View row) {
        if (row == null) {
            return;
        }
        row.setOnTouchListener(new RowTouch());
    }

    /**
     * 相册在重新绑定行时会把自己的 OnTouchListener 塞回去，把我们挂的顶掉，
     * 表现就是点过一次别的行之后「云提供商」点不动、要重进设置才好。
     * 这里按固定间隔巡检可见行，发现监听不是我们的就重新挂上。
     */
    private static void watchRows(final Context ctx, final ViewGroup rv) {
        if (ctx == null || rv == null || !rv.isAttachedToWindow()) {
            return;
        }
        try {
            for (int i = 0; i < rv.getChildCount(); i++) {
                View c = rv.getChildAt(i);
                if (c != null && !hasRowTouch(c)) {
                    attachTapHaptic(c);
                }
            }
        } catch (Throwable ignored) {
        }
        checkProviderSwitch(ctx);
        rv.postDelayed(() -> watchRows(ctx, rv), 300L);
    }

    /**
     * 连接列表变了（新增 / 删除 / 改备注）就重建「云提供商」的下拉项，
     * 同时把右侧文本刷成当前连接的备注。
     */
    private static void refreshProviderEntries(final Context ctx, boolean force) {
        Object p = providerPref;
        if (p == null || ctx == null) {
            return;
        }
        try {
            java.util.List<Prefs.Conn> conns = Prefs.connections(ctx);
            if (conns == null || conns.isEmpty()) {
                return;
            }
            String[] names = new String[conns.size()];
            String[] ids = new String[conns.size()];
            StringBuilder sig = new StringBuilder();
            for (int i = 0; i < conns.size(); i++) {
                Prefs.Conn c = conns.get(i);
                names[i] = c.label();
                ids[i] = c.id;
                sig.append(c.id).append('=').append(names[i]).append('\u0001');
            }
            String s = sig.toString();
            if (!force && s.equals(providerSig)) {
                return;
            }
            providerSig = s;
            call(p, "setEntryValues", CharSequence[].class, ids);
            call(p, "setEntries", CharSequence[].class, names);
            String cur = Prefs.currentId(ctx);
            call(p, "setValue", String.class, cur);
            try {
                p.getClass().getMethod("notifyChanged").invoke(p);
            } catch (Throwable ignored) {
            }
            Cfg nc = Cfg.load(ctx);
            activeCfg = nc;
            Method assign = findMethod(p.getClass(), "setAssignment", 1);
            if (assign != null) {
                try {
                    assign.invoke(p, shortLabel(nc.label()));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Lg.e(GalleryDavEntry.TAG, "刷新连接下拉失败", t);
        }
    }

    /** 右侧那一小段文本宽度有限，备注太长就截断，完整名字在下拉里能看到。 */
    private static String shortLabel(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) {
            return "WebDAV";
        }
        return t.length() <= 14 ? t : t.substring(0, 14) + "…";
    }

    /**
     * 相册原生下拉选完后它自己只改 preference 的 value，不会通知我们。
     * 这里巡检当前 value，和 Prefs 里的 currentId 不一致就真正切过去：
     * 换配置、换账本、把右侧文本刷成备注，再让同步器收手后按新连接重跑。
     */
    private static void checkProviderSwitch(final Context ctx) {
        refreshProviderEntries(ctx, false);
        Object p = providerPref;
        if (p == null || ctx == null) {
            return;
        }
        try {
            Object v = p.getClass().getMethod("getValue").invoke(p);
            String val = v == null ? "" : String.valueOf(v);
            String cur = Prefs.currentId(ctx);
            if (val.isEmpty() || val.equals(cur)) {
                return;
            }
            Prefs.setCurrentId(ctx, val);
            Cfg nc = Cfg.load(ctx);
            activeCfg = nc;
            providerId = val;
            Method assign = findMethod(p.getClass(), "setAssignment", 1);
            if (assign != null) {
                try {
                    assign.invoke(p, shortLabel(nc.label()));
                } catch (Throwable ignored) {
                }
            }
            // 切换后一律收掉旧轮：哪怕新连接还没填地址，也不能让旧连接继续跑完
            SyncDaemon.switchConnection();
            toast(ctx, "已切换到「" + nc.label() + "」，使用独立账本");
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasRowTouch(View row) {
        try {
            java.lang.reflect.Field infoField = findField(View.class, "mListenerInfo");
            Object info = infoField == null ? null : infoField.get(row);
            if (info == null) {
                return false;
            }
            java.lang.reflect.Field touchField = findField(info.getClass(), "mOnTouchListener");
            Object listener = touchField == null ? null : touchField.get(info);
            return listener instanceof RowTouch;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 每行的触摸处理：开关行只补震动，「云提供商」行还要分左右区域。 */
    static final class RowTouch implements View.OnTouchListener {
        private final float[] down = new float[2];
        private boolean hasDown;
        private final int slop;

        RowTouch() {
            slop = 8;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            int action = e.getActionMasked();
            try {
                if (isProviderRow(v)) {
                    // 「云提供商」整行要区分左右区域，自己接管点击
                    if (action == MotionEvent.ACTION_DOWN) {
                        hasDown = true;
                        down[0] = e.getX();
                        down[1] = e.getY();
                        v.setPressed(true);
                        return true;
                    }
                    if (action == MotionEvent.ACTION_UP) {
                        v.setPressed(false);
                        if (!hasDown) {
                            // 没有配对的 DOWN（窗口切换时系统可能补发一个孤立的 UP），忽略
                            return true;
                        }
                        hasDown = false;
                        float dx = e.getX() - down[0];
                        float dy = e.getY() - down[1];
                        int slopPx = ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
                        if (dx * dx + dy * dy <= (float) slopPx * slopPx) {
                            tap(v);
                            float w = Math.max(1, v.getWidth());
                            if (e.getX() > w * 0.55f) {
                                // 右侧箭头交给相册自己，弹出 COUI 原生的下拉选择列表
                                v.performClick();
                            } else {
                                openProviderPage(activeCtx, activeCfg);
                            }
                        }
                        return true;
                    }
                    if (action == MotionEvent.ACTION_CANCEL) {
                        hasDown = false;
                        v.setPressed(false);
                        return true;
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_DOWN) {
                    hasDown = true;
                    down[0] = e.getX();
                    down[1] = e.getY();
                } else if (action == MotionEvent.ACTION_UP) {
                    if (!hasDown) {
                        return false;
                    }
                    hasDown = false;
                    float dx = e.getX() - down[0];
                    float dy = e.getY() - down[1];
                    int slopPx = ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
                    if (dx * dx + dy * dy <= (float) slopPx * slopPx && isHapticRow(v)) {
                        tap(v);
                    }
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    hasDown = false;
                }
            } catch (Throwable ignored) {
            }
            // false = 不消费，事件继续传给子 View（开关自己处理点击）
            return false;
        }
    }

    /** 这一行是不是我们的 6 个开关（按标题文本判断，兼容行复用）。 */
    private static boolean isHapticRow(View row) {
        if (row == null) {
            return false;
        }
        TextView t = findTitleText(row, 0);
        if (t == null || t.getText() == null) {
            return false;
        }
        String s = t.getText().toString().trim();
        for (String each : HAPTIC_TITLES) {
            if (each.equals(s)) {
                return true;
            }
        }
        return false;
    }

    /** 行里第一个非空文本就是标题（COUI 的行是标题在上、说明在下）。 */
    private static TextView findTitleText(View v, int depth) {
        if (v == null || depth > 8) {
            return null;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.toString().trim().length() > 0) {
                return (TextView) v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = findTitleText(g.getChildAt(i), depth + 1);
                if (t != null) {
                    return t;
                }
            }
        }
        return null;
    }

    /** 一次轻触震动，跟相册原生开关同一档（CONTEXT_CLICK）。 */
    private static void tap(View v) {
        try {
            v.setHapticFeedbackEnabled(true);
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        } catch (Throwable ignored) {
        }
    }

    private static Method findMethod(Class<?> c, String name, int argCount) {
        while (c != null) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterTypes().length == argCount) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static java.lang.reflect.Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 右侧带值的行，优先用相册自带的 COUIListPreference（右侧会画 value + 箭头）。 */
    private static Object menuRow(Context ctx, String title0, String key0,
                                  CharSequence[] entries, CharSequence[] values, String value) {
        Object o = tryCoui("COUIMenuPreference", ctx);
        boolean list = false;
        boolean menu = o != null;
        if (o == null) {
            o = tryCoui("COUIListPreference", ctx);
            list = o != null;
        }
        if (o == null) {
            o = row(ctx);
        }
        if (o == null) {
            return null;
        }
        setPersistent(o, false);
        title(o, title0);
        key(o, key0);
        if (list || menu) {
            call(o, "setEntries", CharSequence[].class, entries);
            call(o, "setEntryValues", CharSequence[].class, values);
            CharSequence label = entries.length > 0 ? entries[0] : value;
            if (menu) {
                call(o, "setStatusText1", CharSequence.class, label);
            }
            // COUI 的右侧取值文本其实在 assignment 上，SetStatusText1 不画
            Method assign = findMethod(o.getClass(), "setAssignment", 1);
            if (assign != null) {
                try {
                    assign.invoke(o, label.toString());
                } catch (Throwable ignored) {
                }
            }
            // setValue 放最后，靠它内部的通知把右侧文本刷出来
            call(o, "setValue", String.class, value);
            try {
                o.getClass().getMethod("notifyChanged").invoke(o);
            } catch (Throwable ignored) {
            }
        } else {
            summary(o, entries.length > 0 ? entries[0].toString() : value);
        }
        return o;
    }

    /** 按参数类型反射调用（setEntries 有 CharSequence[] 和 int 两个重载，只按名字找会撞）。 */
    private static void call(Object target, String method, Class<?> argType, Object arg) {
        if (target == null) {
            return;
        }
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    Class<?>[] ps = m.getParameterTypes();
                    if (m.getName().equals(method) && ps.length == 1
                            && (ps[0].isAssignableFrom(argType) || argType.isAssignableFrom(ps[0]))) {
                        m.setAccessible(true);
                        m.invoke(target, arg);
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
    }

    private interface BoolAction {
        /** 返回 true 表示接受这次切换（开关自行翻转），false 保持原状。 */
        boolean onToggle(boolean next);
    }

    private static void bindBool(final Context ctx, final Object pref, final boolean initial,
                                 final BoolAction action) {
        if (pref == null) {
            return;
        }
        // 相册原生开关点一下会震；我们反射造出来的行没有那套 COUI 触感封装，这里补上。
        hapticOnRow(ctx, pref);
        if (isSwitchRow(pref)) {
            checked(pref, initial);
            Object listener = newSwitchListener(ctx, action);
            if (listener != null) {
                try {
                    pref.getClass().getMethod("setOnPreferenceChangeListener", clsChangeListener)
                            .invoke(pref, listener);
                } catch (Throwable t) {
                    Lg.e(GalleryDavEntry.TAG, "绑定开关失败", t);
                }
            }
            return;
        }
        // 退路：两行式，点一下翻转
        final boolean[] cur = {initial};
        click(ctx, pref, () -> {
            boolean next = !cur[0];
            if (action.onToggle(next)) {
                cur[0] = next;
                summary(pref, next ? "开" : "关");
            }
        });
    }

    private static Object newSwitchListener(final Context ctx, final BoolAction action) {
        if (clsChangeListener == null) {
            return null;
        }
        try {
            return Proxy.newProxyInstance(clsChangeListener.getClassLoader(),
                    new Class<?>[]{clsChangeListener},
                    (proxy, method, args) -> {
                        if (!"onPreferenceChange".equals(method.getName())) {
                            return null;
                        }
                        boolean next = args != null && args.length > 1
                                && Boolean.TRUE.equals(args[1]);
                        try {
                            boolean ok = action.onToggle(next);
                            // 开关自带触摸处理，不会走 OnPreferenceClickListener，
                            // 这里补一次选中态复位，否则点过的行会一直灰着
                            clearSelection(ctx);
                            return ok;
                        } catch (Throwable t) {
                            Lg.e(GalleryDavEntry.TAG, "开关动作异常", t);
                            return Boolean.FALSE;
                        }
                    });
        } catch (Throwable t) {
            Lg.e(GalleryDavEntry.TAG, "创建开关监听失败", t);
            return null;
        }
    }

    private static boolean isSwitchRow(Object pref) {
        try {
            pref.getClass().getMethod("setChecked", boolean.class);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void checked(Object pref, boolean v) {
        try {
            pref.getClass().getMethod("setChecked", boolean.class).invoke(pref, v);
        } catch (Throwable ignored) {
        }
    }

    private static Object switchRow(Context ctx) {
        for (String simple : SWITCH_SIMPLE) {
            Object o = tryCoui(simple, ctx);
            if (o != null) {
                if (usedSwitchClass.isEmpty()) {
                    usedSwitchClass = o.getClass().getName();
                }
                return o;
            }
        }
        for (String cn : new String[]{"androidx.preference.SwitchPreferenceCompat",
                "androidx.preference.SwitchPreference"}) {
            Object o = tryNew(cn, ctx);
            if (o != null) {
                if (usedSwitchClass.isEmpty()) {
                    usedSwitchClass = cn;
                }
                return o;
            }
        }
        return null;
    }

    private static Object category(Context ctx) {
        Object o = tryCoui("COUIPreferenceCategory", ctx);
        if (o != null) {
            return o;
        }
        return tryNew("androidx.preference.PreferenceCategory", ctx);
    }

    private static Object tryNew(String className, Context ctx) {
        try {
            Class<?> c = Class.forName(className, false, ctx.getClassLoader());
            try {
                return c.getConstructor(Context.class).newInstance(ctx);
            } catch (NoSuchMethodException ignored) {
            }
            try {
                return c.getConstructor(Context.class, AttributeSet.class).newInstance(ctx, null);
            } catch (NoSuchMethodException ignored) {
            }
            return c.getConstructor(Context.class, AttributeSet.class, int.class)
                    .newInstance(ctx, null, 0);
        } catch (Throwable t) {
            return null;
        }
    }

    // ======================= 反射小工具 =======================

    private static void ensureClasses(ClassLoader cl) throws Exception {
        if (clsPref != null) {
            return;
        }
        clsPref = Class.forName("androidx.preference.Preference", false, cl);
        clsGroup = Class.forName("androidx.preference.PreferenceGroup", false, cl);
        clsClickListener = Class.forName("androidx.preference.Preference$OnPreferenceClickListener", false, cl);
        try {
            clsChangeListener = Class.forName(
                    "androidx.preference.Preference$OnPreferenceChangeListener", false, cl);
        } catch (Throwable ignored) {
            clsChangeListener = null;
        }
    }

    private static Object screenOf(Object fragment) throws Exception {
        Class<?> fcc = Class.forName("androidx.preference.PreferenceFragmentCompat",
                false, fragment.getClass().getClassLoader());
        return fcc.getMethod("getPreferenceScreen").invoke(fragment);
    }

    private static void add(Object group, Object pref) throws Exception {
        if (group == null || pref == null) {
            return;
        }
        clsGroup.getMethod("addPreference", clsPref).invoke(group, pref);
    }

    private static Object find(Object screen, String key) {
        try {
            return clsGroup.getMethod("findPreference", CharSequence.class).invoke(screen, key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int preferenceCount(Object group) {
        try {
            return (Integer) clsGroup.getMethod("getPreferenceCount").invoke(group);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Object preferenceAt(Object group, int index) {
        try {
            return clsGroup.getMethod("getPreference", int.class).invoke(group, index);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void remove(Object group, Object pref) {
        try {
            clsGroup.getMethod("removePreference", clsPref).invoke(group, pref);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 这个页面是不是相册的主设置页。
     *
     * 先认类名（命中就直接算），类名不认识时退一步看内容：
     * 主设置页一定有「浏览」「同步与传输」这几个分类，用它们的 key 或标题认。
     * 认不出来就什么都不做，宁可这一版不显示，也不往隐私页/关于页里乱塞东西。
     */
    private static boolean shouldInject(Object fragment, Object screen) {
        String cn = fragment.getClass().getName();
        for (String f : FRAGMENTS) {
            if (f.equals(cn)) {
                return true;
            }
        }
        for (String k : MAIN_KEYS) {
            if (find(screen, k) != null) {
                return true;
            }
        }
        if (indexOfTitledAny(screen, ANCHOR_TITLES) >= 0) {
            return true;
        }
        Lg.w(GalleryDavEntry.TAG, "跳过非主设置页: " + cn);
        return false;
    }

    /**
     * 找插入位置：优先「浏览」分类的 key，其次按标题，最后放到「同步与传输」后面。
     * 都找不到返回 -1，走追加 + 末尾占位项摘除的老路。
     */
    private static int anchorIndex(Object screen) {
        int i = indexOfKey(screen, "pref_category_key_browser");
        if (i >= 0) {
            return i;
        }
        i = indexOfTitledAny(screen, ANCHOR_TITLES);
        if (i >= 0) {
            return i;
        }
        i = indexOfKey(screen, "pref_category_key_sending");
        if (i >= 0) {
            return i + 1;
        }
        return -1;
    }

    private static int indexOfKey(Object screen, String key) {
        int n = preferenceCount(screen);
        for (int i = 0; i < n; i++) {
            Object p = preferenceAt(screen, i);
            if (p != null && key.equals(str(p, "getKey"))) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfTitledAny(Object screen, String[] titles) {
        for (String t : titles) {
            int i = indexOfTitled(screen, t);
            if (i >= 0) {
                return i;
            }
        }
        return -1;
    }

    /** 找标题等于 title 的那一项（分组标题），找不到返回 -1。 */
    private static int indexOfTitled(Object screen, String title) {
        int n = preferenceCount(screen);
        for (int i = 0; i < n; i++) {
            Object p = preferenceAt(screen, i);
            if (p != null && title.equals(str(p, "getTitle").trim())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 插到指定位置。
     *
     * PreferenceGroup 只有 addPreference，而相册这些分组都带显式 order，
     * 直接 add 只会排到末尾（COUI 会按 order 排），所以这里把整层重新挂一遍，
     * 顺便把 order 重新编号成 0..n-1，确保插入位置在任何排序策略下都成立。
     */
    private static void insertAt(Object screen, Object pref, int index) throws Exception {
        int n = preferenceCount(screen);
        java.util.List<Object> all = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            Object p = preferenceAt(screen, i);
            if (p != null) {
                all.add(p);
            }
        }
        int at = Math.max(0, Math.min(index, all.size()));
        all.add(at, pref);
        for (Object p : all) {
            remove(screen, p);
        }
        for (int i = 0; i < all.size(); i++) {
            Object p = all.get(i);
            setOrder(p, i);
            // 单个失败不能让整块列表丢掉，逐项兜住
            try {
                add(screen, p);
            } catch (Throwable t) {
                Lg.e(GalleryDavEntry.TAG, "重新挂载设置项失败", t);
            }
        }
    }

    private static void setOrder(Object pref, int order) {
        try {
            pref.getClass().getMethod("setOrder", int.class).invoke(pref, order);
        } catch (Throwable ignored) {
        }
    }

    /** 反射读 Preference 的字符串型属性，读不到就给空串。 */
    private static String str(Object pref, String method) {
        if (pref == null) {
            return "";
        }
        try {
            Object v = pref.getClass().getMethod(method).invoke(pref);
            return v == null ? "" : String.valueOf(v);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 「云提供商」行右侧那格只有上下箭头图标，COUI 没留状态文本控件。
     * 这里在箭头左边补一个 TextView 显示当前提供商，样式贴近相册的右侧取值文字。
     */
    private static void decorateProviderRow(View row) {
        try {
            if (!isProviderRow(row) || !(row instanceof ViewGroup)) {
                return;
            }
            ViewGroup root = (ViewGroup) row;
            if (root.findViewWithTag("gdav_provider_label") != null) {
                return;
            }
            View arrow = findByIdName(root, "widget_frame");
            if (arrow == null || arrow.getParent() != root) {
                Diag.log(row.getContext(), "provider-label-err", "widget_frame 不在根节点下");
                return;
            }
            TextView label = new TextView(row.getContext());
            label.setTag("gdav_provider_label");
            label.setText("WebDAV");
            label.setTextSize(14f);
            label.setTextColor(0xFF8A8F99);
            label.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER_VERTICAL;
            lp.rightMargin = dp(row.getContext(), 10);
            root.addView(label, root.indexOfChild(arrow), lp);
        } catch (Throwable t) {
            Diag.log(row.getContext(), "provider-label-err", String.valueOf(t));
        }
    }

    /** 按资源 id 名递归找 view（COUI 的 id 名是稳定的，比数字 id 好认）。 */
    private static View findByIdName(View v, String name) {
        if (v == null) {
            return null;
        }
        int id = v.getId();
        if (id != -1) {
            try {
                if (name.equals(v.getResources().getResourceEntryName(id))) {
                    return v;
                }
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByIdName(g.getChildAt(i), name);
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    private static String treeDump(Object screen) {
        StringBuilder sb = new StringBuilder("screen:");
        int n = preferenceCount(screen);
        for (int i = 0; i < n; i++) {
            Object p = preferenceAt(screen, i);
            if (p == null) {
                continue;
            }
            sb.append('\n').append(i).append(' ')
                    .append(p.getClass().getName())
                    .append(" key=").append(str(p, "getKey"))
                    .append(" title=").append(str(p, "getTitle"))
                    .append(" summary=").append(str(p, "getSummary"))
                    .append(" vis=").append(str(p, "isVisible"))
                    .append(" order=").append(str(p, "getOrder"));
        }
        return sb.toString();
    }

    private static void title(Object pref, String text) {
        try {
            pref.getClass().getMethod("setTitle", CharSequence.class).invoke(pref, text);
        } catch (Throwable ignored) {
        }
    }

    /** 第二行的当前值。统一走 summary，不再用 COUI 的右侧 setValue（长 URL 会撑破布局）。 */
    private static void summary(Object pref, String text) {
        if (pref == null) {
            return;
        }
        try {
            pref.getClass().getMethod("setSummary", CharSequence.class).invoke(pref, text);
        } catch (Throwable ignored) {
        }
    }

    private static void key(Object pref, String key) {
        try {
            pref.getClass().getMethod("setKey", String.class).invoke(pref, key);
        } catch (Throwable ignored) {
        }
    }

    private static void click(final Context ctx, Object pref, final Runnable action) {
        if (pref == null) {
            return;
        }
        try {
            Object listener = Proxy.newProxyInstance(
                    clsClickListener.getClassLoader(),
                    new Class<?>[]{clsClickListener},
                    (proxy, method, args) -> {
                        if ("onPreferenceClick".equals(method.getName())) {
                            try {
                                action.run();
                            } catch (Throwable t) {
                                Lg.e(GalleryDavEntry.TAG, "设置项动作异常", t);
                            }
                            clearSelection(ctx);
                            return Boolean.TRUE;
                        }
                        return null;
                    });
            pref.getClass().getMethod("setOnPreferenceClickListener", clsClickListener)
                    .invoke(pref, listener);
        } catch (Throwable t) {
            Lg.e(GalleryDavEntry.TAG, "绑定点击事件失败", t);
        }
    }

    /**
     * 清掉 RecyclerView 里残留的选中/按下态。
     *
     * COUI 的设置项在弹窗抢走焦点后会保持 activated，表现为"上一项一直灰着"。
     * 这里不管点的是哪一项，统一把整棵树的状态复位。
     */
    private static void clearSelection(final Context ctx) {
        try {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    if (!(ctx instanceof android.app.Activity)) {
                        return;
                    }
                    View root = ((android.app.Activity) ctx).getWindow().getDecorView();
                    resetStates(root, 0);
                } catch (Throwable ignored) {
                }
            }, 120);
        } catch (Throwable ignored) {
        }
    }

    private static void resetStates(View v, int depth) {
        if (v == null || depth > 24) {
            return;
        }
        try {
            v.setPressed(false);
            v.setSelected(false);
            v.setActivated(false);
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                resetStates(g.getChildAt(i), depth + 1);
            }
        }
    }

    // ======================= 云提供商（第二页） =======================

    private static boolean isProviderRow(View row) {
        TextView t = findTitleText(row, 0);
        return t != null && t.getText() != null
                && "云提供商".equals(t.getText().toString().trim());
    }

    /** 点右侧值：切换提供商。现在只有 WebDAV，其它先占位。 */
    private static void showProviderPicker(final Context ctx, final Cfg cfg) {
        if (ctx == null) {
            return;
        }
        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        int pad = dp(ctx, 20);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, dp(ctx, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(ctx, 16));
        box.setBackground(bg);

        TextView title = new TextView(ctx);
        title.setText("云提供商");
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF111111);
        box.addView(title, matchWrap());

        TextView webdav = new TextView(ctx);
        webdav.setText("WebDAV");
        webdav.setTextSize(16f);
        webdav.setTextColor(0xFF0D47A1);
        webdav.setPadding(dp(ctx, 0), dp(ctx, 14), dp(ctx, 0), dp(ctx, 8));
        webdav.setOnClickListener(v -> {
            providerId = "webdav";
            dialog.dismiss();
            toast(ctx, "当前提供商：WebDAV");
        });
        box.addView(webdav, matchWrap());

        TextView soon = new TextView(ctx);
        soon.setText("更多提供商即将支持");
        soon.setTextSize(13f);
        soon.setTextColor(0xFF9AA0A6);
        soon.setPadding(dp(ctx, 0), dp(ctx, 2), dp(ctx, 0), dp(ctx, 6));
        box.addView(soon, matchWrap());

        TextView cancel = new TextView(ctx);
        cancel.setText("取消");
        cancel.setTextSize(15f);
        cancel.setTextColor(0xFF6B7280);
        cancel.setPadding(dp(ctx, 0), dp(ctx, 12), dp(ctx, 4), dp(ctx, 4));
        cancel.setGravity(Gravity.END);
        cancel.setOnClickListener(v -> dialog.dismiss());
        box.addView(cancel, matchWrap());

        dialog.setContentView(box);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int maxWidth = Math.min(dm.widthPixels - dp(ctx, 48), dp(ctx, 400));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = maxWidth;
            lp.height = (int) (dm.heightPixels * 0.92f);
            lp.gravity = Gravity.CENTER;
            window.setAttributes(lp);
        }
        dialog.setOnDismissListener(d -> clearSelection(ctx));
        dialog.show();
    }

    /** 第二页：列表样式与相册设置页一致（同样的底色、圆角卡片、两行文本）。 */
    private static void openProviderPage(final Context ctx, final Cfg cfg) {
        if (ctx == null || cfg == null) {
            return;
        }
        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int bgColor = themeColor(ctx, android.R.attr.colorBackground, 0xFFF2F3F5);
        final int cardColor = themeColor(ctx, android.R.attr.colorBackgroundFloating, 0xFFFFFFFF);
        final int textColor = themeColor(ctx, android.R.attr.textColorPrimary, 0xFF111111);
        final int subColor = themeColor(ctx, android.R.attr.textColorSecondary, 0xFF9AA0A6);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bgColor);
        root.setPadding(0, statusBarHeight(ctx), 0, 0);

        // 顶栏：白圆返回按钮 + 标题，跟「相册云服务」二级页同一套尺寸
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(ctx, 12), 0, dp(ctx, 16), 0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 56));

        FrameLayout backBox = new FrameLayout(ctx);
        GradientDrawable backCircle = new GradientDrawable();
        backCircle.setColor(0xFFFFFFFF);
        backCircle.setCornerRadius(dp(ctx, 20));
        backBox.setBackground(backCircle);
        BackArrow back = new BackArrow(ctx, textColor);
        backBox.addView(back, new FrameLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18), Gravity.CENTER));
        bar.addView(backBox, new LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40)));

        TextView title = new TextView(ctx);
        title.setText("云提供商");
        title.setTextSize(20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(textColor);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = dp(ctx, 12);
        bar.addView(title, titleLp);
        root.addView(bar, barLp);

        // 列表区
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 16));
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(ctx, 20), dp(ctx, 20), dp(ctx, 20), 0);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(cardColor);
        cardBg.setCornerRadius(dp(ctx, 20));
        card.setBackground(cardBg);

        CloudIcon icon = new CloudIcon(ctx);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(ctx, 64), dp(ctx, 64));
        iconLp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(icon, iconLp);

        TextView name = new TextView(ctx);
        name.setText("WebDAV/云盘");
        name.setTextSize(17f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(textColor);
        name.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nameLp = matchWrap();
        nameLp.topMargin = dp(ctx, 12);
        nameLp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(name, nameLp);

        TextView desc = new TextView(ctx);
        desc.setText("连接你自己的 WebDAV/云盘，照片和视频同步到云端，随时取回本地");
        desc.setTextSize(13f);
        desc.setTextColor(subColor);
        desc.setGravity(Gravity.CENTER);
        desc.setLineSpacing(dp(ctx, 2), 1f);
        LinearLayout.LayoutParams descLp = matchWrap();
        descLp.topMargin = dp(ctx, 6);
        descLp.leftMargin = dp(ctx, 6);
        descLp.rightMargin = dp(ctx, 6);
        card.addView(desc, descLp);

        View divider = new View(ctx);
        divider.setBackgroundColor(0x14000000);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 1) / 2));
        divLp.topMargin = dp(ctx, 18);
        card.addView(divider, divLp);

        // 连接列表：一条连接一行，账本互相独立；点行进编辑，最后一行是新增
        java.util.List<Prefs.Conn> conns = Prefs.connections(ctx);
        final String curId = Prefs.currentId(ctx);
        for (Prefs.Conn conn : conns) {
            addConnRow(ctx, card, conn, conn.id.equals(curId), dialog);
        }
        addNewConnRow(ctx, card, dialog);
        list.addView(card, matchWrap());

        backBox.setOnClickListener(v -> dialog.dismiss());
        dialog.setContentView(root);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            // 铺满整屏（含状态栏区域），由 root 的 padding 补状态栏高度，标题才不会被顶太低
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(bgColor);
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
        }
        dialog.setOnDismissListener(d -> clearSelection(ctx));
        dialog.show();
    }

    /** 二级页里一条连接：备注 + 地址·账号，当前那条带「当前」标记。 */
    private static void addConnRow(final Context ctx, LinearLayout card, final Prefs.Conn conn,
                                   boolean isCurrent, final Dialog dialog) {
        final int textColor = themeColor(ctx, android.R.attr.textColorPrimary, 0xFF111111);
        final int subColor = themeColor(ctx, android.R.attr.textColorSecondary, 0xFF9AA0A6);

        View sep = new View(ctx);
        sep.setBackgroundColor(0x14000000);
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 1) / 2));
        card.addView(sep, sepLp);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(ctx, 16), 0, dp(ctx, 16));

        LinearLayout rowText = new LinearLayout(ctx);
        rowText.setOrientation(LinearLayout.VERTICAL);
        TextView rowTitle = new TextView(ctx);
        rowTitle.setText(isCurrent ? conn.label() + " · 当前" : conn.label());
        rowTitle.setTextSize(16f);
        rowTitle.setTextColor(textColor);
        rowTitle.setSingleLine(true);
        rowTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        rowText.addView(rowTitle, matchWrap());

        TextView sub = new TextView(ctx);
        sub.setText(providerSummary(conn));
        sub.setTextSize(13f);
        sub.setTextColor(subColor);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = dp(ctx, 3);
        rowText.addView(sub, subLp);
        row.addView(rowText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View chevron = new BackArrow(ctx, subColor);
        chevron.setRotation(180f);
        row.addView(chevron, new LinearLayout.LayoutParams(dp(ctx, 16), dp(ctx, 16)));
        row.setOnClickListener(v -> askWebDavConfig(ctx, conn, () -> {
            refreshProviderEntries(ctx, true);
            dialog.dismiss();
            openProviderPage(ctx, Cfg.load(ctx));
        }));
        card.addView(row, matchWrap());
    }

    /** 二级页最后一行：新增连接（独立账本，保存后可在首页下拉里切换）。 */
    private static void addNewConnRow(final Context ctx, LinearLayout card, final Dialog dialog) {
        final int textColor = themeColor(ctx, android.R.attr.textColorPrimary, 0xFF111111);
        final int subColor = themeColor(ctx, android.R.attr.textColorSecondary, 0xFF9AA0A6);

        View sep = new View(ctx);
        sep.setBackgroundColor(0x14000000);
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 1) / 2));
        card.addView(sep, sepLp);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(ctx, 16), 0, dp(ctx, 16));

        LinearLayout rowText = new LinearLayout(ctx);
        rowText.setOrientation(LinearLayout.VERTICAL);
        TextView rowTitle = new TextView(ctx);
        rowTitle.setText("添加 WebDAV 连接");
        rowTitle.setTextSize(16f);
        rowTitle.setTextColor(textColor);
        rowText.addView(rowTitle, matchWrap());

        TextView sub = new TextView(ctx);
        sub.setText("新建一条连接，账本与其它连接互相独立");
        sub.setTextSize(13f);
        sub.setTextColor(subColor);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = dp(ctx, 3);
        rowText.addView(sub, subLp);
        row.addView(rowText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView plus = new TextView(ctx);
        plus.setText("+");
        plus.setTextSize(20f);
        plus.setTextColor(subColor);
        row.addView(plus);

        row.setOnClickListener(v -> {
            Prefs.Conn nc = new Prefs.Conn();
            nc.id = Prefs.newConnId(ctx);
            nc.name = "";
            nc.root = "/GalleryDav";
            askWebDavConfig(ctx, nc, () -> {
                refreshProviderEntries(ctx, true);
                dialog.dismiss();
                openProviderPage(ctx, Cfg.load(ctx));
            });
        });
        card.addView(row, matchWrap());
    }

    private static String providerSummary(Prefs.Conn conn) {
        if (conn == null) {
            return "";
        }
        String url = conn.url == null ? "" : conn.url.trim();
        if (url.isEmpty()) {
            return "未配置，点击填写";
        }
        String user = conn.user == null ? "" : conn.user.trim();
        return user.isEmpty() ? url : url + " · " + user;
    }

    private static String backupAlbumsSummary(Context ctx) {
        Set<String> selected = Prefs.backupAlbumKeys(ctx);
        return selected == null ? "全部相册" : "已选 " + selected.size() + " 个相册";
    }

    private static String deletionSummary(Context ctx) {
        return Prefs.hasBackupAlbumFilter(ctx) ? "已指定备份相册，同步删除已暂停" : "本地删除会同步删除云端";
    }

    private static void loadBackupAlbums(Context ctx, Object pref, Object modePref) {
        toast(ctx, "正在读取相册…");
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Map<String, String> albums;
            try {
                albums = SyncEngine.listBackupAlbums(ctx);
            } catch (RuntimeException e) {
                main.post(() -> toast(ctx, "读取本地相册失败"));
                return;
            }
            main.post(() -> {
                if (ctx instanceof android.app.Activity activity
                        && (activity.isFinishing() || activity.isDestroyed())) {
                    return;
                }
                try {
                    showBackupAlbums(ctx, pref, modePref, albums);
                } catch (WindowManager.BadTokenException ignored) {
                    // 读取期间离开了设置页。
                }
            });
        }, "gdav-backup-albums").start();
    }

    private static void showBackupAlbums(Context ctx, Object pref, Object modePref, Map<String, String> albums) {
        Set<String> saved = Prefs.backupAlbumKeys(ctx);
        if (saved != null) {
            for (String key : saved) {
                int prefixEnd = key.indexOf(':');
                String label = key.substring(prefixEnd + 1);
                albums.putIfAbsent(key, (label.isEmpty() ? "其他相册" : label) + "（当前不可见）");
            }
        }
        List<String> keys = new ArrayList<>(albums.keySet());
        List<String> labels = new ArrayList<>(albums.values());

        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(ctx, 20);
        panel.setPadding(padding, padding, padding, dp(ctx, 12));
        GradientDrawable background = new GradientDrawable();
        background.setColor(themeColor(ctx, android.R.attr.colorBackground, 0xFFFFFFFF));
        background.setCornerRadius(dp(ctx, 16));
        panel.setBackground(background);

        TextView heading = new TextView(ctx);
        heading.setText("备份相册");
        heading.setTextSize(18f);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(heading, matchWrap());

        CheckBox all = new CheckBox(ctx);
        all.setText("全部相册");
        all.setChecked(saved == null);
        panel.addView(all, matchWrap());

        TextView hint = new TextView(ctx);
        hint.setText(keys.isEmpty() ? "暂未读取到本地相册" : "指定相册仅影响上传，并暂停同步删除");
        panel.addView(hint, matchWrap());

        ListView list = new ListView(ctx);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        list.setAdapter(new ArrayAdapter<>(ctx, android.R.layout.simple_list_item_multiple_choice, labels));
        if (saved != null) {
            for (int i = 0; i < keys.size(); i++) {
                list.setItemChecked(i, saved.contains(keys.get(i)));
            }
        }
        int maxHeight = Math.min(dp(ctx, 320), ctx.getResources().getDisplayMetrics().heightPixels / 2);
        panel.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(maxHeight, dp(ctx, Math.min(keys.size(), 8) * 55))));
        list.setEnabled(!all.isChecked());
        list.setAlpha(all.isChecked() ? 0.45f : 1f);
        all.setOnCheckedChangeListener((button, checked) -> {
            list.setEnabled(!checked);
            list.setAlpha(checked ? 0.45f : 1f);
        });
        all.setEnabled(!keys.isEmpty() || saved != null);

        LinearLayout buttons = new LinearLayout(ctx);
        buttons.setGravity(Gravity.END);
        TextView cancel = new TextView(ctx);
        cancel.setText("取消");
        cancel.setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12));
        buttons.addView(cancel);
        TextView save = new TextView(ctx);
        save.setText("保存");
        save.setTypeface(Typeface.DEFAULT_BOLD);
        save.setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12));
        buttons.addView(save);
        panel.addView(buttons, matchWrap());

        cancel.setOnClickListener(v -> dialog.dismiss());
        save.setOnClickListener(v -> {
            Set<String> selection = null;
            if (!all.isChecked()) {
                selection = new HashSet<>();
                for (int i = 0; i < keys.size(); i++) {
                    if (list.isItemChecked(i)) {
                        selection.add(keys.get(i));
                    }
                }
                if (selection.isEmpty()) {
                    toast(ctx, "至少选择一个相册，或恢复全部相册");
                    return;
                }
            }
            Prefs.setBackupAlbumKeys(ctx, selection);
            summary(pref, backupAlbumsSummary(ctx));
            summary(modePref, deletionSummary(ctx));
            dialog.dismiss();
            toast(ctx, "备份相册已保存，下次上传生效");
        });
        dialog.setContentView(panel);
        dialog.setOnDismissListener(d -> clearSelection(ctx));
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0));
            int width = Math.min(ctx.getResources().getDisplayMetrics().widthPixels - dp(ctx, 48), dp(ctx, 420));
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /** 单条连接配置：备注 + 地址 / 账号 / 密码 / 根目录 / 证书，多连接时可在此删除。 */
    private static void askWebDavConfig(final Context ctx, final Prefs.Conn conn, final Runnable onSaved) {
        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        int pad = dp(ctx, 20);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, dp(ctx, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(ctx, 16));
        box.setBackground(bg);

        TextView title = new TextView(ctx);
        title.setText("WebDAV 连接");
        title.setTextSize(17f);
        title.setTextColor(0xFF111111);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title, matchWrap());

        final EditText eName = configField(ctx, box, "备注", "例如：家里 NAS / 123云盘", conn.name, false, pad);
        final EditText eUrl = configField(ctx, box, "服务器地址", "https://dav.example.com/dav", conn.url, false, pad);
        final EditText eUser = configField(ctx, box, "账号", "用户名", conn.user, false, pad);
        final EditText ePass = configField(ctx, box, "密码", "密码", conn.pass, true, pad);
        final EditText eRoot = configField(ctx, box, "远端根目录", "/GalleryDav", conn.root, false, pad);

        final android.widget.CheckBox eInsecure = new android.widget.CheckBox(ctx);
        eInsecure.setText("忽略证书校验（自签证书 / 内网 NAS）");
        eInsecure.setTextSize(13f);
        eInsecure.setTextColor(0xFF374151);
        eInsecure.setChecked(conn.insecure);
        LinearLayout.LayoutParams insecureLp = matchWrap();
        insecureLp.topMargin = dp(ctx, 14);
        box.addView(eInsecure, insecureLp);

        LinearLayout buttons = new LinearLayout(ctx);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(ctx, 14);

        // 多连接时才给删除入口；只剩一条时不显示，避免把唯一连接删掉
        TextView del = new TextView(ctx);
        del.setText("删除此连接");
        del.setTextSize(14f);
        del.setTextColor(0xFFC62828);
        del.setPadding(dp(ctx, 2), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8));

        TextView cancel = new TextView(ctx);
        cancel.setText("取消");
        cancel.setTextSize(15f);
        cancel.setTextColor(0xFF6B7280);
        cancel.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));

        TextView ok = new TextView(ctx);
        ok.setText("保存");
        ok.setTextSize(15f);
        ok.setTypeface(Typeface.DEFAULT_BOLD);
        ok.setTextColor(0xFF0D47A1);
        ok.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 4), dp(ctx, 8));

        // 已存在的连接才给删除入口（列表里只剩一条时也照样能删，删完会补一条空的默认连接）；
        // 新建的空表单还没有落库，不显示删除，免得删了不存在的东西
        boolean exists = false;
        for (Prefs.Conn x : Prefs.connections(ctx)) {
            if (x.id.equals(conn.id)) {
                exists = true;
                break;
            }
        }
        if (exists) {
            buttons.addView(del);
        }
        LinearLayout spacer = new LinearLayout(ctx);
        buttons.addView(spacer, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(cancel);
        buttons.addView(ok);
        box.addView(buttons, btnLp);

        MaxScroll scroll = new MaxScroll(ctx, (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.78f));
        scroll.setClipToPadding(false);
        scroll.addView(box);

        // 卡片默认在屏幕正中；输入法弹出时把底部让出来，卡片自动上抬，不遮住正在编辑的框
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int maxWidth = Math.min(dm.widthPixels - dp(ctx, 48), dp(ctx, 420));
        final FrameLayout holder = new FrameLayout(ctx);
        holder.setBackgroundColor(0x00000000);
        FrameLayout.LayoutParams sLp = new FrameLayout.LayoutParams(
                maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.gravity = Gravity.CENTER;
        holder.addView(scroll, sLp);
        if (Build.VERSION.SDK_INT >= 30) {
            holder.setOnApplyWindowInsetsListener((v, insets) -> {
                int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                int top = Math.max(dp(ctx, 16), insets.getInsets(WindowInsets.Type.statusBars()).top);
                int bottom = Math.max(dp(ctx, 16), Math.max(ime,
                        insets.getInsets(WindowInsets.Type.navigationBars()).bottom));
                v.setPadding(0, top, 0, bottom);
                // 让出键盘后可用高度变小，内容上限跟着收，超出就滚起来
                int avail = dm.heightPixels - top - Math.max(dp(ctx, 16), ime);
                scroll.setMaxH(Math.min((int) (dm.heightPixels * 0.78f), avail));
                return insets;
            });
        }
        dialog.setContentView(holder);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            // 用系统 dim 层做遮罩：它盖的是整个显示区域，状态栏也会一起暗下来
            window.setDimAmount(0.4f);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.MATCH_PARENT;
            lp.gravity = Gravity.CENTER;
            window.setAttributes(lp);
            // 窗口本身不随输入法缩放（否则部分 ROM 会直接不弹键盘），上下避让由 ime insets 的 padding 完成
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        }

        cancel.setOnClickListener(v -> dialog.dismiss());
        del.setOnClickListener(v -> askDeleteConn(ctx, conn, dialog, onSaved));
        ok.setOnClickListener(v -> {
            conn.name = eName.getText().toString().trim();
            conn.url = eUrl.getText().toString().trim();
            conn.user = eUser.getText().toString().trim();
            conn.pass = ePass.getText().toString().trim();
            String root = eRoot.getText().toString().trim();
            conn.root = root.isEmpty() ? "/GalleryDav" : root;
            conn.insecure = eInsecure.isChecked();
            Prefs.saveConn(ctx, conn);
            dialog.dismiss();
            if (onSaved != null) {
                onSaved.run();
            }
            toast(ctx, "已保存「" + conn.label() + "」");
        });
        dialog.setOnDismissListener(d -> clearSelection(ctx));
        dialog.show();
    }

    /**
     * 删除连接的确认框：说清楚删的是哪条、列表会怎样，并让用户决定
     * 要不要把这条连接的账本数据库一起清掉。
     */
    private static void askDeleteConn(final Context ctx, final Prefs.Conn conn,
                                      final Dialog parent, final Runnable onSaved) {
        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        int pad = dp(ctx, 20);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, dp(ctx, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(ctx, 16));
        box.setBackground(bg);

        TextView title = new TextView(ctx);
        title.setText("删除连接");
        title.setTextSize(17f);
        title.setTextColor(0xFF111111);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title, matchWrap());

        TextView body = new TextView(ctx);
        body.setText("将从「云提供商」列表里移除「" + conn.label() + "」。\n"
                + "账本数据库默认保留：以后重建同一条连接，已经传过的照片不会重传。");
        body.setTextSize(13f);
        body.setTextColor(0xFF6B7280);
        body.setLineSpacing(0f, 1.25f);
        LinearLayout.LayoutParams bodyLp = matchWrap();
        bodyLp.topMargin = dp(ctx, 10);
        box.addView(body, bodyLp);

        final android.widget.CheckBox wipe = new android.widget.CheckBox(ctx);
        wipe.setText("同时删除这条连接的账本数据库（已传记录会清空）");
        wipe.setTextSize(13f);
        wipe.setTextColor(0xFF374151);
        wipe.setChecked(false);
        LinearLayout.LayoutParams wipeLp = matchWrap();
        wipeLp.topMargin = dp(ctx, 14);
        box.addView(wipe, wipeLp);

        LinearLayout buttons = new LinearLayout(ctx);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        LinearLayout.LayoutParams btnLp = matchWrap();
        btnLp.topMargin = dp(ctx, 14);

        TextView cancel = new TextView(ctx);
        cancel.setText("取消");
        cancel.setTextSize(15f);
        cancel.setTextColor(0xFF6B7280);
        cancel.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));

        TextView ok = new TextView(ctx);
        ok.setText("删除");
        ok.setTextSize(15f);
        ok.setTypeface(Typeface.DEFAULT_BOLD);
        ok.setTextColor(0xFFC62828);
        ok.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 4), dp(ctx, 8));

        buttons.addView(cancel);
        buttons.addView(ok);
        box.addView(buttons, btnLp);

        // 窗口给足高度、卡片自己垂直居中：窗口按 WRAP 算时底部按钮会落到窗口外，点不动
        FrameLayout holder = new FrameLayout(ctx);
        FrameLayout.LayoutParams hLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.gravity = Gravity.CENTER;
        holder.addView(box, hLp);
        dialog.setContentView(holder);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            // 和配置对话框一致：系统 dim 层压暗，状态栏也一起变暗
            window.setDimAmount(0.4f);
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int maxWidth = Math.min(dm.widthPixels - dp(ctx, 48), dp(ctx, 400));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = maxWidth;
            lp.height = (int) (dm.heightPixels * 0.92f);
            lp.gravity = Gravity.CENTER;
            window.setAttributes(lp);
        }

        cancel.setOnClickListener(v -> dialog.dismiss());
        ok.setOnClickListener(v -> {
            final boolean wipeDb = wipe.isChecked();
            final boolean wasCurrent = conn.id.equals(Prefs.currentId(ctx));
            final int left = Prefs.connections(ctx).size();
            Prefs.deleteConn(ctx, conn.id);
            if (wasCurrent) {
                SyncDaemon.switchConnection();
            }
            if (wipeDb) {
                // 给正在跑的那一轮一点时间收手，再删库文件
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> com.muort.gallerydav.sync.Ledger.deleteDb(ctx, conn.id), 1200L);
            }
            dialog.dismiss();
            parent.dismiss();
            String tail = wipeDb ? "，账本已清空" : "，账本已保留";
            if (left <= 1) {
                tail += "；已新建一条空的 WebDAV 连接";
            }
            toast(ctx, "已删除「" + conn.label() + "」" + tail);
            if (onSaved != null) {
                onSaved.run();
            }
        });
        dialog.setOnDismissListener(d -> clearSelection(ctx));
        dialog.show();
    }

    /** 高度封顶的 ScrollView：内容再多也不会把窗口顶出屏幕，底部按钮始终能滚到。 */
    static final class MaxScroll extends ScrollView {
        private int maxH;

        MaxScroll(Context c, int maxH) {
            super(c);
            this.maxH = maxH;
        }

        void setMaxH(int h) {
            if (h > 0 && h != maxH) {
                maxH = h;
                requestLayout();
            }
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int size = MeasureSpec.getSize(heightSpec);
            if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED && size > maxH) {
                heightSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private static EditText configField(Context ctx, LinearLayout box, String label, String hint,
                                        String value, boolean password, int pad) {
        TextView labelView = new TextView(ctx);
        labelView.setText(label);
        labelView.setTextSize(12f);
        labelView.setTextColor(0xFF6B7280);
        LinearLayout.LayoutParams labelLp = matchWrap();
        labelLp.topMargin = dp(ctx, 10);
        box.addView(labelView, labelLp);

        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setTextColor(0xFF111111);
        et.setHintTextColor(0xFF9AA0A6);
        et.setTextSize(14f);
        et.setGravity(Gravity.CENTER_VERTICAL);
        if (value != null) {
            et.setText(value);
            et.setSelection(value.length());
        }
        GradientDrawable editBg = new GradientDrawable();
        editBg.setColor(0xFFF3F4F6);
        editBg.setCornerRadius(dp(ctx, 10));
        editBg.setStroke(dp(ctx, 1), 0xFFD8DCE3);
        et.setBackground(editBg);

        final EyeDrawable eye = password ? new EyeDrawable(dp(ctx, 22), 0xFF6B7280) : null;
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            et.setCompoundDrawablePadding(dp(ctx, 8));
            et.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, eye, null);
            et.setPadding(dp(ctx, 12), 0, dp(ctx, 8), 0);
            et.setOnTouchListener((v, ev) -> {
                if (ev.getAction() == MotionEvent.ACTION_UP
                        && ev.getX() >= v.getWidth() - dp(ctx, 40)) {
                    boolean show = !eye.isOpen();
                    eye.setOpen(show);
                    et.setTypeface(Typeface.DEFAULT);
                    et.setInputType(InputType.TYPE_CLASS_TEXT
                            | (show ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                            : InputType.TYPE_TEXT_VARIATION_PASSWORD));
                    et.setSelection(et.getText().length());
                    v.performClick();
                    return true;
                }
                return false;
            });
        } else {
            et.setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0);
        }
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 44));
        etLp.topMargin = dp(ctx, 6);
        box.addView(et, etLp);
        return et;
    }

    /** 密码框右侧的眼睛：睁眼表示当前显示明文，加一斜线表示已隐藏。 */
    static final class EyeDrawable extends Drawable {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int size;
        private volatile boolean open = false;

        EyeDrawable(int size, int color) {
            this.size = size;
            p.setColor(color);
            p.setStrokeWidth(size / 13f);
        }

        boolean isOpen() {
            return open;
        }

        void setOpen(boolean v) {
            open = v;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float cx = b.centerX();
            float cy = b.centerY();
            float rx = size * 0.42f;
            float ry = size * 0.30f;
            path.reset();
            path.moveTo(cx - rx, cy);
            path.quadTo(cx, cy - ry * 1.55f, cx + rx, cy);
            path.quadTo(cx, cy + ry * 1.55f, cx - rx, cy);
            p.setStyle(Paint.Style.STROKE);
            canvas.drawPath(path, p);
            if (open) {
                p.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, size * 0.11f, p);
            } else {
                p.setStyle(Paint.Style.STROKE);
                canvas.drawLine(cx - rx * 0.95f, cy + ry * 1.1f,
                        cx + rx * 0.95f, cy - ry * 1.1f, p);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            p.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            p.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }
    }

    private static int statusBarHeight(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) {
                return ctx.getResources().getDimensionPixelSize(id);
            }
        } catch (Throwable ignored) {
        }
        return dp(ctx, 24);
    }

    /** 取主题色（深色/浅色自动适配），取不到用 fallback。 */
    private static int themeColor(Context ctx, int attr, int fallback) {
        try {
            android.util.TypedValue tv = new android.util.TypedValue();
            if (ctx.getTheme().resolveAttribute(attr, tv, true)) {
                if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT
                        && tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) {
                    return tv.data;
                }
                if (tv.resourceId != 0) {
                    return ctx.getResources().getColor(tv.resourceId, ctx.getTheme());
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    /** 「云提供商」页头部那张蓝色圆角小图（自绘云朵，不依赖相册资源）。 */
    static final class CloudIcon extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{0xFF5B8DEF, 0xFF9BC7FF});

        CloudIcon(Context c) {
            super(c);
            bg.setCornerRadius(dp(c, 16));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            bg.setBounds(0, 0, w, h);
            bg.draw(canvas);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            float r = w * 0.15f;
            canvas.drawCircle(w * 0.35f, h * 0.55f, r, paint);
            canvas.drawCircle(w * 0.52f, h * 0.46f, r * 1.35f, paint);
            canvas.drawCircle(w * 0.70f, h * 0.57f, r * 0.95f, paint);
            canvas.drawRoundRect(w * 0.30f, h * 0.50f, w * 0.74f, h * 0.72f, r * 0.55f, r * 0.55f, paint);
        }
    }

    /** 第二页顶栏的返回箭头（自绘，避免依赖相册资源）。 */
    static final class BackArrow extends View {
        private final android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final int color;

        BackArrow(Context c, int color) {
            super(c);
            this.color = color;
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            paint.setColor(color);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStrokeWidth(Math.max(2f, h * 0.055f));
            float cx = w * 0.62f;
            float cy = h * 0.5f;
            float a = h * 0.20f;
            canvas.drawLine(cx, cy - a, cx - a * 1.15f, cy, paint);
            canvas.drawLine(cx - a * 1.15f, cy, cx, cy + a, paint);
        }
    }

    // ======================= 自绘输入弹窗 =======================

    private static void askText(Context ctx, String titleText, String hint, String current,
                                Consumer<String> onOk) {
        askText(ctx, titleText, hint, current, onOk, false);
    }

    private static void askText(final Context ctx, String titleText, String hint, String current,
                                final Consumer<String> onOk, boolean password) {
        final Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int pad = dp(ctx, 20);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, dp(ctx, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(ctx, 16));
        box.setBackground(bg);

        TextView titleView = new TextView(ctx);
        titleView.setText(titleText);
        titleView.setTextSize(17f);
        titleView.setTextColor(0xFF111111);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(titleView, matchWrap());

        final EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setTextColor(0xFF111111);
        et.setHintTextColor(0xFF9AA0A6);
        et.setTextSize(15f);
        if (current != null) {
            et.setText(current);
            et.setSelection(current.length());
        }
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        GradientDrawable editBg = new GradientDrawable();
        editBg.setColor(0xFFF3F4F6);
        editBg.setCornerRadius(dp(ctx, 10));
        editBg.setStroke(dp(ctx, 1), 0xFFD8DCE3);
        et.setBackground(editBg);
        et.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etLp.topMargin = dp(ctx, 14);
        box.addView(et, etLp);

        LinearLayout buttons = new LinearLayout(ctx);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(ctx, 14);

        TextView cancel = new TextView(ctx);
        cancel.setText("取消");
        cancel.setTextSize(15f);
        cancel.setTextColor(0xFF6B7280);
        cancel.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));

        TextView ok = new TextView(ctx);
        ok.setText("保存");
        ok.setTextSize(15f);
        ok.setTypeface(Typeface.DEFAULT_BOLD);
        ok.setTextColor(0xFF0D47A1);
        ok.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 4), dp(ctx, 8));

        buttons.addView(cancel);
        buttons.addView(ok);
        box.addView(buttons, btnLp);

        dialog.setContentView(box);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int margin = dp(ctx, 24);
            int maxWidth = Math.min(dm.widthPixels - margin * 2, dp(ctx, 400));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = maxWidth;
            lp.height = (int) (dm.heightPixels * 0.92f);
            lp.gravity = Gravity.CENTER;
            window.setAttributes(lp);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        cancel.setOnClickListener(v -> dialog.dismiss());
        ok.setOnClickListener(v -> {
            String value = et.getText().toString().trim();
            dialog.dismiss();
            onOk.accept(value);
        });
        dialog.setOnDismissListener(d -> clearSelection(ctx));
        dialog.show();
        et.requestFocus();
    }

    private static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static String modeText(boolean sync) {
        return sync ? "开（本地删除会同步删除云端）" : "关（只备份，云端只增不删）";
    }

    private static void toast(Context ctx, String msg) {        try {
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    /** 配置镜像：注入时读一次，改动后整包写回相册私有 SharedPreferences。 */
    private static final class Cfg {
        String url = "";
        String user = "";
        String pass = "";
        String root = "/GalleryDav";
        boolean wifi = true;
        boolean charge = false;
        boolean videos = true;
        boolean enabled = false;
        boolean syncMode = false;
        boolean download = false;
        boolean insecure = false;
        String id = "c1";
        String name = "";
        String status = "";

        /** 显示名：备注优先，没备注显示 WebDAV。 */
        String label() {
            return name != null && !name.trim().isEmpty() ? name.trim() : "WebDAV";
        }

        static Cfg load(Context ctx) {
            Cfg c = new Cfg();
            Prefs.Conn conn = Prefs.current(ctx);
            c.id = conn.id;
            c.name = nz(conn.name);
            c.url = nz(conn.url);
            c.user = nz(conn.user);
            c.pass = nz(conn.pass);
            c.root = Prefs.normalizeRoot(conn.root);
            c.insecure = conn.insecure;
            c.wifi = Prefs.wifiOnly(ctx);
            c.charge = Prefs.chargeOnly(ctx);
            c.videos = Prefs.includeVideos(ctx);
            c.enabled = Prefs.enabled(ctx);
            c.syncMode = Prefs.syncMode(ctx);
            c.download = Prefs.download(ctx);
            c.status = nz(Prefs.lastUpload(ctx));
            return c;
        }

        void save(Context ctx) {
            Prefs.Conn conn = new Prefs.Conn();
            conn.id = id;
            conn.name = name;
            conn.url = url;
            conn.user = user;
            conn.pass = pass;
            conn.root = root;
            conn.insecure = insecure;
            Prefs.saveConn(ctx, conn);
            Prefs.setInsecureTls(ctx, insecure);
            sp(ctx).edit()
                    .putBoolean(Prefs.K_WIFI_ONLY, wifi)
                    .putBoolean(Prefs.K_CHARGE_ONLY, charge)
                    .putBoolean(Prefs.K_VIDEOS, videos)
                    .putBoolean(Prefs.K_ENABLED, enabled)
                    .apply();
            Prefs.setSyncMode(ctx, syncMode);
            Prefs.setDownload(ctx, download);
        }

        private static android.content.SharedPreferences sp(Context ctx) {
            return Prefs.sp(ctx);
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }
    }
}
