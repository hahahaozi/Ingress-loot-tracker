package io.loottracker.ingress;

import android.app.Activity;
import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

/**
 * 「游戏在不在前台」的检测（M5-3）。两条后端，用户自己选：
 *
 * <h3>① 使用情况统计（默认）</h3>
 * 读系统记录的「哪个应用切到前台」事件流。权限是「使用情况访问」（特殊应用权限），
 * 提示温和、可随时撤销。延迟取决于轮询间隔（我们用 3 s），对「进游戏后开始采集」完全够。
 *
 * <h3>② 无障碍服务（可选）</h3>
 * 系统在窗口切换时**实时回调**，精度高、不需要轮询。代价是权限提示是
 * 「此服务可以查看屏幕内容并控制设备」，用户容易顾虑；而且被关掉时我们不会收到通知
 * （表现为「自动采集突然不灵」）。所以默认不开，留给愿意换精度的人。
 *
 * <h3>两条后端都拿不到结果时怎么办</h3>
 * {@link #currentForeground} 返回 {@code null}，调用方（采集服务）**必须按「在游戏里」处理**
 * ——否则一旦权限被撤销，采集会静默停摆，而用户完全不知道为什么没有记录。
 *
 * <p>无障碍实现**不读屏幕内容**（{@code canRetrieveWindowContent=false}），
 * 只要包名。这既够用，也让这项权限的语义尽可能窄。</p>
 */
public final class ForegroundWatcher {

    private static final String TAG = "M0_PROBE";

    public static final String MODE_USAGE = "usage";
    public static final String MODE_ACCESSIBILITY = "accessibility";
    public static final String MODE_OFF = "off";

    /** 使用情况统计的查询窗口：3 s 轮询，往回看 60 s 足够且不受隐私截断影响。 */
    private static final long QUERY_WINDOW_MS = 60_000L;

    /** 无障碍服务最近一次看到的窗口包名（由 {@link AccessibilityWatchService} 写入）。 */
    static volatile String accessiblePackage;

    private ForegroundWatcher() {
    }

    /** 当前检测方式的人话说明。 */
    public static String describeMode(Context context) {
        String mode = SettingsPrefs.gameDetectMode(context);
        if (MODE_OFF.equals(mode)) {
            return "关闭（采集常驻，不玩游戏时也耗电）";
        }
        if (MODE_ACCESSIBILITY.equals(mode)) {
            return "无障碍服务（实时；需要手动开启该服务）";
        }
        return "使用情况统计（推荐；需要「使用情况访问」权限）";
    }

    /** 该检测方式当前是否可用（权限/服务是否到位）。 */
    public static boolean ready(Context context) {
        String mode = SettingsPrefs.gameDetectMode(context);
        if (MODE_OFF.equals(mode)) {
            return true;
        }
        if (MODE_ACCESSIBILITY.equals(mode)) {
            return accessibilityEnabled(context);
        }
        return usageAccessGranted(context);
    }

    /**
     * 现在的前台包名。
     *
     * @return 包名；检测关闭、权限缺失、或暂时读不到时返回 {@code null}（调用方按「在游戏里」兜底）
     */
    public static String currentForeground(Context context) {
        if (context == null) {
            return null;
        }
        try {
            String mode = SettingsPrefs.gameDetectMode(context);
            if (MODE_OFF.equals(mode)) {
                return null;
            }
            if (MODE_ACCESSIBILITY.equals(mode)) {
                // 无障碍服务没被开启/没收到事件 → null（不暂停）
                return accessiblePackage;
            }
            return usageForeground(context);
        } catch (Throwable t) {
            Log.w(TAG, "foreground detect failed", t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 使用情况统计
    // ------------------------------------------------------------------

    /**
     * 是否有「使用情况访问」权限。
     *
     * <h3>为什么不能只看 appop</h3>
     * 标准写法是 {@code unsafeCheckOpNoThrow(OPSTR_GET_USAGE_STATS)} 等于 {@code MODE_ALLOWED}。
     * 但实测（2026-11-08，OnePlus / ColorOS）：用户在「设置 → 使用情况访问」里打开开关、
     * 列表里明明显示「允许」、详情页开关也显示「开启」，而 appop 仍然返回
     * <b>{@code MODE_DEFAULT}</b>（{@code cmd appops get} 显示 "No operations, default"）。
     * 只看 appop 会把「已授权」误判成「未授权」，界面上永远是 ⚠️。
     *
     * <p>所以改成**功能兜底**：appop 说 allowed 就直接信；否则试着真读一次事件——
     * 能读到就说明实际可用（窗口取 24 h，避免「刚开机还没用过任何 App」被误判）。</p>
     */
    public static boolean usageAccessGranted(Context context) {
        try {
            AppOpsManager ops = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            if (ops != null) {
                int mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(), context.getPackageName());
                if (mode == AppOpsManager.MODE_ALLOWED) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 落到功能探测
        }
        return canReadUsageEvents(context);
    }

    /** 能不能真的读到使用情况事件（比 appop 更接近「实际能不能用」）。 */
    private static boolean canReadUsageEvents(Context context) {
        try {
            UsageStatsManager usm =
                    (UsageStatsManager) context.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) {
                return false;
            }
            long now = System.currentTimeMillis();
            UsageEvents events = usm.queryEvents(now - 24L * 3600_000L, now);
            return events != null && events.hasNextEvent();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 跳「使用情况访问」设置页。 */
    public static void openUsageAccessSettings(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            activity.startActivity(intent);
        } catch (Throwable t) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored) {
                // 忽略
            }
        }
    }

    /** 从事件流里找最近一次「切到前台」的包名。 */
    private static String usageForeground(Context context) {
        UsageStatsManager usm =
                (UsageStatsManager) context.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        UsageEvents events = usm.queryEvents(now - QUERY_WINDOW_MS, now);
        if (events == null) {
            return null;
        }
        UsageEvents.Event e = new UsageEvents.Event();
        String last = null;
        long lastTs = 0;
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int type = e.getEventType();
            if (type != UsageEvents.Event.ACTIVITY_RESUMED
                    && type != UsageEvents.Event.MOVE_TO_FOREGROUND) {
                continue;
            }
            if (e.getTimeStamp() >= lastTs) {
                lastTs = e.getTimeStamp();
                last = e.getPackageName();
            }
        }
        return last;
    }

    // ------------------------------------------------------------------
    // 无障碍服务
    // ------------------------------------------------------------------

    /** 无障碍服务是否已被用户开启。 */
    public static boolean accessibilityEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) {
                return false;
            }
            String me = context.getPackageName() + "/" + AccessibilityWatchService.class.getName();
            String meShort = context.getPackageName() + "/." + AccessibilityWatchService.class.getSimpleName();
            return enabled.contains(me) || enabled.contains(meShort);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 跳无障碍设置页。 */
    public static void openAccessibilitySettings(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Throwable ignored) {
            // 忽略
        }
    }
}
