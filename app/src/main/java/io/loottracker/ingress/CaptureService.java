package io.loottracker.ingress;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 抓屏探针前台服务（foregroundServiceType=mediaProjection）。
 *
 * <p>职责：用 MediaProjection + ImageReader 抓整屏帧，按 {@link #FRAME_INTERVAL_MS}
 * 节流后统计亮度/颜色数，判断是否疑似黑屏（FLAG_SECURE），并按需把帧存成 PNG、
 * 把快照写成 JSON 报告，供 M0 阶段在真机上验证可行性。</p>
 *
 * <p>Android 14+ 关键顺序（顺序错会抛 SecurityException / 白屏）：</p>
 * <ol>
 *   <li>Activity 用 {@code createScreenCaptureIntent(MediaProjectionConfig)}（API 34+，
 *       见 {@link ProbeActivity}）拿到授权，强制整屏而不是单个 App；</li>
 *   <li>服务先 {@code startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)}；</li>
 *   <li>再 {@code getMediaProjection(resultCode, data)}；</li>
 *   <li>再 {@code registerCallback(...)}；</li>
 *   <li>最后 {@code createVirtualDisplay(...)}。</li>
 * </ol>
 */
public class CaptureService extends Service {

    /* ===================== Intent action（Activity 引用） ===================== */

    /** 开始抓屏：extras 需带 {@link #EXTRA_RESULT_CODE} 与 {@link #EXTRA_RESULT_DATA}。 */
    public static final String ACTION_START = "io.loottracker.ingress.action.CAPTURE_START";
    /** 停止抓屏并清理。 */
    public static final String ACTION_STOP = "io.loottracker.ingress.action.CAPTURE_STOP";
    /** 把最近一帧存成 PNG。 */
    public static final String ACTION_DUMP = "io.loottracker.ingress.action.CAPTURE_DUMP";
    /** 连拍 N 帧 PNG，extras 带 {@link #EXTRA_BURST_COUNT}。 */
    public static final String ACTION_DUMP_BURST = "io.loottracker.ingress.action.CAPTURE_DUMP_BURST";
    /** 把当前快照写成 probe-report.json。 */
    public static final String ACTION_WRITE_REPORT = "io.loottracker.ingress.action.CAPTURE_WRITE_REPORT";
    /** 开始连续采集：按 {@link #EXTRA_RECORD_INTERVAL_MS} 间隔把帧落盘。 */
    public static final String ACTION_RECORD_START = "io.loottracker.ingress.action.CAPTURE_RECORD_START";
    /** 停止连续采集。 */
    public static final String ACTION_RECORD_STOP = "io.loottracker.ingress.action.CAPTURE_RECORD_STOP";
    /** 对最近一帧跑一次 OCR。 */
    public static final String ACTION_OCR_LATEST = "io.loottracker.ingress.action.CAPTURE_OCR_LATEST";
    /** 对已存的 PNG 批量跑 OCR（最近 N 张，extras 带 {@link #EXTRA_OCR_LIMIT}）。 */
    public static final String ACTION_OCR_BATCH = "io.loottracker.ingress.action.CAPTURE_OCR_BATCH";

    /* ===================== Intent extra（Activity 引用） ===================== */

    /** int：屏幕录制授权返回的 resultCode。 */
    public static final String EXTRA_RESULT_CODE = "io.loottracker.ingress.extra.RESULT_CODE";
    /** Intent：屏幕录制授权返回的 data。 */
    public static final String EXTRA_RESULT_DATA = "io.loottracker.ingress.extra.RESULT_DATA";
    /** int：连拍帧数（默认 {@link #DEFAULT_BURST_COUNT}）。 */
    public static final String EXTRA_BURST_COUNT = "io.loottracker.ingress.extra.BURST_COUNT";
    /** long：连续采集的存帧间隔（毫秒，默认 {@link #DEFAULT_RECORD_INTERVAL_MS}）。 */
    public static final String EXTRA_RECORD_INTERVAL_MS = "io.loottracker.ingress.extra.RECORD_INTERVAL_MS";
    /** int：连续采集最多存多少帧（默认 {@link #DEFAULT_RECORD_MAX_FRAMES}，防止写爆存储）。 */
    public static final String EXTRA_RECORD_MAX_FRAMES = "io.loottracker.ingress.extra.RECORD_MAX_FRAMES";
    /** int：批量 OCR 最多处理多少张（最近的优先，默认 {@link #DEFAULT_OCR_LIMIT}）。 */
    public static final String EXTRA_OCR_LIMIT = "io.loottracker.ingress.extra.OCR_LIMIT";
    /**
     * String：OCR 前先裁剪的 ROI，格式 {@code "l,t,r,b"}，值为相对宽高的比例（0~1）。
     * 传空/缺省表示整屏识别。见 {@link #PANEL_ROI_FRACTIONS}。
     */
    public static final String EXTRA_OCR_ROI = "io.loottracker.ingress.extra.OCR_ROI";

    /** 连拍默认帧数。 */
    public static final int DEFAULT_BURST_COUNT = 10;
    /** 连续采集默认存帧间隔（毫秒）：0.5 s 一帧。 */
    public static final long DEFAULT_RECORD_INTERVAL_MS = 200L;
    /** 连续采集默认上限（帧）：2 fps × 240 ≈ 2 分钟。 */
    public static final int DEFAULT_RECORD_MAX_FRAMES = 300;
    /** 批量 OCR 默认张数。 */
    public static final int DEFAULT_OCR_LIMIT = 30;

    /**
     * Ingress「hack 掉落面板」的 ROI，相对屏幕宽高的比例：{@code l,t,r,b}。
     *
     * <p>来自真机帧 {@code frame_20261101_210159_465.png}（1264×2780）实测标定：
     * 像素矩形 (35,832)-(1192,1249)，即 1157×417。
     * 面板是深色半透明卡片，整屏平均亮度与地图几乎一致（luma≈28），
     * 所以**必须先按几何裁 ROI 再识别**，靠亮度是找不出来的。</p>
     */
    public static final String PANEL_ROI_FRACTIONS = "0.0277,0.2993,0.9430,0.4493";

    /**
     * 掉落面板的**分区域** ROI：标题 / 左列 / 右列（分号分隔）。
     *
     * <p>面板是双列布局，整块识别会把左右列的行粘在一起、甚至把 `L4 x3` 读成 `2L43`。
     * 拆成三块分别识别后，行结构干净、单行字符更少，准确率明显更好。</p>
     */
    public static final String PANEL_ROI_REGIONS =
            "0.200,0.3020,0.800,0.3460"   // 标题（奖励物品: / 蔷薇长廊）——留宽一些，窄了会丢字
                    + ";0.055,0.3430,0.487,0.4650"   // 左列（下边界放到 0.4650：3 行面板的底行会被 0.4520 切掉，见 ADR-014）
                    + ";0.518,0.3430,0.940,0.4650"  // 右列（同上）
                    + ";0.020,0.800,0.980,1.000";    // 底部条：仅用于无人机判定（ADR-013：出现「召回/遥控机画面」）
    /**
     * 已经**裁好**的面板图（整图就是面板）用的分区 ROI。
     *
     * <p>网络样本里很多是裁切图，宽高比和整屏不同，用整屏的比例 ROI 会切错位。
     * 这里按「裁切图内部」的相对几何给：标题带 + 左右两列。</p>
     */
    public static final String PANEL_CROP_ROI_REGIONS =
            "0.100,0.020,0.900,0.300"        // 标题
                    + ";0.020,0.300,0.500,0.985"     // 左列
                    + ";0.500,0.300,0.980,0.985";    // 右列

    private static final String TAG = "M0_PROBE";
    private static final String CHANNEL_ID = "m0-capture";
    private static final int NOTIF_ID = 1001;
    private static final String VIRTUAL_DISPLAY_NAME = "m0-capture";

    /** 帧处理节流间隔：默认 2fps。 */
    private static final long FRAME_INTERVAL_MS = 500L;
    /** 报告自动写盘间隔。 */
    private static final long REPORT_INTERVAL_MS = 5000L;
    /** 电池温度采样间隔。 */
    private static final long BATTERY_READ_INTERVAL_MS = 5000L;
    /** 连拍间隔。 */
    private static final long BURST_INTERVAL_MS = 400L;
    /** fps 统计窗口。 */
    private static final long FPS_WINDOW_MS = 1000L;

    /** 采样步长（px）：每 8x8 区域取一个点，避免逐像素统计。 */
    private static final int SAMPLE_STEP = 8;
    /** 去重颜色数上限，防止 HashSet 无限增长。 */
    private static final int DISTINCT_COLOR_LIMIT = 4096;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private HandlerThread captureThread;
    private Handler captureHandler;
    private HandlerThread ioThread;
    private Handler ioHandler;

    private MediaProjectionManager projectionManager;
    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;

    private volatile boolean capturing;

    /* ----- 连续采集状态（跨线程读写，全部 volatile） ----- */
    /** 是否正在连续采集。 */
    private volatile boolean recording;
    /** 存帧间隔（毫秒）。 */
    private volatile long recordIntervalMs = DEFAULT_RECORD_INTERVAL_MS;
    /** 最多存多少帧。 */
    private volatile int recordMaxFrames = DEFAULT_RECORD_MAX_FRAMES;
    /** 本次已存帧数。 */
    private volatile int recordedFrames;
    /** 上一张的存帧时刻（elapsedRealtime）。 */
    private volatile long lastRecordMs;
    /** 上一张 PNG 是否还在压缩中：是则丢弃这一拍，避免任务堆积把延迟越拖越长。 */
    private volatile boolean recordSaveInFlight;

    /**
     * 三段状态机（M2）：待机 → 画符 → 面板监视。
     *
     * <ul>
     *   <li>{@code IDLE}：1 fps，只跑符阵检测（316 宽扫描，不 OCR、不存帧）</li>
     *   <li>{@code GLYPH}：检测到符阵 → 按采集间隔存帧（自动开录）</li>
     *   <li>{@code PANEL_WATCH}：符阵消失 → 停录，1 fps 只 OCR 面板窄带；
     *       命中面板才保存那一帧并入库，然后回到待机</li>
     * </ul>
     *
     * <p>动机：早前「符阵消失后固定再录 25 s，然后把全部帧（174 帧）全屏 OCR」，
     * hack 结束到入库要 109 s，其中 83 s 是在给没有面板的帧做无用 OCR。</p>
     */
    private enum Stage { IDLE, GLYPH, PANEL_WATCH }

    private volatile Stage stage = Stage.IDLE;
    private long panelWatchStartMs;
    /** 本次面板监视已抓到几帧（最多 3 帧后入库）。 */
    private int panelHits;
    /** 面板 episode 序号：每次进 PANEL_WATCH 自增，用于把同一个 hack 的多帧合成一条记录。 */
    private int panelEpisode;
    /** 本次 episode 的第一帧时刻（合并文本的文件名用）。 */
    private long panelEpisodeTs;
    /** 本次 episode 累积的原始掉落 / 奖励文本。 */
    private String panelBaseText;
    private String panelBonusText;
    /**
     * 本次 episode 累积的**逐行像素读数**（M4：稀有度 / 红字倍率 / slot），键为身份键。
     *
     * <p>为什么要跨帧合并：同一个面板会连抓最多 3 帧，同一件物品可能只在其中 2 帧被读到。
     * 合并规则是「两帧必须一致」——矛盾就置空（宁可不写，也不写错的）。</p>
     */
    private final java.util.Map<String, PanelFacts.Row> panelBaseFacts = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, PanelFacts.Row> panelBonusFacts = new java.util.LinkedHashMap<>();
    private final Object panelTextLock = new Object();
    /** 命令频道被误当符阵录下来时，丢弃这次录制（不跑 OCR/入库）。 */
    private boolean discardEpisode;
    /** 关键窗口截止时刻：窗口内把采样提到 100 ms（方案 A）。 */
    private long burstUntilMs;
    /** 环形缓冲：窗口内保留最近 2 s 的画面（方案 B），触发时才落盘。 */
    private final java.util.ArrayDeque<RingFrame> ring = new java.util.ArrayDeque<>();
    private long lastRingMs;
    /** 环形缓冲里的一帧（半分辨率 JPEG，约 60~90 KB）。 */
    private static final class RingFrame {
        final long tsMs;
        final byte[] jpeg;

