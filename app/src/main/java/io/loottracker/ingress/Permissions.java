package io.loottracker.ingress;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * 「开始使用」需要的那几项系统权限（M5-1）。
 *
 * <h3>为什么这四项一个都不能少</h3>
 * <ol>
 *   <li><b>通知</b>：抓屏必须是前台服务，前台服务必须挂通知；Android 13+ 不给通知权限
 *       时服务起不来（或被系统立刻干掉）。</li>
 *   <li><b>悬浮窗</b>：HUD 要盖在游戏上，没有这个权限 {@code addView} 直接抛异常。</li>
 *   <li><b>投屏</b>：抓不到画面就什么都做不了（每次重启手机都要重新授权，系统限制）。</li>
 *   <li><b>电池白名单</b>：国产 ROM（这台是 ColorOS）会杀后台前台服务，
 *       表现为「玩了半小时发现一条记录都没有」。这是实测踩过的坑。</li>
 * </ol>
 *
 * <p>每项都提供「检查」+「跳去开」两个动作，UI 只负责展示状态。</p>
 */
public final class Permissions {

    private Permissions() {
    }

    /** 通知权限是否可用（Android 13 以下默认可用）。 */
    public static boolean notificationsEnabled(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return context.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 是否已在系统里申请通知权限流程（用于「点了才申请」，避免一进来就弹）。 */
    public static void requestNotificationPermission(Activity activity, int requestCode) {
        if (activity == null || Build.VERSION.SDK_INT < 33) {
            return;
        }
        try {
            activity.requestPermissions(
                    new String[]{"android.permission.POST_NOTIFICATIONS"}, requestCode);
        } catch (Throwable ignored) {
            openAppNotificationSettings(activity);
        }
    }

    /** 悬浮窗权限。 */
    public static boolean overlayGranted(Context context) {
        try {
            return Settings.canDrawOverlays(context);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 跳系统「显示在其他应用上层」。 */
    public static void openOverlaySettings(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
        } catch (Throwable t) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Throwable ignored) {
                // 系统不支持就放弃，UI 会一直是「未开启」
            }
        }
    }

    /** 电池优化白名单。 */
    public static boolean batteryUnrestricted(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 跳「不优化电池使用」。 */
    public static void openBatterySettings(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
        } catch (Throwable t) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable ignored) {
                // 同上
            }
        }
    }

    /** 跳本应用的通知设置页。 */
    public static void openAppNotificationSettings(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
            activity.startActivity(intent);
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    /** 准备清单里「系统级项」是否全部就绪（投屏是每次会话单独授权，不计入）。 */
    public static boolean systemReady(Context context) {
        return notificationsEnabled(context) && overlayGranted(context) && batteryUnrestricted(context);
    }
}
