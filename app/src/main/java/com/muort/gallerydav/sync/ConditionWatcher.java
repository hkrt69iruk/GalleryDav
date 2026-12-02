package com.muort.gallerydav.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import com.muort.gallerydav.Prefs;

/**
 * 条件挂起：仅 Wi-Fi / 仅充电时如果条件不满足，不丢任务而是等条件恢复。
 *
 * 连上 Wi-Fi 或插上电源后回调 {@link SyncDaemon#onConditionRestored()} 立即补跑。
 * 全部注册在相册进程内（Manifest 里没有组件），一次触发后自动注销。
 */
final class ConditionWatcher {

    private static boolean armed;
    private static ConnectivityManager.NetworkCallback netCb;
    private static BroadcastReceiver powerRx;

    private ConditionWatcher() {
    }

    static synchronized void arm(final Context c) {
        if (armed) {
            return;
        }
        armed = true;
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                // 仅 Wi-Fi 时等 Wi-Fi 传输可用；否则只要有网（含开机后网络刚恢复）就补跑
                NetworkRequest.Builder b = new NetworkRequest.Builder();
                if (Prefs.wifiOnly(c)) {
                    b.addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
                } else {
                    b.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                }
                netCb = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        Diag.log(c, "cond", "网络已就绪，补跑同步");
                        fire(c);
                    }
                };
                cm.registerNetworkCallback(b.build(), netCb);
            }
        } catch (Throwable t) {
            Diag.log(c, "cond-err", "网络监听失败：" + t);
        }
        try {
            if (Prefs.chargeOnly(c)) {
                powerRx = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context ctx, Intent intent) {
                        Diag.log(c, "cond", "已充电，补跑同步");
                        fire(c);
                    }
                };
                c.registerReceiver(powerRx, new IntentFilter(Intent.ACTION_POWER_CONNECTED));
            }
        } catch (Throwable t) {
            Diag.log(c, "cond-err", "充电监听失败：" + t);
        }
        Diag.log(c, "cond", "条件不满足，已挂起（wifiOnly=" + Prefs.wifiOnly(c)
                + " chargeOnly=" + Prefs.chargeOnly(c) + "）");
    }

    static synchronized void disarm(Context c) {
        if (!armed) {
            return;
        }
        armed = false;
        try {
            if (netCb != null) {
                ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
                if (cm != null) {
                    cm.unregisterNetworkCallback(netCb);
                }
            }
        } catch (Throwable ignored) {
        }
        netCb = null;
        try {
            if (powerRx != null) {
                c.unregisterReceiver(powerRx);
            }
        } catch (Throwable ignored) {
        }
        powerRx = null;
    }

    private static void fire(Context c) {
        disarm(c);
        SyncDaemon.onConditionRestored();
    }
}