        RingFrame(long tsMs, byte[] jpeg) {
            this.tsMs = tsMs;
            this.jpeg = jpeg;
        }
    }
    /** 关键窗口的采样间隔（毫秒）。 */
    private static final long KEYWINDOW_INTERVAL_MS = 100L;
    /** 符阵最后一次被看到后多久算「刚画完」，立刻打开关键窗口（毫秒）。 */
    private static final long GLYPH_BURST_AFTER_MS = 350L;
    /** 关键窗口默认持续多久（毫秒）。 */
    private static final long BURST_SPAN_MS = 4000L;
    /** 环形缓冲保留时长 / 上限。 */
    private static final long RING_SPAN_MS = 2000L;
    private static final int RING_MAX = 24;
    /** 环形缓冲采样间隔（毫秒）。 */
    private static final long RING_INTERVAL_MS = 100L;
    /**
     * 本轮采集的起始时刻（毫秒）。**归组只认这之后拍的帧**。
     *
     * <p>坑（2026-11-03）：{@code HackIngest} 原先扫描 {@code frames/ocr} 整个目录，
     * 于是每次入库都把以前所有会话的帧重新归组一遍——8:33 那次采集的结果是
     * 「把 11-02 22:08/22:09 的老帧重新入库，新增 2 条重复记录」，
     * 而本次 hack 自己的掉落一条都没进。见 ADR-032。</p>
     */
    private long sessionSinceMs;
    /** M3：采集期间顺带读到的门等级与结果页成绩（按时间戳就近挂到记录上）。 */
    private final HackContext hackContext = new HackContext();
    /** hack-context.json 是否已载入过（重启后要接着追加，不能覆盖历史）。 */
    private boolean hackContextLoaded;
    private long lastPortalProbeMs;
    private int panelProbeTicks;
    /** 门等级探测间隔（毫秒）：门界面会停留几秒，2 s 足够。 */
    private static final long PORTAL_PROBE_INTERVAL_MS = 2000L;
    private long lastPanelProbeMs;
    /** 最近一次面板命中的时刻（安静收工判定用）。 */
    private long lastPanelHitMs;
    /** 最近一次结果页探测的时刻。 */
    private long lastResultProbeMs;
    /** 命令频道（M3-3）：检测到后视为「仍在屏幕上」的截止时刻。 */
    private long commandModeUntilMs;
    /** 命令频道标题探测的节流时刻。 */
    private long lastCommandTitleProbeMs;
    /** 命令频道笔画读取的节流时刻。 */
    private long lastCommandStrokeMs;
    /** 最近一次成功记下命令的时刻（冷却用）。 */
    private long lastCommandRecordedMs;
    /** 本次 hack 是否已在提示屏数过符格（每次 hack 只数一次）。 */
    private boolean slotCountedThisHack;
    /** 复用的整帧像素缓冲（避免每 700ms 分配 14MB）。 */
    private int[] commandPixels;
    /** 标题探测间隔（毫秒）。 */
    private static final long COMMAND_TITLE_PROBE_MS = 500L;
    /** 命令频道「仍在」的宽限（毫秒）：标题消失后还可能停一会儿。 */
    private static final long COMMAND_MODE_IDLE_MS = 3000L;
    /** 笔画读取间隔（毫秒）。 */
    private static final long COMMAND_STROKE_MS = 250L;
    /** 记下一条命令后的冷却（毫秒），避免同一次画被连读多次。 */
    private static final long COMMAND_COOLDOWN_MS = 8000L;
    /** 最近一次「看到结果页」的时刻（含只有动画没数字的情况）。 */
    private long lastResultPageSeenMs;
    /** 本轮是否已经拿到结果页百分比（拿到就不再高频重试）。 */
    private boolean resultBonusCaptured;
    /** 结果页高频重试间隔（毫秒）：数字出现后只留 1~2 s，慢了就抓不到。 */
    private static final long RESULT_PROBE_FAST_MS = 400L;
    /**
     * 结果页卡片条带（追加到批量 OCR 的分区列表末尾）。
     * 实测卡片 y≈30%~70%（frame_20261103_123943_461：入侵奖励 86% / 速度奖励 76%）。
     */
    private static final String RESULT_PAGE_BAND = "0.060,0.300,0.940,0.700";
    /** 符阵消失多久算「画完了」（毫秒）。 */
    private static final long GLYPH_GONE_MS = 3000L;
    /** 面板监视的探测间隔（毫秒）。 */
    private static final long PANEL_PROBE_INTERVAL_MS = 1000L;
    /** 面板监视最长持续多久（毫秒），超时回待机。 */
    private static final long PANEL_WATCH_TIMEOUT_MS = 45000L;
    /** 已经抓到面板后，安静多久才认为「面板都过去了」并收工（毫秒）。 */
    private static final long PANEL_QUIET_FINISH_MS = 6000L;
    /** 符阵最后一次被看到后多久开始探测结果页（毫秒）。结果页在符阵结束后 0~1 s 就出现。 */
    private static final long RESULT_PROBE_AFTER_GLYPH_MS = 800L;
    /** 结果页探测间隔（毫秒，符阵阶段内）。 */
    private static final long RESULT_PROBE_INTERVAL_MS = 1500L;
    /** 待机状态的取帧间隔（毫秒）：只做符阵检测，省电省内存。 */
    private static final long IDLE_INTERVAL_MS = 1000L;
    /** M5-3：游戏前台检测的查询间隔（3 s 足够——进游戏到能 hack 至少几秒）。 */
    private static final long FOREGROUND_CHECK_MS = 3000L;
    /**
     * M5-3：**连续这么久不在游戏才真正暂停**。
     *
     * <p>为什么必须有这个宽限（2026-11-08 18:04 真机事故）：Ingress 里一切系统浮层都会把
     * 「前台包名」变成浮层自己——实测侧边栏 {@code com.coloros.smartsidebar}、
     * 游戏助手 {@code com.oplus.games}、{@code com.android.systemui}（通知/音量条）。
     * 一次 hack 的符阵只有 3~5 秒，整段落在暂停窗口里就**一条记录都录不到**。
     * 浮层通常只停 1~3 秒，10 秒宽限能把它们吃掉，而真的退出游戏 10 秒后才省电，代价可接受。</p>
     */
    private static final long PAUSE_GRACE_MS = 10_000L;
    /**
     * M5-3：**游戏内浮层白名单**——出现在这些包名时视为「还在游戏里」。
     *
     * <p>宽容窗口之外的补充保险：某些浮层（竖屏侧边栏、游戏中心）可能停留很久。
     * 换机型/换 ROM 时把新的浮层包名加到这里；不确定就先不加，靠宽限窗口兜。</p>
     */
    private static final String[] GAME_OVERLAY_PACKAGES = {
            "com.coloros.smartsidebar",   // ColorOS 侧边栏
            "com.oplus.games",            // 游戏助手 / 游戏空间
            "com.coloros.gamespace",
            "com.oplus.gamespace",
    };
    /** M5-3：暂停态下空取帧的间隔（只为把缓冲区读掉，不做任何分析）。 */
    private static final long PAUSED_INTERVAL_MS = 2000L;
    /**
     * M5-3.5：待机阶段探「结果页」的间隔。
     *
     * <p>为什么需要：整条链路原来只有一个入口——<b>检测到符阵</b>（{@code GlyphDetector}）。
     * 而「普通 hack」（直接点 HACK、跳过画符）**没有符阵**，于是不进 PANEL_WATCH、
     * 永远不读面板、一条记录都不入库（2026-11-08 18:11/18:13 两次实测丢失）。
     * 结果页（「入侵奖励」+「速度奖励」）是普通 hack 唯一的确定信号，所以待机时也要探。</p>
     */
    private static final long IDLE_RESULT_PROBE_MS = 2000L;
    /** 结果页命中后多久内转面板监视（结果页之后紧跟掉落面板）。 */
    private static final long IDLE_RESULT_TRIGGER_MS = 3000L;
    /** M5-3：游戏不在前台 → 暂停分析。 */
    private volatile boolean gamePaused;
    private long lastForegroundCheckMs;
    /** M5-3：第一次发现「不在游戏」的时刻（宽限窗口计时）；0 = 当前在游戏里。 */
    private long nonGameSinceMs;
    /** M5-3.5：上次在待机阶段探结果页的时刻。 */
    private long lastIdleResultProbeMs;

    /** 以下计数只在抓屏线程上读写。 */
    private long lastProcessedFrameMs;
    private long framesProcessed;
    private long fpsWindowStartMs;
    private long fpsWindowFrames;
    private long lastReportMs;
    private long lastBatteryReadMs;    private long lastCpuSampleWallMs;
    private long lastCpuSampleCpuMs;

    /** 最近一帧的原始像素缓存，供「保存一帧 / 连拍」使用。 */
    private final Object frameLock = new Object();
    private byte[] frameBytes;
    private int frameBytesLen;
    private int frameRowStride;
    private int framePixelStride;
    private int frameWidth;
    private int frameHeight;

