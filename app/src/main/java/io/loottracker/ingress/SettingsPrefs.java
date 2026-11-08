package io.loottracker.ingress;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 用户设置（M2-B）的持久化。
 *
 * <p>为什么要有这一层：M1 里这些值全是写死的常量——归组的簇间隔/会话空档、
 * HUD 最多显示几件、数据保留多久。实战中它们需要按玩家习惯和门群密度调，
 * 不然换一种打法就得改代码重打包。</p>
 *
 * <p>取值都会做一次**合法区间夹紧**，因为设置页是自由输入，脏值不能让归组崩掉。</p>
 */
public final class SettingsPrefs {

    private static final String FILE = "loot_settings";

    private static final String KEY_CLUSTER_GAP = "cluster_gap_ms";
    private static final String KEY_SESSION_GAP = "session_gap_ms";
    private static final String KEY_HUD_MAX_ITEMS = "hud_max_items";
    private static final String KEY_RETENTION_DAYS = "retention_days";
    private static final String KEY_AUTO_RECORD_GLYPH = "auto_record_on_glyph";
    private static final String KEY_RECORD_INTERVAL = "record_interval_ms";

    /** 默认值与 {@link HackGrouper.Options#DEFAULTS} 保持一致。 */
    public static final int DEFAULT_CLUSTER_GAP_MS = 3000;
    public static final int DEFAULT_SESSION_GAP_MS = 20000;
    public static final int DEFAULT_HUD_MAX_ITEMS = 4;
    /** 0 表示永不清理。 */
    public static final int DEFAULT_RETENTION_DAYS = 90;

    private SettingsPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 同一面板多帧之间允许的最大间隔（毫秒），合法区间 500–15000。 */
    public static int clusterGapMs(Context context) {
        int v = prefs(context).getInt(KEY_CLUSTER_GAP, DEFAULT_CLUSTER_GAP_MS);
        return clamp(v, 500, 15_000);
    }

    /** 两段录制之间的空档（毫秒），合法区间 5000–600000。 */
    public static int sessionGapMs(Context context) {
        int v = prefs(context).getInt(KEY_SESSION_GAP, DEFAULT_SESSION_GAP_MS);
        return clamp(v, 5_000, 600_000);
    }

    /** HUD 每桶最多显示几件，合法区间 1–10。 */
    public static int hudMaxItems(Context context) {
        int v = prefs(context).getInt(KEY_HUD_MAX_ITEMS, DEFAULT_HUD_MAX_ITEMS);
        return clamp(v, 1, 10);
    }

    /** 数据保留天数，0 = 永不清理；合法区间 0–3650。 */
    public static int retentionDays(Context context) {
        int v = prefs(context).getInt(KEY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS);
        return clamp(v, 0, 3650);
    }

    public static void setClusterGapMs(Context context, int ms) {
        prefs(context).edit().putInt(KEY_CLUSTER_GAP, clamp(ms, 500, 15_000)).apply();
    }

    public static void setSessionGapMs(Context context, int ms) {
        prefs(context).edit().putInt(KEY_SESSION_GAP, clamp(ms, 5_000, 600_000)).apply();
    }

    public static void setHudMaxItems(Context context, int n) {
        prefs(context).edit().putInt(KEY_HUD_MAX_ITEMS, clamp(n, 1, 10)).apply();
    }

    public static void setRetentionDays(Context context, int days) {
        prefs(context).edit().putInt(KEY_RETENTION_DAYS, clamp(days, 0, 3650)).apply();
    }

