package io.loottracker.ingress;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 面板 ROI 的持久化（M1-6）。
 *
 * <p>为什么需要：写死的比例只在这台真机上验证过。换机型后跑一次
 * {@code -e auto calibrate_roi} 自校准，结果存这里，之后所有 OCR 自动用校准值，
 * 不用每次 adb 手输 roiSpec。</p>
 */
public final class RoiPrefs {

    private static final String FILE = "loot_roi";
    private static final String KEY_PANEL = "panel_regions";

    private RoiPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 当前生效的分区 ROI：校准过的优先，否则用 M0 在真机标定的默认值。 */
    public static String get(Context context) {
        String v = prefs(context).getString(KEY_PANEL, null);
        if (v == null || v.trim().isEmpty()) {
            return CaptureService.PANEL_ROI_REGIONS;
        }
        return v;
    }

    /** 是否已校准过（用于界面提示）。 */
    public static boolean hasCalibrated(Context context) {
        String v = prefs(context).getString(KEY_PANEL, null);
        return v != null && !v.trim().isEmpty();
    }

    /** 保存校准结果。 */
    public static void set(Context context, String spec) {
        prefs(context).edit().putString(KEY_PANEL, spec).apply();
    }

    /** 清掉校准，回到默认。 */
    public static void clear(Context context) {
        prefs(context).edit().remove(KEY_PANEL).apply();
    }
}