    private final ImageReader.OnImageAvailableListener imageListener =
            new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    handleImage(reader);
                }
            };

    /* ===================== 生命周期 ===================== */

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            ensureNotificationChannel();
        } catch (Throwable t) {
            reportError("创建通知渠道失败", t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) {
            return START_NOT_STICKY;
        }
        try {
            switch (action) {
                case ACTION_START:
                    handleStart(intent, startId);
                    break;
                case ACTION_STOP:
                    handleStop();
                    break;
                case ACTION_DUMP:
                    handleDump();
                    break;
                case ACTION_DUMP_BURST:
                    handleBurst(intent);
                    break;
                case ACTION_WRITE_REPORT:
                    handleWriteReport();
                    break;
                case ACTION_RECORD_START:
                    handleRecordStart(intent);
                    break;
                case ACTION_RECORD_STOP:
                    handleRecordStop();
                    break;
                case ACTION_OCR_LATEST:
                    handleOcrLatest(intent);
                    break;
                case ACTION_OCR_BATCH:
                    handleOcrBatch(intent);
                    break;
                default:
                    Log.w(TAG, "unknown action: " + action);
                    if (!capturing) {
                        stopSelf();
                    }
                    break;
            }
        } catch (Throwable t) {
            reportError("onStartCommand(" + action + ") 失败", t);
        }
        // 抓屏是强依赖用户授权的会话型服务，系统重启后没有 token，不能粘性拉到前台
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            stopCaptureInternal("service-destroy");
        } catch (Throwable t) {
            reportError("onDestroy 清理失败", t);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ===================== 动作实现 ===================== */

    private void handleStart(Intent intent, int startId) {
        // 1) 前台服务必须尽快起来（startForegroundService 有 5s 限制），且早于 getMediaProjection
        try {
            startForegroundInternal();
        } catch (Throwable t) {
            reportError("startForeground 失败（mediaProjection 类型）", t);
            stopSelf(startId);
            return;
        }
        try {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent resultData = readResultData(intent);
            startCapture(resultCode, resultData);
        } catch (Throwable t) {
            reportError("启动抓屏失败", t);
            stopCaptureInternal("start-failed");
            stopForegroundBestEffort();
            stopSelf(startId);
        }
    }

    @SuppressWarnings("deprecation")
    private Intent readResultData(Intent intent) {
        // resultData 是 Intent，用 putExtra/getExtra 走 Parcelable 通道即可
        return intent.getParcelableExtra(EXTRA_RESULT_DATA);
    }

    private void handleStop() {
        stopCaptureInternal("action-stop");
        stopForegroundBestEffort();
        stopSelf();
    }

    private void handleDump() {
        if (!capturing) {
            reportError("保存一帧失败：尚未开始抓屏", null);
            stopSelf();
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                File saved = saveLatestFrame();
                if (saved != null) {
                    Log.i(TAG, "dump ok: " + saved.getAbsolutePath());
                }
            }
        };
        postToIo(task);
    }

    private void handleBurst(Intent intent) {
        if (!capturing) {
            reportError("连拍失败：尚未开始抓屏", null);
            stopSelf();
            return;
        }
        int count = intent.getIntExtra(EXTRA_BURST_COUNT, DEFAULT_BURST_COUNT);
        if (count < 1) {
            count = 1;
        }
        if (count > 200) {
            count = 200;
        }
        final int total = count;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                int saved = 0;
                for (int i = 0; i < total; i++) {
                    if (!capturing) {
                        break;
                    }
                    if (saveLatestFrame() != null) {
                        saved++;
                    }
                    if (i < total - 1) {
                        try {
                            Thread.sleep(BURST_INTERVAL_MS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                Log.i(TAG, "burst finished: " + saved + "/" + total);
            }
        };
        postToIo(task);
    }

    /* ===================== 连续采集 ===================== */

    /**
     * 开始连续采集。
     *
     * <p>由抓屏循环按 {@code recordIntervalMs} 节拍触发存帧，默认 0.5 s 一帧
     * （正好对齐 {@link #FRAME_INTERVAL_MS} 的 2 fps 处理节流）。
     * 有帧数上限，避免忘记关掉把存储写满。</p>
     */
    private void handleRecordStart(Intent intent) {
        if (!capturing) {
            ProbeState.get().setError("连续采集失败：尚未开始抓屏");
            return;
        }
        long interval = intent.getLongExtra(EXTRA_RECORD_INTERVAL_MS, SettingsPrefs.recordIntervalMs(this));
        if (interval < 100L) {
            interval = 100L;
        }
        int max = intent.getIntExtra(EXTRA_RECORD_MAX_FRAMES, DEFAULT_RECORD_MAX_FRAMES);
        if (max < 1) {
            max = 1;
        }
        if (max > 3000) {
            max = 3000;
        }
        recordIntervalMs = interval;
        recordMaxFrames = max;
        recordedFrames = 0;
        lastRecordMs = 0L;
        recordSaveInFlight = false;
        recording = true;
        sessionSinceMs = System.currentTimeMillis();
        lastResultPageSeenMs = 0L;
        resultBonusCaptured = false;
        slotCountedThisHack = false;

        ProbeState state = ProbeState.get();
        state.recording = true;
        state.recordedFrames = 0;
        state.notifyChanged();
        Log.i(TAG, "record started: interval=" + interval + "ms maxFrames=" + max);
    }

    /** 用默认参数开始录制（自动采集走这里，不经过 Intent）。 */
    private void startRecordingInternal() {
        recordIntervalMs = SettingsPrefs.recordIntervalMs(this);
        recordMaxFrames = DEFAULT_RECORD_MAX_FRAMES;
        recordedFrames = 0;
        lastRecordMs = 0L;
        recordSaveInFlight = false;
        recording = true;
        sessionSinceMs = System.currentTimeMillis();
        lastResultPageSeenMs = 0L;
        resultBonusCaptured = false;
        slotCountedThisHack = false;
        ProbeState state = ProbeState.get();
        state.recording = true;
        state.recordedFrames = 0;
        state.notifyChanged();
    }

    /**
     * 把关键事件追加到 {@code probe/events.log}。
     *
     * <p>为什么需要：logcat 缓冲会被高频 OCR 日志冲掉，实测自动开录的
     * 「auto-record START / STOP」等关键行事后查不到，端到端验证只能靠帧时间戳反推。
     * 事件文件不参与轮转，可直接 pull 下来核对。</p>
     */
    private void appendEvent(String event) {
        try {
            File dir = ProbeReport.probeDir(this);
            if (dir == null) {
                return;
            }
            String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + "  " + event + "\n";
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new File(dir, "events.log"), true);
            try {
                fos.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
            // 事件日志失败不能影响主流程
        }
    }
    private void handleRecordStop() {
        if (!recording) {
            return;
        }
        recording = false;
        ProbeState state = ProbeState.get();
        state.recording = false;
        state.recordedFrames = recordedFrames;
        state.notifyChanged();
        Log.i(TAG, "record stopped: frames=" + recordedFrames);
        appendEvent("record stopped frames=" + recordedFrames + " auto=" + autoRecordActive);
        if (discardEpisode) {
            discardEpisode = false;
            appendEvent("record discarded (no ocr/ingest)");
            return;
        }
        // 停止录制后自动补一遍 OCR + 入库：否则游戏里画完符只留下图片，库里什么都没有。
        // 只用本次录到的帧数做上限，避免把历史帧重复 OCR。
        if (recordedFrames > 0) {
            // 批量 OCR 时**额外**带一条「结果页卡片」条带：结果页只活 1~2 s，实时探测容易踩空，
            // 但帧本来就录着，让它的文字进 ocr.txt，归组时就能从帧里捡到百分比（ADR-038）。
            String roi = RoiPrefs.get(this);
            roi = (roi == null || roi.isEmpty())
                    ? RESULT_PAGE_BAND : roi + ";" + RESULT_PAGE_BAND;
            runOcrBatch(recordedFrames, roi);
        }
    }

    /**
     * 自动采集：符阵消失后还继续录多久（毫秒）。
     *
     * <p>实测 8 s 不够：「符文入侵完成」奖励页上的物品是**图标**（OCR 读不到文字），
     * 有文字的掉落面板要等玩家关掉奖励页之后才出现，往往在符阵结束后 10–20 s。
     * 放宽到 25 s，宁可多录几帧也别把面板漏在窗口外。</p>
     */
    private static final long AUTO_STOP_AFTER_MS = 25000L;
    /** 自动采集：检测节流（毫秒）——每帧都跑没必要，400ms 足够。 */
    private static final long AUTO_DETECT_INTERVAL_MS = 400L;

    /** 当前录制是不是「自动开的」（决定到点能不能自动停）。 */
    private boolean autoRecordActive;
    /** 已知符阵几何：首次拟合出来后缓存（并持久化），落笔帧靠它判定。 */
    private GlyphDetector.Layout glyphLayout;
    /** 最近一次检测到符阵的时刻。 */
    private long lastGlyphSeenMs;
    /** 最近一次跑检测的时刻（节流用）。 */
    private long lastDetectMs;

    /**
     * 自动采集：画符界面出现就开录，消失 8 秒就停（M2）。
     *
     * <p>为什么要它：玩家进游戏后不该再切出来点「开始连续采集」——切换会让 Ingress 掉线重连。
     * 判据是 **11 节点符阵**（{@link GlyphDetector}），每 400ms 抽一帧算，开销可以忽略。</p>
     *
     * <p>注意：这里只**开始/停止录制**，不碰 MediaProjection（授权仍然只能由用户点一次）。</p>
     */
    private void maybeAutoRecord(ByteBuffer buffer, int width, int height,
                                 int rowStride, int pixelStride, long nowMs) {
        if (!SettingsPrefs.autoRecordOnGlyph(this)) {
            return;
        }
        if (glyphLayout == null) {
            // 启动后第一次：先试上次持久化的几何（同一台设备位置固定）
            glyphLayout = SettingsPrefs.loadGlyphLayout(this);
        }
        if (nowMs - lastDetectMs < AUTO_DETECT_INTERVAL_MS) {
            return;
        }
        lastDetectMs = nowMs;
        GlyphDetector.Result res;
        try {
            // 1/4 采样：316×695 左右，检测器内部还会再降一次
            final int step = 4;
            int w2 = Math.max(1, width / step);
            int h2 = Math.max(1, height / step);
            int[] argb = new int[w2 * h2];
            int limit = buffer.limit();
            for (int y = 0; y < h2; y++) {
                int rowBase = (y * step) * rowStride;
                for (int x = 0; x < w2; x++) {
                    int off = rowBase + (x * step) * pixelStride;
                    if (off < 0 || off + 2 >= limit) {
                        continue;
                    }
                    int r = buffer.get(off) & 0xFF;
                    int g = buffer.get(off + 1) & 0xFF;
                    int b = buffer.get(off + 2) & 0xFF;
                    argb[y * w2 + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            res = GlyphDetector.detect(argb, w2, h2, glyphLayout);
            if (res.layout != null && glyphLayout == null) {
                // 首次拟合出几何：缓存 + 持久化，之后落笔帧也能判
                glyphLayout = res.layout;
                SettingsPrefs.saveGlyphLayout(this, glyphLayout);
                Log.i(TAG, "glyph layout learned: " + glyphLayout);
            }
        } catch (Throwable t) {
            Log.w(TAG, "glyph detect failed", t);
            return;
        }
        if (res.found) {
            lastGlyphSeenMs = nowMs;
            stage = Stage.GLYPH;
            if (!recording) {
                autoRecordActive = true;
                startRecordingInternal();
                Log.i(TAG, "auto-record START " + res);
                appendEvent("auto-record START " + res);
            }
        } else if (recording && lastGlyphSeenMs > 0
                && nowMs - lastGlyphSeenMs > GLYPH_BURST_AFTER_MS
                && burstUntilMs <= nowMs) {
            // 符阵刚消失（还没到 3.4 s 的判定线）：结算页/奖励页就在这 0~1 s 出现，
            // 所以先开「关键窗口」把采样压到 100 ms，别等 PANEL_WATCH。
            burstUntilMs = nowMs + BURST_SPAN_MS;
        } else if (recording && autoRecordActive
                && lastGlyphSeenMs > 0 && nowMs - lastGlyphSeenMs > GLYPH_GONE_MS) {
            // 符阵消失 → 立刻停录并转入面板监视（不再固定多录 25 s 再把整段全屏 OCR）
            Log.i(TAG, "glyph gone " + (nowMs - lastGlyphSeenMs) + "ms -> PANEL_WATCH");
            appendEvent("glyph gone ms=" + (nowMs - lastGlyphSeenMs) + " -> PANEL_WATCH");
            autoRecordActive = false;
            handleRecordStop();
            enterPanelWatch(nowMs, "glyph gone");
        }
    }

    /**
     * 待机阶段探「这次 hack 要开始了没有」——普通 hack（不画符）的唯一入口。
     *
     * <h3>为什么要两路信号</h3>
     * 画符 hack 有符阵当触发器；**普通 hack 什么都没有**，只能看界面上的确定文字：
     * <ol>
     *   <li><b>结果页</b>：{@code 入侵奖励} + {@code 速度奖励}（{@link ResultPageReader#isResultPage}）。</li>
     *   <li><b>面板标题</b>：{@code 入侵:} / {@code 奖励物品:} / {@code 获得物品:}。
     *       关键判据是**冒号**——地图上的「入侵」按钮没有冒号，实测面板标题是 {@code 入侵:}。</li>
     * </ol>
     * <p>实测（2026-11-08 18:24）只靠结果页没触发：普通 hack 的结果页可能根本不弹，
     * 或者只闪 1 秒被抓空。所以标题这一路必须加上。</p>
     *
     * <p>一次 OCR 同时判两路，避免待机时跑两遍。</p>
     */
    /**
     * 右列（{@code [roi3]} 之后）里有没有物品行 {@code L?xN}。
     *
     * <p>这是「掉落面板 vs 地图信息卡」的**结构**判据：面板是双列卡片，两列都排物品；
     * 地图上的传送门信息卡只有左列。ROI 序号来自 {@link RoiPrefs} 的顺序
     * （标题 / 左列 / 右列 / 底栏），换过 ROI 配置时这个判据会自动退化成不命中——
     * 也就是宁可漏判也不误判。</p>
     */
    private static boolean rightColumnHasItems(String raw) {
        if (raw == null) {
            return false;
        }
        int i = raw.indexOf("[roi3]");
        if (i < 0) {
            return false;
        }
        int j = raw.indexOf("[roi4]", i);
        String seg = j > i ? raw.substring(i, j) : raw.substring(i);
        return java.util.regex.Pattern.compile("(?i)L\\s*\\d|(?i)x\\s*\\d")
                .matcher(seg).find();
    }

    private void probeHackSignalInIdle(long nowMs) {
        if (RoiPrefs.get(this).isEmpty()) {
            return;
        }
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null) {
            return;
        }
        List<float[]> rects = parseRoi(RoiPrefs.get(this));
        if (rects.isEmpty()) {
            safeRecycle(bmp);
            return;
        }
        recognizeRegions(bmp, rects, 0, new StringBuilder(), 0, 0L, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result r) {
                String raw = r.text == null ? "" : r.text;
                String norm = PanelParser.normalize(raw);
                boolean resultPage = ResultPageReader.isResultPage(raw);
                boolean bonusTitle = norm.contains("奖励物品:") || norm.contains("获得物品:")
                        || norm.contains("获取物品:");
                // 普通 hack 的掉落面板**标题是门名**（实测 `薔薇长廊`），既没有「入侵:」也没有奖励标题。
                // 所以用**结构**判据：双列布局——左列(roi2)与右列(roi3)里都有 `L?xN` 物品行。
                // 地图上的传送门信息卡只有左列（右侧是空的），据此区分。
                PanelParser.Result parsed = PanelParser.parse(raw);
                boolean twoColumnItems = parsed.items.size() >= 2 && rightColumnHasItems(raw);
                if (!resultPage && !bonusTitle && !twoColumnItems) {
                    return;
                }
                String why = resultPage ? "结果页" : bonusTitle ? "奖励面板标题" : "双列物品行";
                appendEvent("idle hack signal（" + why + "，无符阵）-> PANEL_WATCH");
                enterPanelWatch(nowMs, why + " in idle");
            }

            @Override
            public void onError(Throwable t) {
                // 下一拍再试
            }
        });
    }

    /**
     * 进入面板监视（唯一的入口方法）。
     *
     * <p>两条来路：① 符阵消失（画符 hack）；② 待机阶段看到结果页（普通 hack，无符阵）。
     * 集中在这里是为了「进 PANEL_WATCH 必须做的初始化」只有一份——早前这些重置散在
     * 符阵分支里，加第二条来路时极容易漏一两行（漏了会串上一次的文本/读数）。</p>
     */
    private void enterPanelWatch(long nowMs, String reason) {
        stage = Stage.PANEL_WATCH;
        panelWatchStartMs = 0L;
        lastPanelProbeMs = 0L;
        panelHits = 0;
        burstUntilMs = nowMs + BURST_SPAN_MS;
        panelEpisode++;
        panelBaseText = null;
        panelBonusText = null;
        panelEpisodeTs = 0L;
        panelBaseFacts.clear();
        panelBonusFacts.clear();
        appendEvent("-> PANEL_WATCH (" + reason + ")");
    }

    /**
     * 抓屏线程上每帧调用一次：到点就把当前帧丢给 IO 线程落盘。     *
     * <p>用「单槽在飞标志」而不是队列：PNG 压缩如果赶不上节拍，就直接丢这一拍
     * （日志里体现在帧数增长慢于节拍），绝不把任务堆起来。</p>
     */
    private void maybeRecordFrame(long nowMs) {
        if (!recording) {
            return;
        }
        if (recordedFrames >= recordMaxFrames) {
            Log.i(TAG, "record finished (max frames): " + recordedFrames);
            handleRecordStop();
            return;
        }
        if (lastRecordMs != 0L && nowMs - lastRecordMs < recordIntervalMs) {
            return;
        }
        if (recordSaveInFlight) {
            // 上一张还在存：跳过这一拍
            return;
        }
        lastRecordMs = nowMs;
        recordSaveInFlight = true;
        postToIo(new Runnable() {
            @Override
            public void run() {
                try {
                    File saved = saveLatestFrame();
                    if (saved != null) {
                        int n = recordedFrames + 1;
                        recordedFrames = n;
                        ProbeState state = ProbeState.get();
                        state.recordedFrames = n;
                        state.notifyChanged();
                        if (n >= recordMaxFrames) {
                            recording = false;
                            state.recording = false;
                            Log.i(TAG, "record finished (max frames): " + n);
                        }
                    }
                } finally {
                    recordSaveInFlight = false;
                }
            }
        });
    }

    /* ===================== OCR ===================== */

    /** 对当前缓存帧跑一次 OCR（不需要先存 PNG）。 */
    private void handleOcrLatest(Intent intent) {
        Bitmap bitmap = buildBitmapFromCache();
        if (bitmap == null) {
            ProbeState.get().setError("OCR 失败：还没有可用帧，请先开始抓屏");
            return;
        }
        final ProbeState state = ProbeState.get();
        final String roi = intent == null ? null : intent.getStringExtra(EXTRA_OCR_ROI);
        state.ocrBusy = true;
        state.notifyChanged();
        recognizeWithRoi(bitmap, roi, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result result) {
                try {
                    applyOcrResult(result);
                    File out = ocrDir();
                    if (out != null) {
                        File txt = new File(out, "latest.ocr.txt");
                        writeText(txt, result.text);
                        Log.i(TAG, "ocr latest ok: " + result.brief()
                                + " roi=" + (roi == null ? "full" : roi)
                                + " -> " + txt.getName());
                    }
                } finally {
                    state.ocrBusy = false;
                    state.notifyChanged();
                    if (!capturing) {
                        // 没有抓屏会话时服务只是被临时拉起来跑 OCR，跑完就退
                        stopSelf();
                    }
                }
            }

            @Override
            public void onError(Throwable t) {
                reportError("OCR（当前帧）失败", t);
                state.ocrBusy = false;
                state.notifyChanged();
                if (!capturing) {
                    stopSelf();
                }
            }
        });
    }

    /**
     * 对已存的 PNG 批量跑 OCR（最近的 N 张）。
     *
     * <p>串行执行：ML Kit 单帧推理几百毫秒，并发反而抢 CPU、增加内存峰值。
     * 每张的识别文本写到 frames/ocr/&lt;png名&gt;.ocr.txt，最后汇总一份 probe-ocr-summary.json。</p>
     */
    private void handleOcrBatch(Intent intent) {
        int limit = intent.getIntExtra(EXTRA_OCR_LIMIT, DEFAULT_OCR_LIMIT);
        runOcrBatch(limit, intent.getStringExtra(EXTRA_OCR_ROI));
    }

    /**
     * 跑一批 OCR（取最近的 limit 帧），完成后自动入库。
     *
     * <p>抽出来是因为有两条触发路径：界面/广播的「批量 OCR」，以及**停止录制后自动补一遍**
     * ——后者是自动开录端到端的关键，早前只停录不 OCR，游戏里画完符不会产生任何记录。</p>
     */
    private void runOcrBatch(int limit, String roiSpec) {
        File dir = framesDir(this);
        if (dir == null || !dir.isDirectory()) {
            ProbeState.get().setError("批量 OCR 失败：frames 目录不存在（先采集一些帧）");
            return;
        }
        File[] all = dir.listFiles((d, name) -> name.endsWith(".jpg") || name.endsWith(".png"));
        if (all == null || all.length == 0) {
            ProbeState.get().setError("批量 OCR 失败：目录里没有图片");
            return;
        }
        if (limit < 1) {
            limit = 1;
        }
        final String roi = roiSpec;
        List<File> sorted = new ArrayList<>(Arrays.asList(all));
        sorted.sort(Comparator.comparingLong(File::lastModified).reversed());
        final List<File> targets = sorted.subList(0, Math.min(limit, sorted.size()));

        ProbeState state = ProbeState.get();
        state.ocrBusy = true;
        state.ocrTotal = targets.size();
        state.ocrDone = 0;
        state.notifyChanged();
        Log.i(TAG, "ocr batch start: " + targets.size() + " files roi="
                + (roi == null || roi.isEmpty() ? "full" : roi));
        ocrNext(targets, 0, roi);
    }

    private void ocrNext(final List<File> targets, final int index, final String roi) {
        if (index >= targets.size()) {
            ProbeState state = ProbeState.get();
            state.ocrBusy = false;
            state.notifyChanged();
            Log.i(TAG, "ocr batch finished: " + targets.size() + " files");
            appendEvent("ocr finished files=" + targets.size());
            startIngestAfterOcr(ocrDir());
            if (!capturing) {
                stopSelf();
            }
            return;
        }
        final File png = targets.get(index);
        Bitmap bitmap;
        try {
            bitmap = BitmapFactory.decodeFile(png.getAbsolutePath());
        } catch (Throwable t) {
            reportError("解码失败: " + png.getName(), t);
            bitmap = null;
        }
        if (bitmap == null) {
            ProbeState.get().ocrDone = index + 1;
            ProbeState.get().notifyChanged();
            ocrNext(targets, index + 1, roi);
            return;
        }
        recognizeWithRoi(bitmap, roi, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result result) {
                try {
                    applyOcrResult(result);
                    File out = ocrDir();
                    if (out != null) {
                        String suffix = (roi == null || roi.isEmpty()) ? "" : ".roi";
                        String baseName = png.getName().replaceAll("\\.(png|jpg)$", "") + suffix;
                        writeText(new File(out, baseName + ".ocr.txt"), result.text);
                        writeItemsJson(out, baseName, result.text);
                    }
                    Log.i(TAG, "ocr " + (index + 1) + "/" + targets.size()
                            + " " + png.getName() + " -> " + result.brief());
                } finally {
                    ProbeState.get().ocrDone = index + 1;
                    ProbeState.get().notifyChanged();
                    ocrNext(targets, index + 1, roi);
                }
            }

            @Override
            public void onError(Throwable t) {
                reportError("OCR 失败: " + png.getName(), t);
                ProbeState.get().ocrDone = index + 1;
                ProbeState.get().notifyChanged();
                ocrNext(targets, index + 1, roi);
            }
        });
    }

    /**
     * 按 ROI 识别，支持**多个区域**（用 {@code ';'} 分隔多个 {@code "l,t,r,b"}）。
     *
     * <p>为什么要多区域：掉落面板是双列布局，整块识别会把左右两列的行粘在同一行
     * （实测：`L6 x1 XMP 能量炮 L5 x1 XMP 能量炮` 被并成一行，还出现 `L4 x3` → `2L43` 的错乱）。
     * 拆成「标题 / 左列 / 右列」分别识别，行结构就干净了。</p>
     *
     * <p>Bitmap 的回收责任收在这里：源图与各子图都由本方法释放。</p>
     */
    private void recognizeWithRoi(final Bitmap source, String roiSpec, final ProbeOcr.Callback callback) {
        final List<float[]> rects = parseRoi(roiSpec);
        if (rects.isEmpty()) {
            ProbeOcr.get().recognize(source, 0, new ProbeOcr.Callback() {
                @Override
                public void onDone(ProbeOcr.Result result) {
                    safeRecycle(source);
                    callback.onDone(result);
                }

                @Override
                public void onError(Throwable t) {
                    safeRecycle(source);
                    callback.onError(t);
                }
            });
            return;
        }
        recognizeRegions(source, rects, 0, new StringBuilder(), 0, 0L, callback);
    }

    private void recognizeRegions(final Bitmap source, final List<float[]> rects, final int index,
                                  final StringBuilder acc, final int linesSoFar, final long costSoFar,
                                  final ProbeOcr.Callback callback) {
        recognizeRegions(source, rects, index, acc, linesSoFar, costSoFar,
                new ArrayList<>(), true, callback);
    }

    /**
     * 逐 ROI 识别，并**把行包围盒换算回整帧坐标**（M4）。
     *
     * <p>为什么要换算：稀有度条与数量红字都要在**同一帧**上取像素，而 OCR 是分区裁剪后识别的，
     * ML Kit 给出的包围盒是子图坐标，直接拿去取整帧像素会错位。</p>
     *
     * @param accLines      行结果（已换算到整帧坐标）；不需要时传空表
     * @param recycleSource 回调前是否回收源图。需要在回调里继续取像素时必须传 {@code false}，
     *                      由回调自己负责回收（漏掉就是一张整帧大小的 Bitmap 一直挂着）
     */
    private void recognizeRegions(final Bitmap source, final List<float[]> rects, final int index,
                                  final StringBuilder acc, final int linesSoFar, final long costSoFar,
                                  final List<ProbeOcr.Line> accLines, final boolean recycleSource,
                                  final ProbeOcr.Callback callback) {
        if (index >= rects.size()) {
            if (recycleSource) {
                safeRecycle(source);
            }
            callback.onDone(ProbeOcr.Result.combined(acc.toString(), linesSoFar, costSoFar, accLines));
            return;
        }
        final float[] rect = rects.get(index);
        final Bitmap crop;
        try {
            crop = cropOne(source, rect);
        } catch (Throwable t) {
            safeRecycle(source);
            callback.onError(t);
            return;
        }
        final boolean separate = crop != source;
        // 裁剪原点：与 cropOne 的取整规则必须**逐字一致**，否则换算后的包围盒会差 1 px
        final int ox = separate ? Math.max(0, Math.round(rect[0] * source.getWidth())) : 0;
        final int oy = separate ? Math.max(0, Math.round(rect[1] * source.getHeight())) : 0;
        ProbeOcr.get().recognize(crop, 0, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result r) {
                if (separate) {
                    safeRecycle(crop);
                }
                if (acc.length() > 0) {
                    acc.append('\n');
                }
                acc.append("[roi").append(index + 1).append("] ").append(r.text);
                for (ProbeOcr.Line line : r.lineList) {
                    accLines.add(line.offset(ox, oy));
                }
                recognizeRegions(source, rects, index + 1, acc,
                        linesSoFar + r.lines, costSoFar + r.costMs, accLines, recycleSource, callback);
            }

            @Override
            public void onError(Throwable t) {
                if (separate) {
                    safeRecycle(crop);
                }
                safeRecycle(source);
                callback.onError(t);
            }
        });
    }

    /** 解析 ROI 规格：分号分隔多个 {@code "l,t,r,b"}（0~1 比例）；非法项跳过。 */
    private List<float[]> parseRoi(String roiSpec) {
        List<float[]> out = new ArrayList<>();
        if (roiSpec == null || roiSpec.trim().isEmpty()) {
            return out;
        }
        for (String part : roiSpec.split(";")) {
            String[] p = part.trim().split(",");
            if (p.length != 4) {
                Log.w(TAG, "跳过非法 ROI: " + part);
                continue;
            }
            try {
                float l = clamp01(Float.parseFloat(p[0].trim()));
                float t = clamp01(Float.parseFloat(p[1].trim()));
                float r = clamp01(Float.parseFloat(p[2].trim()));
                float b = clamp01(Float.parseFloat(p[3].trim()));
                if (r <= l || b <= t) {
                    Log.w(TAG, "跳过空 ROI: " + part);
                    continue;
                }
                out.add(new float[]{l, t, r, b});
            } catch (NumberFormatException e) {
                Log.w(TAG, "跳过非法 ROI 数值: " + part);
            }
        }
        return out;
    }

    private static float clamp01(float v) {
        if (v < 0f) {
            return 0f;
        }
        return Math.min(v, 1f);
    }

    /** 按比例裁剪；参数退化为全图时原样返回源图。 */
    private Bitmap cropOne(Bitmap src, float[] f) {
        int w0 = src.getWidth();
        int h0 = src.getHeight();
        int x = Math.max(0, Math.round(f[0] * w0));
        int y = Math.max(0, Math.round(f[1] * h0));
        int w = Math.min(w0 - x, Math.round((f[2] - f[0]) * w0));
        int h = Math.min(h0 - y, Math.round((f[3] - f[1]) * h0));
        if (w <= 0 || h <= 0) {
            return src;
        }
        if (x == 0 && y == 0 && w == w0 && h == h0) {
            return src;
        }
        return Bitmap.createBitmap(src, x, y, w, h);
    }

    private static void safeRecycle(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        try {
            bitmap.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "bitmap recycle failed", t);
        }
    }

    private void applyOcrResult(ProbeOcr.Result result) {
        ProbeState state = ProbeState.get();
        state.lastOcrLines = result.lines;
        state.lastOcrCostMs = result.costMs;
        String text = result.text;
        if (text.length() > 400) {
            text = text.substring(0, 400) + "…";
        }
        state.lastOcrText = text;
        state.notifyChanged();
    }

    /**
     * OCR 跑完后自动归组落库（M1-2）。
     *
     * <p>放后台线程：388 帧的读取 + 分组约几十毫秒到数百毫秒，但落库不该阻塞 OCR 回调线程。
     * 结果写一份 {@code probe/ingest.json}，方便 {@code adb pull} 回来和 PC 脚本对账。</p>
     */
    private void startIngestAfterOcr(final File ocrDir) {
        if (ocrDir == null) {
            return;
        }
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                final long since = sessionSinceMs > 0 ? sessionSinceMs - 5000L : 0L;
                HackIngest.Summary s = HackIngest.ingest(ocrDir, LootDb.get(app),
                        SettingsPrefs.groupingOptions(app), SettingsPrefs.hudMaxItems(app), since);
                File root = ProbeReport.probeDir(app);
                if (root != null) {
                    writeText(new File(root, "ingest.json"), s.toJson());
                }
                Log.i(TAG, "ingest: " + s.brief());
                appendEvent("ingest " + s.brief());
                FrameStore.prune(app, FrameStore.DEFAULT_KEEP);
            } catch (Throwable t) {
                reportError("归组落库失败", t);
            }
        }, "loot-ingest").start();
    }

    /**
     * 面板监视（1 fps）：只 OCR 面板窄带，不存帧、不跑全屏 OCR。
     *
     * <p>命中面板（有物品行或识别出面板类型）才保存这一帧的 OCR 文本并入库，
     * 然后把状态切回待机。超时（45 s）也回待机，避免一直空转。</p>
     */
    /** probe 目录下的元数据文件（门等级 / 结果页成绩）。 */
    private File hackContextFile() {
        File dir = ProbeReport.probeDir(this);
        return dir == null ? null : new File(dir, "hack-context.json");
    }

    /**
     * 环形缓冲采一帧（方案 B）：只在「关键窗口且没在录制」时采，
     * 半分辨率 JPEG（约 60~90 KB），保留最近 2 s。
     */
    private void captureRingFrame(long nowMs) {
        if (nowMs - lastRingMs < RING_INTERVAL_MS) {
            return;
        }
        lastRingMs = nowMs;
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null) {
            return;
        }
        try {
            int w = Math.max(1, bmp.getWidth() / 2);
            int h = Math.max(1, bmp.getHeight() / 2);
            Bitmap small = Bitmap.createScaledBitmap(bmp, w, h, false);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(96 * 1024);
            small.compress(Bitmap.CompressFormat.JPEG, 80, bos);
            if (small != bmp) {
                small.recycle();
            }
            ring.addLast(new RingFrame(nowMs, bos.toByteArray()));
            while (ring.size() > RING_MAX
                    || (ring.peekFirst() != null && nowMs - ring.peekFirst().tsMs > RING_SPAN_MS)) {
                ring.removeFirst();
            }
        } catch (Throwable t) {
            Log.w(TAG, "ring capture failed", t);
        }
    }

    /**
     * 把环形缓冲里的帧落盘（触发式，方案 B）：只在真的要用到时写盘。
     * 文件名带 {@code _ring}，随普通帧一起被批量 OCR 覆盖，也可以 adb pull 人工回看。
     */
    private void flushRing(String reason) {
        if (ring.isEmpty()) {
            return;
        }
        File dir = framesDir(this);
        if (dir == null) {
            ring.clear();
            return;
        }
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US);
        int n = 0;
        for (RingFrame f : ring) {
            File out = new File(dir, "frame_" + fmt.format(new java.util.Date(f.tsMs)) + "_ring.jpg");
            try {
                java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                try {
                    fos.write(f.jpeg);
                } finally {
                    fos.close();
                }
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "ring flush failed", t);
            }
        }
        ring.clear();
        appendEvent("ring flushed " + n + " frames (" + reason + ")");
    }

    /**
     * 从提示屏数符格（「开始！⬡⬡⬡⬡」那一排六边形）。
     *
     * <p>实测带：y 11.5%~19%（再宽会把「开始！」和倒计时卷进来，数成 3 格）；
     * 亮度阈值 150（暗紫外框也能过阈值）。结果写进 HackContext，归组时挂到记录上。</p>
     */
    private void countSlotsFromPromptScreen() {
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null) {
            return;
        }
        final int w = bmp.getWidth();
        final int h = bmp.getHeight();
        int[] pixels = new int[w * h];
        try {
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        } catch (Throwable t) {
            return;
        }
        int n = ResultPageReader.slotCountInBand(pixels, w, h, 0.115, 0.190, 150);
        if (n < 2 || n > 6) {
            appendEvent("prompt slots? n=" + n + "（忽略）");
            return;
        }
        hackContext.addGlyphSlots(System.currentTimeMillis(), n);
        saveHackContext();
        appendEvent("prompt slots=" + n);
    }

    /** probe 目录下的命令频道时间线（M3-3）。 */
    private File commandsFile() {
        File dir = ProbeReport.probeDir(this);
        return dir == null ? null : new File(dir, "commands.json");
    }

    /** 命令频道是否还在屏幕上（检测到后一段时间内视为仍在）。 */
    private boolean commandChannelActive(long nowMs) {
        return commandModeUntilMs > 0L && nowMs < commandModeUntilMs;
    }

    /** 探「命令频道」标题（窄带 OCR，2 s 一次）。 */
    private void probeCommandChannel(long nowMs) {
        if (nowMs - lastCommandTitleProbeMs < COMMAND_TITLE_PROBE_MS) {
            return;
        }
        lastCommandTitleProbeMs = nowMs;
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null) {
            return;
        }
        List<float[]> rects = new ArrayList<>();
        rects.add(new float[]{0.15f, 0.040f, 0.85f, 0.100f});
        recognizeRegions(bmp, rects, 0, new StringBuilder(), 0, 0L, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result r) {
                String t = r.text == null ? "" : r.text.replace("[roi1]", "");
                boolean isChannel = t.contains("命令频道") || t.contains("命令頻道")
                        || t.contains("COMMAND");
                if (isChannel) {
                    commandModeUntilMs = SystemClock.elapsedRealtime() + COMMAND_MODE_IDLE_MS;
                    burstUntilMs = SystemClock.elapsedRealtime() + COMMAND_MODE_IDLE_MS;
                    lastCommandStrokeMs = 0L;
                    appendEvent("command channel detected");
                    // 命令频道和符阵用同一个点阵：点的位置先被检测到就会误开录，
                    // 这里把它停掉并**丢弃**这次录制（不跑 OCR/入库），否则会产出假 hack。
                    if (recording) {
                        discardEpisode = true;
                        appendEvent("record discarded: 命令频道");
                        handleRecordStop();
                    }
                } else if (!t.trim().isEmpty() && commandModeUntilMs > 0L) {
                    // 标题读得到、但不是「命令频道」→ 已离开命令频道，立刻退出模式，
                    // 否则宽限期内的真 hack 会被一直跳过。
                    commandModeUntilMs = 0L;
                    appendEvent("command channel left");
                }
            }

            @Override
            public void onError(Throwable t) {
                // 下一拍再试
            }
        });
    }

    /** 命令频道里读笔画 → 4 个指令词之一（M3-3）。 */
    private void commandStrokeTick(long nowMs) {
        if (nowMs - lastCommandStrokeMs < COMMAND_STROKE_MS) {
            return;
        }
        if (nowMs - lastCommandRecordedMs < COMMAND_COOLDOWN_MS) {
            return;
        }
        lastCommandStrokeMs = nowMs;
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null || glyphLayout == null) {
            return;
        }
        final int fw = bmp.getWidth();
        final int fh = bmp.getHeight();
        if (commandPixels == null || commandPixels.length != fw * fh) {
            commandPixels = new int[fw * fh];
        }
        try {
            bmp.getPixels(commandPixels, 0, fw, 0, 0, fw, fh);
        } catch (Throwable t) {
            return;
        }
        GlyphStrokeReader.Result stroke =
                GlyphStrokeReader.read(commandPixels, fw, fh, glyphLayout, null);
        if (stroke == null || stroke.visited.size() < 2) {
            return;
        }
        CommandVocab.Kind kind = CommandVocab.classify(stroke.visited, stroke.edges);
        if (kind == CommandVocab.Kind.UNKNOWN) {
            // 空笔迹、以及「某个指令画到一半」的中间态都不记（实测 COMPLEX 会先出现 [3-4,3-5]）
            if (!stroke.edges.isEmpty() && !CommandVocab.isPartialOfAny(stroke.edges)) {
                appendEvent("command unresolved edges=" + stroke.edges + " visited=" + stroke.visited);
                saveLatestFrame();   // 留现场图，便于事后核对节点编号
            }
            return;
        }
        CommandLog.Entry e = new CommandLog.Entry();
        e.tsMs = System.currentTimeMillis();
        e.kind = kind;
        e.status = "confirmed";
        CommandLog.append(commandsFile(), e);
        // 调试：把被经过的节点顺序也记下来，节点编号对不上时一眼能看出来
        appendEvent("command nodes visited=" + stroke.visited);
        saveLatestFrame();   // 调试：留一张识别时刻的现场图（核对节点/边对不对）
        appendEvent("command " + kind.name() + " " + CommandVocab.describe(kind)
                + " g=" + CommandVocab.nodesOf(kind) + " edges=" + stroke.edges);
        lastCommandRecordedMs = nowMs;
        commandModeUntilMs = nowMs + 1500L;
    }

    /**
     * 首次使用时把 hack-context.json 里的历史读回来。
     *
     * <p>坑（2026-11-08 实测）：服务重启后 {@code hackContext} 是空对象，
     * 第一次保存就把整个文件**覆盖**成只剩新数据——之前的门等级/结果页/符格全丢，
     * 重新归组时老记录的门等级变成 -1。所以必须先 load 再追加。</p>
     */
    private void ensureHackContextLoaded() {
        if (hackContextLoaded) {
            return;
        }
        hackContextLoaded = true;
        try {
            File f = hackContextFile();
            if (f == null || !f.isFile()) {
                return;
            }
            HackContext old = HackContext.load(f);
            hackContext.portalLevels.addAll(old.portalLevels);
            hackContext.results.addAll(old.results);
            hackContext.glyphSlots.addAll(old.glyphSlots);
        } catch (Throwable t) {
            Log.w(TAG, "load hack context failed", t);
        }
    }

    private void saveHackContext() {
        ensureHackContextLoaded();
        hackContext.save(hackContextFile());
    }

    /**
     * M3-2：待机时读门界面左上角的等级数字（ADR-028：只读，不估算）。
     *
     * <p>画符 hack 必须先开门界面，所以读到之后，入库时按「不晚于 hack 开始且 3 分钟内」
     * 就近挂到那次 hack 上。</p>
     */
    private void probePortalLevel(long nowMs) {
        if (lastPortalProbeMs != 0L && nowMs - lastPortalProbeMs < PORTAL_PROBE_INTERVAL_MS) {
            return;
        }
        lastPortalProbeMs = nowMs;
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null) {
            return;
        }
        // 颜色判据只需要左上角那一小块，**不要**整帧 getPixels：
        // 1264×2780 的 int[] 是 14 MB，每 2 s 分一次会让 GC 一直忙（后台服务尤其要省）。
        final int fw = bmp.getWidth();
        final int fh = bmp.getHeight();
        // 门界面等级数字的实测位置：
        //   ① 普通门界面（frame_20261102_210127_572）：数字 x 2.5%~9%、y 7.5%~13%；
        //   ② **无人机视角**（frame_20261103_114649_758）：信息卡整体下移，数字在 y 13%~16%。
        // 所以区域取 x 0~16%、y 6%~19%，两种布局都覆盖（ADR-038）。
        final float pl = 0.00f;
        final float pt = 0.06f;
        final float pr = 0.16f;
        final float pb = 0.19f;
        final int cropX = Math.max(0, (int) (fw * pl));
        final int cropY = Math.max(0, (int) (fh * pt));
        final int cropW = Math.max(1, Math.min(fw - cropX, (int) (fw * pr) - cropX));
        final int cropH = Math.max(1, Math.min(fh - cropY, (int) (fh * pb) - cropY));
        final int[] regionPixels = new int[cropW * cropH];
        try {
            bmp.getPixels(regionPixels, 0, cropW, cropX, cropY, cropW, cropH);
        } catch (Throwable t) {
            return;
        }
        final int regionWidth = cropW;
        final int regionHeight = cropH;
        List<float[]> rects = new ArrayList<>();
        rects.add(new float[]{pl, pt, pr, pb});
        recognizeRegions(bmp, rects, 0, new StringBuilder(), 0, 0L, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result r) {
                String text = r.text == null ? "" : r.text.replace("[roi1]", "").trim();
                int ocrLevel = ResultPageReader.parsePortalLevel(text);
                int colorLevel = ResultPageReader.levelFromRegion(
                        regionPixels, regionWidth, regionHeight, 0.0, 0.0, 1.0, 1.0);
                // 颜色是主判据（门界面的大号数字按等级染色，见 ADR-029）；
                // OCR 数字只做交叉验证：两者都读到且不一致时记一条事件，仍以颜色为准。
                // ADR-046：颜色与 OCR 都读到却不一致 -> 标记 conflict（导出 portal_level_conflict=true）
                int level = colorLevel > 0 ? colorLevel : ocrLevel;
                final boolean conflict = colorLevel > 0 && ocrLevel > 0 && colorLevel != ocrLevel;
                if (level > 0) {
                    hackContext.addPortalLevel(System.currentTimeMillis(), level, conflict);
                    saveHackContext();
                    appendEvent("portal level=" + level
                            + " color=" + colorLevel + " ocr=" + ocrLevel
                            + (conflict ? " CONFLICT" : ""));
                }

            }
            @Override
            public void onError(Throwable t) {
                // 下一拍再试
            }
        });
    }

    /**
     * M3-1：读结果页的「入侵奖励 / 速度奖励」。
     *
     * <p>结果页在符阵结束后立刻出现，带文字的掉落面板要等玩家点掉它才出现，
     * 所以面板监视里交替探测两者。符格数暂不取（爆光会粘连，见 M3 文档 TODO）。</p>
     */
    private void probeResultPage(long nowMs) {
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            return;
        }
        if (bmp == null) {
            return;
        }
        List<float[]> rects = new ArrayList<>();
        // 结果页卡片实测范围（frame_20261103_123943_461）：卡片 y≈33.5%~69%，
        // 「入侵奖励 86%」在上半、「速度奖励 76%」在下半。原 ROI（y 26%~56%）把速度奖励切掉了。
        rects.add(new float[]{0.060f, 0.300f, 0.940f, 0.700f});
        recognizeRegions(bmp, rects, 0, new StringBuilder(), 0, 0L, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result r) {
                String text = r.text == null ? "" : r.text;
                if (!ResultPageReader.isResultPage(text)) {
                    return;
                }
                // 结果页刚弹出时是「入侵奖励: • • •」动画，数字要 ~1.5 s 后才出现
                // （实测 12:39:41.5 是三颗点、12:39:43.4 才有 86%/76%）。
                // 所以记下"见过结果页"，由调度层高频重试，直到拿到数字。
                lastResultPageSeenMs = nowMs;
                burstUntilMs = Math.max(burstUntilMs, nowMs + BURST_SPAN_MS);
                int[] bonuses = ResultPageReader.parseBonuses(text);
                if (bonuses[0] < 0 && bonuses[1] < 0) {
                    return;   // 只有动画、没有数字：这一帧不记
                }
                HackContext.ResultPage rp = new HackContext.ResultPage();
                rp.tsMs = System.currentTimeMillis();
                rp.state = "success";
                rp.glyphCount = -1;
                rp.hackingBonus = bonuses[0];
                rp.speedBonus = bonuses[1];
                hackContext.addResult(rp);
                saveHackContext();
                resultBonusCaptured = true;
                // 百分比不是固定值（120%/70% 只是样本）。实测规则（所有者 2026-11-03）：
                // **速度奖励 0% ⇒ 画符没画完整/画错**——hack 成功但 glyph 失败。
                // 所以 speed 就是现成的「画符质量」信号，不用额外识别符格。
                final String glyph = bonuses[1] == 0 ? "MISS"
                        : bonuses[1] < 0 ? "UNKNOWN" : "OK";
                appendEvent("result page hacking=" + bonuses[0] + " speed=" + bonuses[1]
                        + " glyph=" + glyph
                        + ("MISS".equals(glyph) ? "（速度奖励 0% → 画符未完成/有误）" : ""));
            }

            @Override
            public void onError(Throwable t) {
                // 忽略
            }
        });
    }
    private void panelWatchTick(long nowMs) {
        if (panelWatchStartMs == 0L) {
            panelWatchStartMs = nowMs;
            appendEvent("panel watch start");
        }
        if (lastPanelProbeMs != 0L && nowMs - lastPanelProbeMs < PANEL_PROBE_INTERVAL_MS) {
            return;
        }
        lastPanelProbeMs = nowMs;
        if (nowMs - panelWatchStartMs > PANEL_WATCH_TIMEOUT_MS) {
            stage = Stage.IDLE;
            appendEvent("panel watch timeout " + (nowMs - panelWatchStartMs) + "ms");
            return;
        }
        final Bitmap bmp;
        try {
            bmp = buildBitmapFromCache();
        } catch (Throwable t) {
            Log.w(TAG, "panel watch: 取帧失败", t);
            return;
        }
        if (bmp == null) {
            return;
        }
        // 交替：偶数拍 OCR 面板窄带，奇数拍 OCR 结果页条带
        panelProbeTicks++;
        // 结果页刚被看到（且还没拿到数字）时优先高频重试——它只活 1~2 s
        if (lastResultPageSeenMs > 0 && nowMs - lastResultPageSeenMs < 4000L && !resultBonusCaptured) {
            probeResultPage(nowMs);
            return;
        }
        if (panelProbeTicks % 2 == 0) {
            probeResultPage(nowMs);
            return;
        }
        final List<float[]> rects = parseRoi(RoiPrefs.get(this));
        if (rects.isEmpty()) {
            safeRecycle(bmp);
            appendEvent("panel watch: 没有 ROI（先校准）");
            return;
        }
        // M4：面板这一路要**保留源图**并在回调里取像素（稀有度条 / 数量红字），
        // 所以 recycleSource=false，回收责任移进回调的 finally。
        final List<ProbeOcr.Line> ocrLines = new ArrayList<>();
        recognizeRegions(bmp, rects, 0, new StringBuilder(), 0, 0L, ocrLines, false,
                new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result r) {
                try {
                    PanelParser.Result parsed = PanelParser.parse(r.text);
                    final String raw = r.text == null ? "" : r.text;
                    final boolean failish = raw.contains("失败") || raw.contains("故障")
                            || raw.contains("冷却") || raw.contains("无法");
                    final boolean isPanel = PanelParser.looksLikePanel(raw, parsed) || failish;
                    appendEvent("panel probe type=" + parsed.type + " items=" + parsed.items.size()
                            + " header=" + parsed.header + (isPanel ? " HIT" : ""));
                    if (isPanel) {
                        panelHit(r.text, parsed, ocrLines, bmp);
                    } else if (panelHits > 0) {
                        // 面板之间的空档是**正常现象**（原始掉落面板 → 奖励面板中间可能隔几秒）。
                        // 早前这里是「下一次探测没命中就收工」，实测 11:46 那次只抓到 1 帧就结束，
                        // 结果 0 条入库。改成「安静 PANEL_QUIET_FINISH_MS 才收工」。
                        if (nowMs - lastPanelHitMs >= PANEL_QUIET_FINISH_MS) {
                            finishPanelCapture();
                        }
                    }
                } finally {
                    safeRecycle(bmp);
                }
            }

            @Override
            public void onError(Throwable t) {
                safeRecycle(bmp);
                appendEvent("panel probe error " + t);
            }
        });
    }

    /**
     * 面板命中一帧：保存当前帧 + 它的 OCR 文本。
     *
     * <p>一个掉落面板可能分帧出现（原始掉落 / 奖励物品），所以最多抓 3 帧再入库。
     * 保存与入库都排在**同一个 IO 线程**上，保证「先写完 txt 再入库」的顺序
     * （否则第 3 帧时入库可能先跑，读不到刚写的文件）。</p>
     */
    private void panelHit(final String text, final PanelParser.Result parsed,
                          final List<ProbeOcr.Line> lines, final Bitmap frame) {
        panelHits++;
        lastPanelHitMs = SystemClock.elapsedRealtime();
        flushRing("panel-hit");
        appendEvent("panel hit #" + panelHits);
        // 一个 hack 的所有面板帧最后合成**两个**文本文件（base / bonus）再入库：
        // 早前每帧写一个 txt，同一面板不同帧的物品集合不完全相同时会被归成多条记录
        // （实测 15:21:46 一次 hack 变成 4 条）。
        boolean bonus = parsed.type == PanelParser.PanelType.BONUS;
        // M4：就在这一帧上把像素读数取出来（错过这一帧，像素就没了）
        readRowFacts(parsed.items, lines, frame, bonus ? LootDb.PANEL_BONUS : LootDb.PANEL_PORTAL);
        synchronized (panelTextLock) {
            if (panelEpisodeTs == 0L) {
                panelEpisodeTs = System.currentTimeMillis();
            }
            String prev = bonus ? panelBonusText : panelBaseText;
            String merged = (prev == null ? "" : prev + "\n") + text;
            if (bonus) {
                panelBonusText = merged;
            } else {
                panelBaseText = merged;
            }
        }
        final boolean last = panelHits >= 3;
        if (last) {
            stage = Stage.IDLE;
            panelHits = 0;
        }
        postToIo(new Runnable() {
            @Override
            public void run() {
                saveLatestFrame();     // 留图作证据；文本在收尾时合并写
                if (last) {
                    flushPanelTextsAndIngest();
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // M4：逐行像素读数（稀有度条 / 数量红字 / slot）
    // ------------------------------------------------------------------

    /**
     * 在**面板命中这一帧**上逐行读像素。
     *
     * <p>三件事：</p>
     * <ol>
     *   <li><b>红字倍率</b>：数量文本框（{@code x2} 那一段）里 85% 以上是红色 → 命中倍率；</li>
     *   <li><b>稀有度</b>：只有「同一种物品有多种稀有度」的物品才读（见 {@link RarityCatalog}），
     *       读取区域以数量文本框为锚点向左量（见 {@link GearColorReader#rarityMeterRect}）；</li>
     *   <li><b>slot</b>：规范定义是「行×2+列」，用数量文本框的位置就能算出来。</li>
     * </ol>
     *
     * <p>为什么都以「数量文本框」为锚点：它是这一行里位置最确定的元素
     * （等级色、物品图标、名称长度都会变，数量永远紧跟在等级后面）。</p>
     */
    private void readRowFacts(java.util.List<PanelParser.Item> items,
                              java.util.List<ProbeOcr.Line> lines, Bitmap frame, String panel) {
        if (items == null || items.isEmpty() || lines == null || lines.isEmpty() || frame == null) {
            return;
        }
        final int fw = frame.getWidth();
        final int fh = frame.getHeight();
        // 一帧里所有「数量文本段」按阅读顺序排队，供物品行认领（每个只能用一次）
        final java.util.List<GearCountBoxes.Box> boxes = collectCountBoxes(lines);
        if (boxes.isEmpty()) {
            // ML Kit 有时把等级和数量并成一段（{@code L4x2}），这时认不出数量文本框，
            // 红字倍率与稀有度条都读不了——记一条事件，方便事后判断是不是 OCR 结构变了
            if (!items.isEmpty()) {
                appendEvent("panel facts: 没有独立数量文本框（items=" + items.size() + "）");
            }
            return;
        }

        // ---- 1) 逐行挂数量框 + 读色 ----
        int read = 0;
        int noBox = 0;
        for (PanelParser.Item it : items) {
            GearCountBoxes.Box box = claim(boxes, it);
            String canonical = ItemCatalog.canonical(it.name);
            boolean needMeter = RarityCatalog.needsPixelRead(canonical);

            // 连数量段都没有（整行文字被并成一段、或名字没认出来）：只能靠列几何定位稀有度条
            ProbeOcr.Line fallbackLine = (box == null || !box.isWholeCount())
                    ? findItemLine(lines, it) : null;
            if (box == null && (fallbackLine == null || !needMeter)) {
                noBox++;
                continue;
            }

            PanelFacts.Row row = new PanelFacts.Row();
            row.panel = panel;
            row.level = it.level == null ? "" : it.level;
            row.count = it.count == null ? "" : it.count;
            row.name = it.name == null ? "" : it.name;

            int anchorX;
            int anchorY;
            if (box != null) {
                // ① 红字倍率：只框住数量文字（等级 L4/L5 自带红/粉色，框大了必然误判）
                //    带等级的物品必须拿到「整段就是数量」的干净框才读 —— 否则按比例裁出来的
                //    区域可能扫到等级字形，红色 L4 会被误判成「命中倍率」。没有等级的物品
                //    （mod / Portal Key）旁边没有彩色字形，按比例裁就够了。
                boolean levelFree = it.level == null || it.level.isEmpty();
                if (box.isWholeCount() || levelFree) {
                    Shot q = shot(frame, box.qtyLeft(), box.top,
                            box.qtyWidth(), box.height());
                    if (q != null) {
                        row.multiplied = GearColorReader.readQuantityColor(q.pixels, q.w, q.h);
                        // 读到红字才留证：红字是所有者要统计的东西，事后必须能核对是不是误判
                        if (Boolean.TRUE.equals(row.multiplied)) {
                            dumpCrop(q, "qty", it.name, "red");
                        }
                    }
                }
                anchorX = box.centerX();
                anchorY = box.centerY();
            } else {
                anchorX = fallbackLine.box.centerX();
                anchorY = fallbackLine.box.centerY();
            }

            // ② 稀有度：只有多稀有度物品才有条可读
            if (needMeter) {
                int[] rect;
                if (box != null && box.isWholeCount()) {
                    // 整段就是数量 → 用它当锚点（最准）
                    rect = GearColorReader.rarityMeterRect(fw, fh, box.qtyLeft(), anchorY);
                } else {
                    // 数量被并进一整行 / 根本没有 → 按列几何定位（斜条左右各留 ~20 px 余量）
                    int column = anchorX < fw / 2f ? 0 : 1;
                    rect = GearColorReader.rarityMeterRectByColumn(fw, fh, column, anchorY);
                }
                if (rect != null) {
                    Shot m = shot(frame, rect[0], rect[1], rect[2], rect[3]);
                    if (m != null) {
                        row.readRarity = GearColorReader.readRarity(m.pixels, m.w, m.h);
                        // 读到值才留证：稀有度直接进 CSV，读错了是静默数据污染，必须可回查
                        if (row.readRarity != null) {
                            dumpCrop(m, "rarity", it.name, row.readRarity);
                        }
                    }
                }
            }

            // ③ slot：列由左右半屏定，行由竖向聚类定（见 assignSlots）
            row.slot = -1;      // 占位，稍后统一算
            row.anchorX = anchorX;
            row.anchorY = anchorY;
            mergeFact(panel.equals(LootDb.PANEL_BONUS) ? panelBonusFacts : panelBaseFacts, row);
            read++;
        }

        // ---- 2) slot：按 anchorY 聚类出行号，行×2+列 ----
        assignSlots(panel.equals(LootDb.PANEL_BONUS) ? panelBonusFacts : panelBaseFacts, fw);

        java.util.Map<String, PanelFacts.Row> map = panel.equals(LootDb.PANEL_BONUS)
                ? panelBonusFacts : panelBaseFacts;
        if (read > 0 || noBox > 0) {
            appendEvent("panel facts " + panel + " rows=" + read + "/" + items.size()
                    + " boxes=" + boxes.size()
                    + " multiplied=" + countTrue(map) + " rarity=" + countRarity(map));
        }
    }

    /** 数量段定位（纯 Java，逻辑与离线回归都在 {@link GearCountBoxes}）。 */
    private static java.util.List<GearCountBoxes.Box> collectCountBoxes(
            java.util.List<ProbeOcr.Line> lines) {
        java.util.List<GearCountBoxes.Box> out = new java.util.ArrayList<>();
        for (ProbeOcr.Line line : lines) {
            if (line.words == null) {
                continue;
            }
            for (ProbeOcr.Word w : line.words) {
                if (w.box == null) {
                    continue;
                }
                GearCountBoxes.Box box = GearCountBoxes.of(
                        line.text, w.text, w.box.left, w.box.top, w.box.right, w.box.bottom);
                if (box != null) {
                    out.add(box);
                }
            }
        }
        return out;
    }

    /** 给一件物品认领数量段。 */
    private static GearCountBoxes.Box claim(java.util.List<GearCountBoxes.Box> boxes,
                                            PanelParser.Item it) {
        return GearCountBoxes.claim(boxes, it.level, it.count, it.name);
    }

    /** 找「这一行里出现了物品名或等级」的 OCR 行（没有数量文本框时用来取行中心 Y）。 */
    private static ProbeOcr.Line findItemLine(java.util.List<ProbeOcr.Line> lines,
                                              PanelParser.Item it) {
        String name = PanelParser.normalize(it.name == null ? "" : it.name);
        String level = PanelParser.normalize(it.level == null ? "" : it.level);
        for (ProbeOcr.Line line : lines) {
            if (line.box == null) {
                continue;
            }
            String lineNorm = PanelParser.normalize(line.text == null ? "" : line.text);
            if ((!name.isEmpty() && lineNorm.contains(name))
                    || (!level.isEmpty() && lineNorm.contains(level))) {
                return line;
            }
        }
        return null;
    }

    /** 两帧读数必须一致；矛盾就置空（宁可不写，也不写错的）。 */
    private static void mergeFact(java.util.Map<String, PanelFacts.Row> target, PanelFacts.Row row) {
        PanelFacts.Row prev = target.get(row.key());
        if (prev == null) {
            target.put(row.key(), row);
            return;
        }
        if (row.multiplied != null) {
            if (prev.multiplied == null) {
                if (!prev.multipliedConflict) {
                    prev.multiplied = row.multiplied;
                }
            } else if (!prev.multiplied.equals(row.multiplied)) {
                prev.multiplied = null;
                prev.multipliedConflict = true;
            }
        }
        if (row.readRarity != null && !row.readRarity.isEmpty()) {
            if (prev.readRarity == null || prev.readRarity.isEmpty()) {
                if (!prev.rarityConflict) {
                    prev.readRarity = row.readRarity;
                }
            } else if (!prev.readRarity.equals(row.readRarity)) {
                prev.readRarity = null;
                prev.rarityConflict = true;
            }
        }
        // slot 只取第一次算出来的（同一面板不会变）
        if (prev.slot == null || prev.slot < 0) {
            prev.slot = row.slot;
        }
    }

    /**
     * 把一批读数按竖向位置聚类成行，再按「行×2+列」写 slot。
     *
     * <p>规范里 slot 就是面板上的网格位置；两列布局下同一行的两件物品 y 几乎相同、
     * 不同行相差一个行高，所以按 y 聚类就够了。</p>
     */
    private static void assignSlots(java.util.Map<String, PanelFacts.Row> facts, int frameW) {
        if (facts.isEmpty()) {
            return;
        }
        java.util.List<PanelFacts.Row> rows = new java.util.ArrayList<>(facts.values());
        rows.sort((a, b) -> Float.compare(a.anchorY, b.anchorY));
        int slotRows = 0;
        float lastY = Float.NaN;
        for (PanelFacts.Row r : rows) {
            if (Float.isNaN(lastY) || Math.abs(r.anchorY - lastY) > 24f) {
                slotRows++;
                lastY = r.anchorY;
            }
            int column = r.anchorX < frameW / 2f ? 0 : 1;
            r.slot = (slotRows - 1) * 2 + column;
        }
    }

    private static int countTrue(java.util.Map<String, PanelFacts.Row> facts) {
        int n = 0;
        for (PanelFacts.Row r : facts.values()) {
            if (Boolean.TRUE.equals(r.multiplied)) {
                n++;
            }
        }
        return n;
    }

    private static int countRarity(java.util.Map<String, PanelFacts.Row> facts) {
        int n = 0;
        for (PanelFacts.Row r : facts.values()) {
            if (r.readRarity != null && !r.readRarity.isEmpty()) {
                n++;
            }
        }
        return n;
    }

    /** 从整帧取一小块像素（只分配这一块的 int[]，绝不整帧 getPixels）。 */
    private static final class Shot {
        int[] pixels;
        int w;
        int h;
    }

    /**
     * 把「读色依据」的那一小块存成 PNG（审计留证）。
     *
     * <p>为什么必须留：稀有度会直接写进 CSV 的 {@code rarity}，读错了是**静默的数据污染**，
     * 而裁剪图只有采集那一帧才有。所以读到一个值就把当时的像素存下来，
     * 事后 {@code adb pull} 回来放大看一眼就能判定对错。放在 {@code probe/rarity/}。</p>
     */
    private void dumpCrop(Shot s, String kind, String item, String verdict) {
        if (s == null || s.pixels == null) {
            return;
        }
        try {
            File dir = new File(ProbeReport.probeDir(this), "rarity");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            Bitmap bmp = Bitmap.createBitmap(s.w, s.h, Bitmap.Config.ARGB_8888);
            bmp.setPixels(s.pixels, 0, s.w, 0, 0, s.w, s.h);
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US);
            String name = fmt.format(new java.util.Date()) + "_" + kind + "_"
                    + safeFileName(item) + "_" + verdict + "_" + s.w + "x" + s.h + ".png";
            File out = new File(dir, name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            bmp.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "dump crop failed", t);
        }
    }

    /** 文件名里只留安全字符（物品名是中文，保留字母/数字/中文，其余换成下划线）。 */
    private static String safeFileName(String s) {
        if (s == null || s.isEmpty()) {
            return "unknown";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length() && sb.length() < 24; i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() == 0 ? "unknown" : sb.toString();
    }

    private static Shot shot(Bitmap bmp, int left, int top, int w, int h) {
        if (bmp == null || bmp.isRecycled()) {
            return null;
        }
        int l = Math.max(0, left);
        int t = Math.max(0, top);
        int ww = Math.min(w, bmp.getWidth() - l);
        int hh = Math.min(h, bmp.getHeight() - t);
        if (ww <= 0 || hh <= 0) {
            return null;
        }
        Shot s = new Shot();
        s.w = ww;
        s.h = hh;
        s.pixels = new int[ww * hh];
        try {
            bmp.getPixels(s.pixels, 0, ww, l, t, ww, hh);
        } catch (Throwable e) {
            return null;
        }
        return s;
    }

    /** 面板消失（不足 3 帧）：收尾入库。 */
    private void finishPanelCapture() {
        if (panelHits == 0) {
            stage = Stage.IDLE;
            return;
        }
        appendEvent("panel finish hits=" + panelHits);
        panelHits = 0;
        stage = Stage.IDLE;
        postToIo(new Runnable() {
            @Override
            public void run() {
                flushPanelTextsAndIngest();
            }
        });
    }

    /** 把本次面板 episode 的 base / bonus 文本各写成**一个**文件，然后入库。 */
    private void flushPanelTextsAndIngest() {
        File dir = ocrDir();
        String base;
        String bonus;
        long ts;
        java.util.List<PanelFacts.Row> facts;
        synchronized (panelTextLock) {
            base = panelBaseText;
            bonus = panelBonusText;
            ts = panelEpisodeTs;
            panelBaseText = null;
            panelBonusText = null;
            panelEpisodeTs = 0L;
            // M4：像素读数与文本一起落盘（入库是事后从 .ocr.txt 重跑的，只放内存会丢）
            facts = new java.util.ArrayList<>(panelBaseFacts.values());
            facts.addAll(panelBonusFacts.values());
            panelBaseFacts.clear();
            panelBonusFacts.clear();
        }
        if (dir != null && ts > 0L) {
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US);
            if (base != null && !base.isEmpty()) {
                writeEpisodeText(dir, "frame_" + fmt.format(new java.util.Date(ts))
                        + "_e" + panelEpisode + "_base.roi.ocr.txt", base);
            }
            if (bonus != null && !bonus.isEmpty()) {
                // 奖励面板要排在原始面板之后：文件名时间 +1 s（同一 hack 内，不影响归组）
                writeEpisodeText(dir, "frame_" + fmt.format(new java.util.Date(ts + 1000L))
                        + "_e" + panelEpisode + "_bonus.roi.ocr.txt", bonus);
            }
            if (!facts.isEmpty()) {
                PanelFacts.save(new File(dir, PanelFacts.fileName(ts, panelEpisode)),
                        ts, panelEpisode, facts);
                appendEvent("panel facts saved e" + panelEpisode + " rows=" + facts.size());
            }
            appendEvent("panel episode e" + panelEpisode + " base=" + (base != null)
                    + " bonus=" + (bonus != null));
        }
        startIngestNow();
    }

    private void writeEpisodeText(File dir, String name, String text) {
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(new File(dir, name));
            try {
                fos.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } finally {
                fos.close();
            }
            appendEvent("panel saved " + name);
        } catch (Throwable t) {
            appendEvent("panel ocr write failed " + t);
        }
    }

    /** 面板收尾后的入库（IO 线程调用，保证在写完 txt 之后）。 */
    private void startIngestNow() {
        final File dir = ocrDir();
        if (dir == null) {
            return;
        }
        startIngestAfterOcr(dir);
    }
    /** frames/ocr 目录，按需创建。 */
    private File ocrDir() {        File base = framesDir(this);
        if (base == null) {
            return null;
        }
        File dir = new File(base, "ocr");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            return null;
        }
        return dir;
    }

    /**
     * 把 OCR 原文解析成结构化物品并落成 JSON。
     *
     * <p>后处理（图标噪声剥离 / 行锚点合并 / 词表纠错）全部在 {@link PanelParser} 里做，
     * 这里只负责输出。面板类型（BASE/BONUS/BOUNTY）一并写出，供统计侧区分
     * 「原始掉落」与「画符奖励」（ADR-011）。</p>
     */
    private void writeItemsJson(File outDir, String baseName, String rawText) {
        try {
            PanelParser.Result parsed = PanelParser.parse(rawText);
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\n");
            sb.append("  \"panelType\": \"").append(parsed.type.name()).append("\",\n");
            sb.append("  \"hackMode\": \"").append(parsed.mode.name()).append("\",\n");
            sb.append("  \"header\": ").append(jsonStr(parsed.header)).append(",\n");
            sb.append("  \"itemCount\": ").append(parsed.items.size()).append(",\n");
            sb.append("  \"items\": [");
            for (int i = 0; i < parsed.items.size(); i++) {
                PanelParser.Item it = parsed.items.get(i);
                sb.append(i == 0 ? "\n" : ",\n");
                sb.append("    {\"level\": ").append(jsonStr(it.level))
                        .append(", \"count\": ").append(jsonStr(it.count))
                        .append(", \"name\": ").append(jsonStr(it.name))
                        .append(", \"raw\": ").append(jsonStr(it.rawName))
                        .append(", \"corrected\": ").append(it.corrected).append('}');
            }
            sb.append(parsed.items.isEmpty() ? "]\n}\n" : "\n  ]\n}\n");
            writeText(new File(outDir, baseName + ".items.json"), sb.toString());
            Log.i(TAG, "items " + baseName + " type=" + parsed.type
                    + " header=" + parsed.header + " count=" + parsed.items.size());
        } catch (Throwable t) {
            reportError("写物品 JSON 失败: " + baseName, t);
        }
    }

    /** 最小 JSON 字符串转义（只处理本类会出现的字符）。 */
    private static String jsonStr(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private void writeText(File file, String content) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file);
            fos.write((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable t) {
            reportError("写 OCR 文本失败: " + file.getName(), t);
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable t) {
                    Log.w(TAG, "close ocr stream failed", t);
                }
            }
        }
    }

    private void handleWriteReport() {
        postToIo(new Runnable() {
            @Override
            public void run() {
                File file = ProbeReport.write(CaptureService.this);
                if (file != null) {
                    Log.i(TAG, "report ok: " + file.getAbsolutePath());
                }
                if (!capturing) {
                    // 没有抓屏会话时服务只是被临时拉起来写报告，写完就走
                    stopSelf();
                }
            }
        });
    }

    /** 优先丢到 IO 线程；IO 线程不可用（服务刚被拉起）时退回主线程，任务本身都很快。 */
    private void postToIo(Runnable task) {
        ensureIoThread();
        Handler handler = ioHandler;
        if (handler == null || !handler.post(task)) {
            mainHandler.post(task);
        }
    }

    /* ===================== 启动抓屏 ===================== */

    private void startCapture(int resultCode, Intent resultData) {
        if (resultData == null || resultCode != Activity.RESULT_OK) {
            throw new IllegalArgumentException("屏幕录制授权数据缺失（resultCode=" + resultCode + "）");
        }
        if (capturing) {
            stopCaptureInternal("restart");
        }
        ensureCaptureThread();
        ensureIoThread();

        WindowManager windowManager = getSystemService(WindowManager.class);
        if (windowManager == null) {
            throw new IllegalStateException("WindowManager 不可用");
        }
        Rect bounds = windowManager.getMaximumWindowMetrics().getBounds();
        int width = bounds.width();
        int height = bounds.height();
        int densityDpi = getResources().getDisplayMetrics().densityDpi;
        if (width <= 0 || height <= 0) {
            throw new IllegalStateException("屏幕尺寸异常: " + width + "x" + height);
        }
        if (densityDpi <= 0) {
            densityDpi = 320;
        }

        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (projectionManager == null) {
            throw new IllegalStateException("MediaProjectionManager 不可用");
        }

        // 注意：整屏（而非单个 App）由 Activity 侧的 createScreenCaptureIntent(config) 决定；
        // 这里拿到的 token 已经是「整屏」授权，直接用两参 getMediaProjection 即可。
        projection = projectionManager.getMediaProjection(resultCode, resultData);
        if (projection == null) {
            throw new IllegalStateException("getMediaProjection 返回 null（授权可能已失效或已用过）");
        }

        // ★ Android 14+ 必须在 createVirtualDisplay 之前注册回调，否则抛 SecurityException
        projectionCallback = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                onProjectionStopped();
            }
        };
        projection.registerCallback(projectionCallback, mainHandler);

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(imageListener, captureHandler);

        virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                captureHandler);
        if (virtualDisplay == null) {
            throw new IllegalStateException("createVirtualDisplay 返回 null");
        }

        // 重置帧计数与缓存
        framesProcessed = 0L;
        lastProcessedFrameMs = 0L;
        fpsWindowStartMs = SystemClock.elapsedRealtime();
        fpsWindowFrames = 0L;
        lastReportMs = 0L;
        lastBatteryReadMs = 0L;
        lastCpuSampleWallMs = 0L;
        lastCpuSampleCpuMs = 0L;
        synchronized (frameLock) {
            frameBytes = null;
            frameBytesLen = 0;
        }

        capturing = true;

        ProbeState state = ProbeState.get();
        state.capturing = true;
        state.sourceWidth = width;
        state.sourceHeight = height;
        state.virtualWidth = width;
        state.virtualHeight = height;
        state.densityDpi = densityDpi;
        state.frames = 0L;
        state.fps = 0f;
        state.meanLuma = 0f;
        state.lumaStdDev = 0f;
        state.distinctColors = 0;
        state.blackSuspected = false;
        state.startedAtMs = System.currentTimeMillis();
        state.lastFrameAtMs = 0L;
        state.thermalStatus = readThermalStatus();
        state.cpuPercent = 0f;
        state.batteryTempC = readBatteryTempC();
        state.notifyChanged();

        Log.i(TAG, "capture started: " + width + "x" + height + " dpi=" + densityDpi);
    }

    /** 系统/用户撤销投影时回调（主线程）。 */
    private void onProjectionStopped() {
        if (!capturing && projection == null) {
            return;
        }
        Log.i(TAG, "projection stopped by system/user");
        stopCaptureInternal("projection-stopped");
        stopForegroundBestEffort();
        stopSelf();
    }

    /* ===================== 帧处理 ===================== */

    /**
     * M5-3：更新「游戏是否在前台」。
     *
     * <p>三条防呆：</p>
     * <ol>
     *   <li>录制中或面板监视中**永不暂停**——那时用户肯定在游戏里，检测滞后不该吃掉帧；</li>
     *   <li>检测不可用（没权限/服务没开/读不到）返回 null → 按「在游戏里」处理，
     *       否则权限一撤采集就静默停摆；</li>
     *   <li>状态翻转才记日志，避免每 3 s 刷一条。</li>
     * </ol>
     */
    private void updateGamePaused(long nowMs) {
        if (recording || stage != Stage.IDLE) {
            // 正在吃帧，绝不暂停（检测滞后不该吃掉一次 hack）
            if (gamePaused) {
                gamePaused = false;
                appendEvent("resume analysis (mid-hack)");
            }
            nonGameSinceMs = 0L;
            return;
        }
        String mode = SettingsPrefs.gameDetectMode(this);
        if (ForegroundWatcher.MODE_OFF.equals(mode)) {
            gamePaused = false;
            nonGameSinceMs = 0L;
            return;
        }
        String fg = ForegroundWatcher.currentForeground(this);
        if (fg == null) {
            // 读不到就照常采：宁可费点电，也不能让采集静默停摆
            if (gamePaused) {
                gamePaused = false;
                appendEvent("resume analysis (detect unavailable)");
            }
            nonGameSinceMs = 0L;
            return;
        }
        boolean inGame = fg.equals(SettingsPrefs.gamePackage(this)) || isGameOverlay(fg);
        if (inGame) {
            nonGameSinceMs = 0L;
            if (gamePaused) {
                gamePaused = false;
                appendEvent("game in foreground -> resume analysis");
            }
            return;
        }
        // 不在游戏：先开始计时，**连续超过宽限期**才真的暂停（系统浮层只停 1~3 秒）
        if (nonGameSinceMs == 0L) {
            nonGameSinceMs = nowMs;
            appendEvent("not in game (" + fg + "), grace " + (PAUSE_GRACE_MS / 1000) + "s");
            return;
        }
        if (!gamePaused && nowMs - nonGameSinceMs >= PAUSE_GRACE_MS) {
            gamePaused = true;
            appendEvent("game left (" + fg + ") -> pause analysis");
        }
    }

    /** 这个包名是不是「游戏内浮层」（视为仍在游戏里）。 */
    private static boolean isGameOverlay(String pkg) {
        if (pkg == null) {
            return false;
        }
        for (String p : GAME_OVERLAY_PACKAGES) {
            if (p.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private void handleImage(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            if (!capturing) {
                // 正在停止：只要保证 finally 里 close 掉即可
                return;
            }
            long nowMs = SystemClock.elapsedRealtime();

            // M5-3：游戏不在前台时**暂停分析**（不 OCR、不缓存、不存帧），只按 2 s 拍空取一帧
            // 把缓冲区读掉。注意两种「不能暂停」：① 正在录制/面板监视（用户就在游戏里，
            // 检测可能滞后）；② 检测不可用（返回 null）——否则权限被撤销后采集会静默停摆。
            if (nowMs - lastForegroundCheckMs >= FOREGROUND_CHECK_MS) {
                lastForegroundCheckMs = nowMs;
                updateGamePaused(nowMs);
            }
            if (gamePaused) {
                if (lastProcessedFrameMs != 0L && nowMs - lastProcessedFrameMs < PAUSED_INTERVAL_MS) {
                    return;
                }
                lastProcessedFrameMs = nowMs;
                return;   // finally 里 close，缓冲区不积压
            }

            // 节流：空闲时 500 ms 一帧足够（省电），**录制时**按采集间隔走。
            // 早前固定 500 ms，导致把采集间隔改成 200 ms 也没用：实测仍只有 0.5 s/帧。
            long throttle;
            if (recording) {
                // 关键窗口（方案 A）：结算页/命令频道/面板都在这个窗口出现，0.5 s 的东西
                // 在 200 ms 采样下只有 2 帧，降到 100 ms 能拿到 5 帧。
                long eff = burstUntilMs > nowMs ? KEYWINDOW_INTERVAL_MS : recordIntervalMs;
                throttle = Math.max(60L, Math.min(FRAME_INTERVAL_MS, eff));
            } else if (stage == Stage.PANEL_WATCH) {
                throttle = PANEL_PROBE_INTERVAL_MS;
            } else {
                throttle = IDLE_INTERVAL_MS;
            }
            // 关键窗口内（不论哪个阶段）都提帧：0.5 s 的结算页只靠 1 s 采样必然踩空
            if (burstUntilMs > nowMs) {
                throttle = Math.min(throttle, KEYWINDOW_INTERVAL_MS);
            }
            if (lastProcessedFrameMs != 0L && nowMs - lastProcessedFrameMs < throttle) {
                return;
            }
            lastProcessedFrameMs = nowMs;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            int width = image.getWidth();
            int height = image.getHeight();
            if (rowStride <= 0 || pixelStride <= 0 || width <= 0 || height <= 0) {
                return;
            }

            FrameStats stats = analyzeFrame(buffer, width, height, rowStride, pixelStride);
            cacheLatestFrame(buffer, rowStride, pixelStride, width, height);
            // 命令频道（M3-3）画在同一个 11 点阵上：不先判断的话会被 auto-record 当成一次 hack。
            if (burstUntilMs > nowMs && !recording) {
                captureRingFrame(nowMs);
            }
            boolean cmdActive = commandChannelActive(nowMs);
            if (!recording) {
                // 命令模式期间也要继续探标题：否则宽限期内所有真正的 hack 都会被当成命令频道跳过
                // （实测 11-07 21:55 那次整个 hack 都没录到）。
                probeCommandChannel(nowMs);
                cmdActive = commandChannelActive(nowMs);
            }
            if (cmdActive && !recording) {
                commandStrokeTick(nowMs);
            } else {
                maybeAutoRecord(buffer, width, height, rowStride, pixelStride, nowMs);
            }
            if (stage == Stage.PANEL_WATCH && !recording) {
                panelWatchTick(nowMs);
            } else if (stage == Stage.GLYPH) {
                // 提示屏（「开始！⬡⬡⬡⬡」）在画符前 1~3 s 出现，是 hack_glyph_count 的权威来源
                // （结果页那排符格会爆光粘连，数不准，见 ADR-045）。
                if (!slotCountedThisHack && recording && recordedFrames >= 3) {
                    slotCountedThisHack = true;
                    countSlotsFromPromptScreen();
                }
                // 结果页在符阵结束后 0~1 s 出现，但「符阵消失」要等 GLYPH_GONE_MS(3.4 s) 才判定，
                // 那时结果页常常已经翻过去了（实测 11:46 那次 results 为空）。
                // 所以录制期间只要 800 ms 没再看到符阵，就先开始探结果页（小 ROI，1.5 s 一次）。
                // 一旦见过结果页（哪怕只有动画点）就切 400 ms 高频，抢在它消失前读到数字。
                final boolean warm = lastResultPageSeenMs > 0
                        && nowMs - lastResultPageSeenMs < 4000L && !resultBonusCaptured;
                final long interval = warm ? RESULT_PROBE_FAST_MS : RESULT_PROBE_INTERVAL_MS;
                if (lastGlyphSeenMs > 0 && nowMs - lastGlyphSeenMs >= RESULT_PROBE_AFTER_GLYPH_MS
                        && nowMs - lastResultProbeMs >= interval) {
                    lastResultProbeMs = nowMs;
                    probeResultPage(nowMs);
                }
            } else if (stage == Stage.IDLE) {
                // 门等级探测（M3-2）：门界面出现在「画符之前」，所以只能在待机阶段抓。
                // 坑（2026-11-03）：这个方法早前**没有任何调用点**，是死代码，
                // 于是 8:33 / 10:08 / 10:14 三轮采集一次 `portal level=` 都没打出来，
                // `hack-context.json` 也从未生成。见 ADR-033。
                probePortalLevel(nowMs);
                // M5-3.5：普通 hack（不画符）没有符阵，靠「结果页 / 面板标题」兜底
                if (nowMs - lastIdleResultProbeMs >= IDLE_RESULT_PROBE_MS) {
                    lastIdleResultProbeMs = nowMs;
                    probeHackSignalInIdle(nowMs);
                }
            }

            framesProcessed++;
            fpsWindowFrames++;
            float windowFps = 0f;
            long windowMs = nowMs - fpsWindowStartMs;
            if (windowMs >= FPS_WINDOW_MS) {
                windowFps = fpsWindowFrames * 1000f / windowMs;
                fpsWindowFrames = 0L;
                fpsWindowStartMs = nowMs;
            }
            updateState(stats, nowMs, windowFps);
            maybeRecordFrame(nowMs);
            maybeWriteReport(nowMs);
        } catch (Throwable t) {
            reportError("处理帧失败", t);
        } finally {
            if (image != null) {
                try {
                    image.close();
                } catch (Throwable t) {
                    Log.w(TAG, "image.close failed", t);
                }
            }
        }
    }

    /**
     * 在采样网格（步长 {@link #SAMPLE_STEP}）上统计亮度均值/标准差与去重颜色数。
     *
     * <p>RGBA_8888 的 plane 是字节流：R、G、B、A 各 1 字节。这里显式按字节还原 ARGB，
     * 同时兼容 rowStride（行尾 padding）与 pixelStride（像素跨距）不为 4 的机型。</p>
     */
    private FrameStats analyzeFrame(ByteBuffer buffer, int width, int height, int rowStride, int pixelStride) {
        final int limit = buffer.limit();
        final Set<Integer> colors = new HashSet<>();
        double sumLuma = 0.0;
        double sumLumaSq = 0.0;
        long sampleCount = 0L;

        for (int y = 0; y < height; y += SAMPLE_STEP) {
            int rowBase = y * rowStride;
            for (int x = 0; x < width; x += SAMPLE_STEP) {
                int offset = rowBase + x * pixelStride;
                if (offset < 0 || offset + 3 >= limit) {
                    continue;
                }
                int r = buffer.get(offset) & 0xFF;
                int g = buffer.get(offset + 1) & 0xFF;
                int b = buffer.get(offset + 2) & 0xFF;
                float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                sumLuma += luma;
                sumLumaSq += (double) luma * luma;
                sampleCount++;
                if (colors.size() < DISTINCT_COLOR_LIMIT) {
                    colors.add(0xFF000000 | (r << 16) | (g << 8) | b);
                }
            }
        }

        if (sampleCount == 0L) {
            return new FrameStats(0f, 0f, 0);
        }
        float mean = (float) (sumLuma / sampleCount);
        double meanSq = sumLumaSq / sampleCount;
        double variance = meanSq - (double) mean * mean;
        if (variance < 0.0) {
            variance = 0.0;
        }
        return new FrameStats(mean, (float) Math.sqrt(variance), colors.size());
    }

    /** 把最近一帧的原始字节拷进复用缓存，供「保存一帧 / 连拍」构建 Bitmap。 */
    private void cacheLatestFrame(ByteBuffer buffer, int rowStride, int pixelStride, int width, int height) {
        int needed = rowStride * height;
        if (needed <= 0) {
            return;
        }
        synchronized (frameLock) {
            if (frameBytes == null || frameBytes.length != needed) {
                frameBytes = new byte[needed];
            }
            ByteBuffer src = buffer.duplicate();
            src.position(0);
            int available = Math.min(src.remaining(), needed);
            if (available > 0) {
                src.get(frameBytes, 0, available);
            }
            if (available < needed) {
                // 个别机型最后一行的 buffer 会比 rowStride*height 短，补 0 保证后续整块可读
                Arrays.fill(frameBytes, available, needed, (byte) 0);
            }
            frameRowStride = rowStride;
            framePixelStride = pixelStride;
            frameWidth = width;
            frameHeight = height;
            frameBytesLen = needed;
        }
    }

    private void updateState(FrameStats stats, long nowMs, float windowFps) {
        ProbeState state = ProbeState.get();
        state.frames = framesProcessed;
        if (windowFps > 0f) {
            float previous = state.fps;
            state.fps = previous <= 0f ? windowFps : (previous * 0.6f + windowFps * 0.4f);
        }
        state.meanLuma = stats.meanLuma;
        state.lumaStdDev = stats.stdDev;
        state.distinctColors = stats.distinctColors;
        state.blackSuspected = stats.meanLuma < 3.0f && stats.distinctColors <= 4;
        state.lastFrameAtMs = System.currentTimeMillis();
        state.thermalStatus = readThermalStatus();
        state.cpuPercent = sampleCpuPercent(nowMs);
        if (lastBatteryReadMs == 0L || nowMs - lastBatteryReadMs >= BATTERY_READ_INTERVAL_MS) {
            lastBatteryReadMs = nowMs;
            state.batteryTempC = readBatteryTempC();
        }
        state.notifyChanged();
    }

    private void maybeWriteReport(long nowMs) {
        if (lastReportMs != 0L && nowMs - lastReportMs < REPORT_INTERVAL_MS) {
            return;
        }
        lastReportMs = nowMs;
        try {
            ProbeReport.write(this);
        } catch (Throwable t) {
            reportError("自动写报告失败", t);
        }
    }

    /* ===================== 保存 PNG ===================== */

    /** 把最近一帧落盘成 PNG；失败返回 null 并记录 lastError。 */
    private File saveLatestFrame() {
        Bitmap bitmap = null;
        FileOutputStream fos = null;
        try {
            bitmap = buildBitmapFromCache();
            if (bitmap == null) {
                ProbeState.get().setError("还没有可用帧：请先开始抓屏并等待 1 秒");
                return null;
            }
            File dir = framesDir(this);
            if (dir == null) {
                ProbeState.get().setError("保存 PNG 失败：外部存储目录不可用");
                return null;
            }
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                ProbeState.get().setError("保存 PNG 失败：无法创建目录 " + dir.getAbsolutePath());
                return null;
            }
            File file = new File(dir, nextPngName(dir));
            fos = new FileOutputStream(file);
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos)) {
                throw new IllegalStateException("JPEG 压缩失败");
            }
            fos.flush();

            ProbeState state = ProbeState.get();
            state.savedPngs = state.savedPngs + 1;
            state.lastSavedPngPath = file.getAbsolutePath();
            state.notifyChanged();
            Log.i(TAG, "frame saved: " + file.getAbsolutePath());
            return file;
        } catch (Throwable t) {
            reportError("保存 PNG 失败", t);
            return null;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable t) {
                    Log.w(TAG, "close png stream failed", t);
                }
            }
            if (bitmap != null) {
                try {
                    bitmap.recycle();
                } catch (Throwable t) {
                    Log.w(TAG, "recycle bitmap failed", t);
                }
            }
        }
    }

    /**
     * 由原始帧缓存构建 Bitmap。
     *
     * <p>快路径：pixelStride==4 且 rowStride==width*4 时直接 copyPixelsFromBuffer（记得 position 归零）；
     * 慢路径：逐行按 rowStride 对齐重建 int[]，避免行尾 padding 导致花屏。</p>
     */
    private Bitmap buildBitmapFromCache() {
        synchronized (frameLock) {
            if (frameBytes == null || frameBytesLen <= 0 || frameWidth <= 0 || frameHeight <= 0) {
                return null;
            }
            int width = frameWidth;
            int height = frameHeight;
            int rowStride = frameRowStride;
            int pixelStride = framePixelStride;
            int length = frameBytesLen;

            if (pixelStride == 4 && rowStride == width * 4 && length >= rowStride * height) {
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                ByteBuffer buffer = ByteBuffer.wrap(frameBytes);
                buffer.position(0);
                buffer.limit(rowStride * height);
                bitmap.copyPixelsFromBuffer(buffer);
                return bitmap;
            }

            int[] colors = new int[width * height];
            for (int y = 0; y < height; y++) {
                int rowBase = y * rowStride;
                int outBase = y * width;
                for (int x = 0; x < width; x++) {
                    int offset = rowBase + x * pixelStride;
                    if (offset < 0 || offset + 3 >= length) {
                        colors[outBase + x] = 0xFF000000;
                        continue;
                    }
                    int r = frameBytes[offset] & 0xFF;
                    int g = frameBytes[offset + 1] & 0xFF;
                    int b = frameBytes[offset + 2] & 0xFF;
                    int a = frameBytes[offset + 3] & 0xFF;
                    colors[outBase + x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            }
            return Bitmap.createBitmap(colors, 0, width, width, height, Bitmap.Config.ARGB_8888);
        }
    }

    private static String nextPngName(File dir) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        String name = "frame_" + stamp + ".jpg";
        int index = 1;
        while (new File(dir, name).exists() && index < 1000) {
            name = "frame_" + stamp + "_" + index + ".jpg";
            index++;
        }
        return name;
    }

    /* ===================== 传感器读取 ===================== */

    private int readThermalStatus() {
        try {
            PowerManager powerManager = getSystemService(PowerManager.class);
            if (powerManager == null) {
                return -1;
            }
            return powerManager.getCurrentThermalStatus();
        } catch (Throwable t) {
            Log.w(TAG, "read thermal status failed", t);
            return -1;
        }
    }

    private float readBatteryTempC() {
        try {
            Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery == null) {
                return Float.NaN;
            }
            int tenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (tenths == Integer.MIN_VALUE || tenths == 0) {
                return Float.NaN;
            }
            return tenths / 10.0f;
        } catch (Throwable t) {
            Log.w(TAG, "read battery temperature failed", t);
            return Float.NaN;
        }
    }

    /** 用两次 Process.getElapsedCpuTime() 的差 / 墙钟差估算进程 CPU 占比。 */
    private float sampleCpuPercent(long nowWallMs) {
        try {
            long cpuMs = android.os.Process.getElapsedCpuTime();
            if (lastCpuSampleWallMs == 0L) {
                lastCpuSampleWallMs = nowWallMs;
                lastCpuSampleCpuMs = cpuMs;
                return 0f;
            }
            long deltaCpu = cpuMs - lastCpuSampleCpuMs;
            long deltaWall = nowWallMs - lastCpuSampleWallMs;
            lastCpuSampleWallMs = nowWallMs;
            lastCpuSampleCpuMs = cpuMs;
            if (deltaWall <= 0L || deltaCpu < 0L) {
                return ProbeState.get().cpuPercent;
            }
            float percent = 100f * deltaCpu / deltaWall;
            if (percent > 800f) {
                percent = 800f;
            }
            return percent;
        } catch (Throwable t) {
            Log.w(TAG, "sample cpu failed", t);
            return ProbeState.get().cpuPercent;
        }
    }

    /* ===================== 清理 ===================== */

    private synchronized void stopCaptureInternal(String reason) {
        capturing = false;
        // 抓屏停掉时状态机必须归位，否则下次开始抓屏会带着旧状态（比如一直在面板监视）
        if (stage != Stage.IDLE) {
            appendEvent("stage reset from " + stage + " (capture stopped: " + reason + ")");
            stage = Stage.IDLE;
        }
        panelWatchStartMs = 0L;
        lastPanelProbeMs = 0L;
        // 抓屏一停，连续采集必须一起停（否则状态会显示“在采集中”但永远不出帧）
        if (recording) {
            recording = false;
            ProbeState.get().recording = false;
            Log.i(TAG, "record auto-stopped with capture: frames=" + recordedFrames);
        }

        // 1) VirtualDisplay
        VirtualDisplay display = virtualDisplay;
        virtualDisplay = null;
        if (display != null) {
            try {
                display.release();
            } catch (Throwable t) {
                reportError("释放 VirtualDisplay 失败", t);
            }
        }

        // 2) ImageReader
        ImageReader reader = imageReader;
        imageReader = null;
        if (reader != null) {
            try {
                reader.setOnImageAvailableListener(null, null);
            } catch (Throwable t) {
                reportError("解绑 ImageReader 监听失败", t);
            }
            try {
                reader.close();
            } catch (Throwable t) {
                reportError("关闭 ImageReader 失败", t);
            }
        }

        // 3) projection.stop()
        MediaProjection currentProjection = projection;
        MediaProjection.Callback currentCallback = projectionCallback;
        projection = null;
        projectionCallback = null;
        if (currentProjection != null) {
            try {
                currentProjection.stop();
            } catch (Throwable t) {
                reportError("projection.stop 失败", t);
            }
            // 4) unregisterCallback
            if (currentCallback != null) {
                try {
                    currentProjection.unregisterCallback(currentCallback);
                } catch (Throwable t) {
                    reportError("unregisterCallback 失败", t);
                }
            }
        }

        // 5) 停线程
        if (captureThread != null) {
            try {
                captureThread.quitSafely();
            } catch (Throwable t) {
                Log.w(TAG, "quit capture thread failed", t);
            }
            captureThread = null;
            captureHandler = null;
        }
        if (ioThread != null) {
            try {
                ioThread.quitSafely();
            } catch (Throwable t) {
                Log.w(TAG, "quit io thread failed", t);
            }
            ioThread = null;
            ioHandler = null;
        }

        synchronized (frameLock) {
            frameBytes = null;
            frameBytesLen = 0;
        }

        ProbeState state = ProbeState.get();
        state.capturing = false;
        state.fps = 0f;
        state.virtualWidth = 0;
        state.virtualHeight = 0;
        state.notifyChanged();

        Log.i(TAG, "capture stopped: " + reason);
    }

    private void stopForegroundBestEffort() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable t) {
            Log.w(TAG, "stopForeground failed", t);
        }
    }

    private void ensureCaptureThread() {
        if (captureThread == null || !captureThread.isAlive()) {
            captureThread = new HandlerThread("m0-capture");
            captureThread.start();
            captureHandler = new Handler(captureThread.getLooper());
        }
    }

    private void ensureIoThread() {
        if (ioThread == null || !ioThread.isAlive()) {
            ioThread = new HandlerThread("m0-io");
            ioThread.start();
            ioHandler = new Handler(ioThread.getLooper());
        }
    }

    /* ===================== 通知 ===================== */

    private void startForegroundInternal() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    private Notification buildNotification() {
        ensureNotificationChannel();
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, ProbeActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("抓屏探针 / Capture probe")
                .setContentText("正在采集屏幕帧 / Capturing frames")
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(contentIntent)
                .build();
    }

    private void ensureNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "抓屏探针 / Capture probe",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("MediaProjection 抓屏前台服务");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    /* ===================== 工具 ===================== */

    /** PNG 帧目录：{@code <external-files>/probe/frames}。 */
    public static File framesDir(Context context) {
        File root = ProbeReport.probeDir(context);
        return root == null ? null : new File(root, "frames");
    }

    private void reportError(String what, Throwable throwable) {
        String message = what;
        if (throwable != null) {
            message = message + ": " + throwable.getClass().getSimpleName();
            if (throwable.getMessage() != null) {
                message = message + " " + throwable.getMessage();
            }
        }
        try {
            Log.e(TAG, message, throwable);
        } catch (Throwable ignored) {
            // Log 本身不该影响业务
        }
        try {
            ProbeState.get().setError(message);
        } catch (Throwable ignored) {
            // 状态写入失败时不再递归处理
        }
    }

    /** 一次帧统计的结果。 */
    private static final class FrameStats {
        final float meanLuma;
        final float stdDev;
        final int distinctColors;

        FrameStats(float meanLuma, float stdDev, int distinctColors) {
            this.meanLuma = meanLuma;
            this.stdDev = stdDev;
            this.distinctColors = distinctColors;
        }
    }
}
