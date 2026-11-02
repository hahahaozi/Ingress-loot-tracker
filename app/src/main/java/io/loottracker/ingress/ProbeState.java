package io.loottracker.ingress;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 抓屏探针的进程内状态单例。
 *
 * <p>职责：保存最新一帧的统计快照与运行状态，供 {@link ProbeActivity}（诊断面板）和
 * {@link OverlayHudService}（游戏画面之上的 HUD）读取。本类不持有 View / Context，
 * 因此不会造成泄漏；写方通常是抓屏线程，读方是主线程，所以字段全部 volatile。</p>
 *
 * <p>刷新机制：{@link #setListener(Runnable)} + {@link #notifyChanged()} 会把回调合并后
 * post 到主线程，保证「跨线程改 View」是安全的；调用方也可以每 500ms 轮询
 * {@link #snapshot()}。本工程两个消费者都以轮询为主，HUD 额外挂了 listener 做即时刷新。</p>
 */
public final class ProbeState {

    /** logcat 统一 tag：{@code adb logcat -s M0_PROBE}。 */
    public static final String LOG_TAG = "M0_PROBE";

    /** 全局唯一实例。 */
    private static final ProbeState INSTANCE = new ProbeState();

    /* ===================== 抓屏统计 ===================== */

    /** 是否正在抓屏。 */
    public volatile boolean capturing;
    /** 屏幕真实宽度（px，来自 WindowMetrics）。 */
    public volatile int sourceWidth;
    /** 屏幕真实高度（px，来自 WindowMetrics）。 */
    public volatile int sourceHeight;
    /** VirtualDisplay 宽度（px）。 */
    public volatile int virtualWidth;
    /** VirtualDisplay 高度（px）。 */
    public volatile int virtualHeight;
    /** 屏幕密度 dpi。 */
    public volatile int densityDpi;
    /** 已处理的帧数。 */
    public volatile long frames;
    /** 最近 1 秒实际处理帧数的平滑估算。 */
    public volatile float fps;
    /** 采样网格上的平均亮度，0-255。 */
    public volatile float meanLuma;
    /** 采样网格上的亮度总体标准差。 */
    public volatile float lumaStdDev;
    /** 采样网格上的去重颜色数（上限 4096）。 */
    public volatile int distinctColors;
    /** 疑似 FLAG_SECURE / 黑屏（meanLuma &lt; 3 且颜色数 &lt;= 4）。 */
    public volatile boolean blackSuspected;
    /** 已保存的 PNG 帧数。 */
    public volatile int savedPngs;
    /** 最后一条错误（只保留最后 1 条）。 */
    public volatile String lastError;

    /* ===================== 功耗 / 热 ===================== */

    /** PowerManager.getCurrentThermalStatus()，取不到为 -1。 */
    public volatile int thermalStatus = -1;
    /** 进程 CPU 占比（单核为 100%，多核可超过 100）。 */
    public volatile float cpuPercent;
    /** 电池温度（摄氏度），取不到为 NaN。 */
    public volatile float batteryTempC = Float.NaN;

    /* ===================== 时间戳 ===================== */

    /** 本次抓屏开始时间（System.currentTimeMillis）。 */
    public volatile long startedAtMs;
    /** 最近一帧处理时间（System.currentTimeMillis）。 */
    public volatile long lastFrameAtMs;

    /* ===================== 附加诊断信息 ===================== */

    /** 错误累计次数（lastError 只保留最后一条，这里给总次数）。 */
    public volatile int errorCount;
    /** 悬浮窗 HUD 服务是否在运行。 */
    public volatile boolean overlayRunning;
    /** 悬浮窗当前是否「触摸穿透」。 */
    public volatile boolean overlayTouchThrough;
    /** 连续采集是否在进行（每 recordIntervalMs 存一帧）。 */
    public volatile boolean recording;
    /** 连续采集本次已存帧数。 */
    public volatile int recordedFrames;
    /** 本次抓屏是否允许用户改选「单个应用」（false = 强制整屏）。 */
    public volatile boolean captureUserChoice;

    /* ===================== OCR ===================== */

    /** OCR 是否正在跑。 */
    public volatile boolean ocrBusy;
    /** 批量 OCR 的任务总数。 */
    public volatile int ocrTotal;
    /** 批量 OCR 已完成数。 */
    public volatile int ocrDone;
    /** 最近一次 OCR 识别到的行数。 */
    public volatile int lastOcrLines;
    /** 最近一次 OCR 的单次耗时（毫秒）。 */
    public volatile long lastOcrCostMs;
    /** 最近一次 OCR 的文本（已截断，仅用于界面展示）。 */
    public volatile String lastOcrText;
    /** 最近保存的 PNG 绝对路径。 */
    public volatile String lastSavedPngPath;
    /** 最近写出的报告绝对路径。 */
    public volatile String lastReportPath;
    /**
     * 最近一次 hack 的掉落摘要（HUD 显示用，见 ADR-017）。
     *
     * <p>只有「本次掉落明细」，不含历史与累计——累计归统计页，不占 HUD。</p>
     */
    public volatile String lastLootSummary = "";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object listenerLock = new Object();
    private volatile Runnable listener;
    /** 由 listenerLock 保护：避免同一批更新把消息队列刷爆。 */
    private boolean notifyScheduled;

    private ProbeState() {
    }

    /** 取全局单例。 */
    public static ProbeState get() {
        return INSTANCE;
    }

    /**
     * 注册主线程刷新回调（传 null 取消）。回调会被合并调度，不一定每帧触发。
     *
     * <p>回调一定在主线程执行，可以直接改 View。</p>
     */
    public void setListener(Runnable listener) {
        synchronized (listenerLock) {
            this.listener = listener;
        }
    }

    /** 任意线程可调用：把刷新回调合并后 post 到主线程。 */
    public void notifyChanged() {
        if (listener == null) {
            return;
        }
        synchronized (listenerLock) {
            if (notifyScheduled) {
                return;
            }
            notifyScheduled = true;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                synchronized (listenerLock) {
                    notifyScheduled = false;
                }
                Runnable current = listener;
                if (current == null) {
                    return;
                }
                try {
                    current.run();
                } catch (Throwable t) {
                    Log.e(LOG_TAG, "ProbeState listener failed", t);
                }
            }
        });
    }

    /** 记录最后一条错误（保留最后 1 条 + 累计次数），任意线程可调用。 */
    public synchronized void setError(String message) {
        lastError = message;
        errorCount = errorCount + 1;
        notifyChanged();
    }

    /** 清空全部状态（不注销 listener），用于重新开始一轮验证。 */
    public void reset() {
        capturing = false;
        sourceWidth = 0;
        sourceHeight = 0;
        virtualWidth = 0;
        virtualHeight = 0;
        densityDpi = 0;
        frames = 0L;
        fps = 0f;
        meanLuma = 0f;
        lumaStdDev = 0f;
        distinctColors = 0;
        blackSuspected = false;
        savedPngs = 0;
        lastError = null;
        thermalStatus = -1;
        cpuPercent = 0f;
        batteryTempC = Float.NaN;
        startedAtMs = 0L;
        lastFrameAtMs = 0L;
        errorCount = 0;
        overlayRunning = false;
        overlayTouchThrough = false;
        recording = false;
        recordedFrames = 0;
        ocrBusy = false;
        ocrTotal = 0;
        ocrDone = 0;
        lastOcrLines = 0;
        lastOcrCostMs = 0L;
        lastOcrText = null;
        lastSavedPngPath = null;
        lastReportPath = null;
        notifyChanged();
    }

    /** 一次性读取全部字段，得到不可变副本（跨线程安全读取用）。 */
    public Snapshot snapshot() {
        return new Snapshot(this);
    }

    /** 人体可读的热状态名（0..6 对应 PowerManager.THERMAL_STATUS_*）。 */
    public static String thermalLabel(int status) {
        switch (status) {
            case 0:
                return "NONE";
            case 1:
                return "LIGHT";
            case 2:
                return "MODERATE";
            case 3:
                return "SEVERE";
            case 4:
                return "CRITICAL";
            case 5:
                return "EMERGENCY";
            case 6:
                return "SHUTDOWN";
            default:
                return "UNKNOWN";
        }
    }

    /** 探针快照的不可变副本，用于跨线程读取与 JSON 序列化。 */
    public static final class Snapshot {

        public final boolean capturing;
        public final int sourceWidth;
        public final int sourceHeight;
        public final int virtualWidth;
        public final int virtualHeight;
        public final int densityDpi;
        public final long frames;
        public final float fps;
        public final float meanLuma;
        public final float lumaStdDev;
        public final int distinctColors;
        public final boolean blackSuspected;
        public final int savedPngs;
        public final String lastError;
        public final int thermalStatus;
        public final float cpuPercent;
        public final float batteryTempC;
        public final long startedAtMs;
        public final long lastFrameAtMs;
        public final int errorCount;
        public final boolean overlayRunning;
        public final boolean overlayTouchThrough;
        public final boolean recording;
        public final int recordedFrames;
        public final boolean captureUserChoice;
        public final boolean ocrBusy;
        public final int ocrTotal;
        public final int ocrDone;
        public final int lastOcrLines;
        public final long lastOcrCostMs;
        public final String lastOcrText;
        public final String lastSavedPngPath;
        public final String lastReportPath;

        private Snapshot(ProbeState s) {
            capturing = s.capturing;
            sourceWidth = s.sourceWidth;
            sourceHeight = s.sourceHeight;
            virtualWidth = s.virtualWidth;
            virtualHeight = s.virtualHeight;
            densityDpi = s.densityDpi;
            frames = s.frames;
            fps = s.fps;
            meanLuma = s.meanLuma;
            lumaStdDev = s.lumaStdDev;
            distinctColors = s.distinctColors;
            blackSuspected = s.blackSuspected;
            savedPngs = s.savedPngs;
            lastError = s.lastError;
            thermalStatus = s.thermalStatus;
            cpuPercent = s.cpuPercent;
            batteryTempC = s.batteryTempC;
            startedAtMs = s.startedAtMs;
            lastFrameAtMs = s.lastFrameAtMs;
            errorCount = s.errorCount;
            overlayRunning = s.overlayRunning;
            overlayTouchThrough = s.overlayTouchThrough;
            recording = s.recording;
            recordedFrames = s.recordedFrames;
            captureUserChoice = s.captureUserChoice;
            ocrBusy = s.ocrBusy;
            ocrTotal = s.ocrTotal;
            ocrDone = s.ocrDone;
            lastOcrLines = s.lastOcrLines;
            lastOcrCostMs = s.lastOcrCostMs;
            lastOcrText = s.lastOcrText;
            lastSavedPngPath = s.lastSavedPngPath;
            lastReportPath = s.lastReportPath;
        }
    }
}