    /**
     * 检测到画符界面（11 节点符阵）时**自动开始采集**，不用手点。
     *
     * <p>默认开：这是「进游戏就能用」的关键——否则每次 hack 前都要切回 App 点一下。</p>
     */
    public static boolean autoRecordOnGlyph(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_RECORD_GLYPH, true);
    }

    public static void setAutoRecordOnGlyph(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_AUTO_RECORD_GLYPH, on).apply();
    }

    /** 采集帧间隔（毫秒）。默认 200——0.5 s 对画符太粗：每格只显示 1–2 s，会只剩 2–3 帧。 */
    public static final int DEFAULT_RECORD_INTERVAL_MS = 200;

    public static int recordIntervalMs(Context context) {
        return clamp(prefs(context).getInt(KEY_RECORD_INTERVAL, DEFAULT_RECORD_INTERVAL_MS), 100, 2000);
    }

    public static void setRecordIntervalMs(Context context, int ms) {
        prefs(context).edit().putInt(KEY_RECORD_INTERVAL, clamp(ms, 100, 2000)).apply();
    }

    /* ------------------------------------------------------------------
       M5 投屏范围：整屏还是允许用户改选「单个应用」
       ------------------------------------------------------------------ */

    private static final String KEY_ALLOW_SINGLE_APP = "allow_single_app_capture";

    /**
     * 是否允许投屏弹窗里改选「单个应用」。
     *
     * <p><b>默认开启</b>（所有者 2026-11-08 决定）：只录游戏更省电、也不碰其它应用的画面。</p>
     *
     * <p>代价要知道：选成别的应用时会「采集在跑但抓不到游戏画面」，很难排查——
     * 所以设置里保留了「锁定整屏」的开关，出问题时切过去即可。</p>
     */
    public static boolean allowSingleAppCapture(Context context) {
        return prefs(context).getBoolean(KEY_ALLOW_SINGLE_APP, true);
    }

    public static void setAllowSingleAppCapture(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ALLOW_SINGLE_APP, on).apply();
    }

    /* ------------------------------------------------------------------
       M5-3 游戏前台检测：决定「不在游戏里时要不要暂停分析」
       ------------------------------------------------------------------ */

    private static final String KEY_GAME_DETECT = "game_detect_mode";
    private static final String KEY_GAME_PACKAGE = "game_package";

    /** 默认检测方式：使用情况统计（权限提示温和、不需要常驻监听）。 */
    public static final String DEFAULT_GAME_DETECT = ForegroundWatcher.MODE_USAGE;
    /** 默认游戏包名（Ingress）。不同渠道可能不同，所以做成设置项。 */
    public static final String DEFAULT_GAME_PACKAGE = "com.nianticproject.ingress";

    /**
     * 检测方式：{@link ForegroundWatcher#MODE_USAGE} / {@link ForegroundWatcher#MODE_ACCESSIBILITY}
     * / {@link ForegroundWatcher#MODE_OFF}。
     */
    public static String gameDetectMode(Context context) {
        String v = prefs(context).getString(KEY_GAME_DETECT, DEFAULT_GAME_DETECT);
        if (ForegroundWatcher.MODE_ACCESSIBILITY.equals(v)
                || ForegroundWatcher.MODE_OFF.equals(v)) {
            return v;
        }
        return ForegroundWatcher.MODE_USAGE;
    }

    public static void setGameDetectMode(Context context, String mode) {
        prefs(context).edit().putString(KEY_GAME_DETECT, mode).apply();
    }

    /** 要检测的游戏包名。 */
    public static String gamePackage(Context context) {
        String v = prefs(context).getString(KEY_GAME_PACKAGE, DEFAULT_GAME_PACKAGE);
        return v == null || v.trim().isEmpty() ? DEFAULT_GAME_PACKAGE : v.trim();
    }

    public static void setGamePackage(Context context, String pkg) {
        String v = pkg == null ? "" : pkg.trim();
        prefs(context).edit().putString(KEY_GAME_PACKAGE,
                v.isEmpty() ? DEFAULT_GAME_PACKAGE : v).apply();
    }

    /** 符阵几何的持久化键（同一台设备上位置固定，重启后可直接复用）。 */
    private static final String KEY_GLYPH_LAYOUT = "glyph_layout";

    /** 保存符阵几何（检测到就记下来）。 */
    public static void saveGlyphLayout(Context context, GlyphDetector.Layout layout) {
        if (layout == null) {
            return;
        }
        String v = layout.cx + "," + layout.cy + "," + layout.sizeX + ","
                + layout.sizeY + "," + layout.w + "," + layout.h;
        prefs(context).edit().putString(KEY_GLYPH_LAYOUT, v).apply();
    }

    /** 读取上次的符阵几何；没有或格式不对返回 null。 */
    public static GlyphDetector.Layout loadGlyphLayout(Context context) {
        String v = prefs(context).getString(KEY_GLYPH_LAYOUT, null);
        if (v == null || v.trim().isEmpty()) {
            return null;
        }
        String[] p = v.split(",");
        if (p.length != 6) {
            return null;
        }
        try {
            return new GlyphDetector.Layout(Double.parseDouble(p[0]), Double.parseDouble(p[1]),
                    Double.parseDouble(p[2]), Double.parseDouble(p[3]),
                    Integer.parseInt(p[4].trim()), Integer.parseInt(p[5].trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 还原全部默认值（不动 ROI 校准）。 */
    public static void resetDefaults(Context context) {
        prefs(context).edit().clear().apply();
    }

    /** 归组参数（供 {@link HackGrouper#group} 使用）。 */
    public static HackGrouper.Options groupingOptions(Context context) {
        return new HackGrouper.Options(clusterGapMs(context), sessionGapMs(context));
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
