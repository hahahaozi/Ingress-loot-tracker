package io.loottracker.ingress;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * M0 验证探针主界面（纯代码构建 UI，不使用 XML 布局）。
 *
 * <p>职责：把 M0 需要验证的能力都做成按钮 —— 申请整屏录制授权、开始/停止抓屏、
 * 存帧/连拍（采集标注集）、开关悬浮窗 HUD、写 JSON 报告、申请通知权限 —— 并在顶部
 * 每 500ms 刷新一屏诊断信息（设备/屏幕/权限/抓屏统计/功耗/错误）。</p>
 *
 * <p>注意：本工程零 AndroidX 依赖，所以用平台 {@link Activity#startActivityForResult}
 * + {@link Activity#onActivityResult}，不能用 {@code registerForActivityResult}。</p>
 */
public class ProbeActivity extends Activity {

    private static final String TAG = "M0_PROBE";
    private static final int REQ_CAPTURE = 1101;
    private static final int REQ_NOTIFICATIONS = 1102;
    private static final long REFRESH_INTERVAL_MS = 500L;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private TextView statusView;

    /** true = 授权时允许用户改选「单个应用」；false = 强制整屏（默认）。 */
    private boolean allowUserChoice = false;
    /** 抓屏模式切换按钮，用来实时改文案。 */
    private Button captureModeButton;
    /** true = OCR 只识别掉落面板 ROI（默认）；false = 整屏。 */
    private boolean usePanelRoi = true;
    /** OCR 区域切换按钮。 */
    private Button ocrRoiButton;

    /** adb 自动化：{@code am start ... -e auto ocr_batch -e roi panel -ei limit 30} */
    private static final String EXTRA_AUTO = "auto";
    private static final String EXTRA_AUTO_ROI = "roi";
    private static final String EXTRA_AUTO_LIMIT = "limit";
    /** {@code -e roiSpec "l,t,r,b;l,t,r,b"} 直接指定 ROI。 */
    private static final String EXTRA_AUTO_ROI_SPEC = "roiSpec";

    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            try {
                refreshStatus();
            } catch (Throwable t) {
                Log.e(TAG, "refresh status failed", t);
            }
            uiHandler.postDelayed(this, REFRESH_INTERVAL_MS);
        }
    };

    /* ===================== 生命周期 ===================== */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(buildContentView());
        } catch (Throwable t) {
            Log.e(TAG, "build UI failed", t);
            ProbeState.get().setError("构建界面失败: " + t);
            setContentView(new TextView(this));
        }
        refreshStatus();
        // 启动时按「保留天数」清理一次过期记录（M2-B）。放后台，别阻塞首屏。
        purgeOldRecordsAsync();
        // 给 UI 一点时间落地再执行 adb 自动化动作（否则按钮引用可能还是 null）
        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    handleAutomationIntent(getIntent());
                } catch (Throwable t) {
                    Log.e(TAG, "automation intent failed", t);
                }
            }
        }, 800L);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // 已经在前台时再次 am start 会走到这里（launchMode=singleTop）
        setIntent(intent);
        try {
            handleAutomationIntent(intent);
        } catch (Throwable t) {
            Log.e(TAG, "onNewIntent automation failed", t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        uiHandler.removeCallbacks(refreshTask);
        uiHandler.post(refreshTask);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(refreshTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(refreshTask);
        super.onDestroy();
    }

    /* ===================== UI 构建 ===================== */

    private View buildContentView() {
        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(16);
        root.setPadding(padding, padding, padding, padding);
        scrollView.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("M0 验证探针 / M0 Verification Probe");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title, marginTop(0));

        TextView hint = new TextView(this);
        hint.setText("流程 / Flow：授权抓屏 → 开悬浮窗 → 进游戏看 HUD 与触摸穿透 → 连拍帧、写报告。\n"
                + "抓屏画面若全黑且 distinctColors<=4，多半是对面页面设置了 FLAG_SECURE。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        root.addView(hint, marginTop(6));

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setTextIsSelectable(true);
        root.addView(statusView, marginTop(12));

        captureModeButton = addButton(root, captureModeLabel(), new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                allowUserChoice = !allowUserChoice;
                ProbeState.get().captureUserChoice = allowUserChoice;
                captureModeButton.setText(captureModeLabel());
                toast(allowUserChoice
                        ? "下次授权可选择单个应用 / single-app allowed next time"
                        : "下次授权锁定整屏 / whole screen only next time");
            }
        });

        addButton(root, "授权并开始抓屏 / Start capture", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startCaptureFlow();
            }
        });
        addButton(root, "停止抓屏 / Stop capture", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendCaptureAction(CaptureService.ACTION_STOP, "已发送停止 / Stop requested");
            }
        });
        addButton(root, "保存一帧 / Dump frame", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendCaptureAction(CaptureService.ACTION_DUMP, "已请求保存一帧 / Dump requested");
            }
        });
        addButton(root, "连拍 10 帧 / Burst 10", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                dumpBurst();
            }
        });
        addButton(root, "开始/停止连续采集 (0.5s/帧) / Toggle continuous capture", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                toggleRecording();
            }
        });
        addButton(root, "对当前帧跑 OCR / OCR latest frame", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ocrLatest(currentRoi());
            }
        });
        addButton(root, "批量 OCR 最近 30 帧 / Batch OCR 30", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                ocrBatch(CaptureService.DEFAULT_OCR_LIMIT, currentRoi());
            }
        });
        ocrRoiButton = addButton(root, roiLabel(), new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                usePanelRoi = !usePanelRoi;
                ocrRoiButton.setText(roiLabel());
                toast(usePanelRoi ? "OCR 只识别掉落面板区域" : "OCR 识别整屏");
            }
        });
        addButton(root, "开始/停止悬浮窗 / Toggle overlay", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                toggleOverlay();
            }
        });
        addButton(root, "写报告 / Write report", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                writeReport();
            }
        });
        addButton(root, "申请通知权限 / Notification permission", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                requestNotificationPermission();
            }
        });
        addButton(root, "记录与统计 / Records & stats", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openLootActivity();
            }
        });
        addButton(root, "设置 / Settings", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openSettings();
            }
        });
        addButton(root, "校准向导 / Calibrate ROI", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openCalibration();
            }
        });
        addButton(root, "画符助手 / Glyph helper", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openGlyph();
            }
        });
        addButton(root, "悬浮窗权限设置 / Overlay settings", new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openOverlaySettings();
            }
        });

        TextView footer = new TextView(this);
        footer.setText("adb 取数据 / pull data：\n"
                + "adb shell ls /sdcard/Android/data/" + getPackageName() + "/files/probe/frames\n"
                + "adb logcat -s M0_PROBE");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        root.addView(footer, marginTop(16));

        return scrollView;
    }

    private Button addButton(LinearLayout parent, String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(listener);
        parent.addView(button, marginTop(8));
        return button;
    }

    private LinearLayout.LayoutParams marginTop(int dp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(dp);
        return params;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    /* ===================== 按钮动作 ===================== */

    /** 申请屏幕录制授权。默认强制「整屏」；打开「允许改选单个应用」后交给用户选。 */
    private void startCaptureFlow() {
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (manager == null) {
                throw new IllegalStateException("MediaProjectionManager 不可用");
            }
            Intent captureIntent;
            if (Build.VERSION.SDK_INT >= 34) {
                // 默认 createConfigForDefaultDisplay()：系统把「整个屏幕」设为默认，
                // 否则 Android 14+ 用户可能选成「单个应用」，抓出来的就不是游戏画面。
                // 需要单应用捕获（例如只抓某个 App）时，切到 createConfigForUserChoice() 把选择权还给用户。
                MediaProjectionConfig config = allowUserChoice
                        ? MediaProjectionConfig.createConfigForUserChoice()
                        : MediaProjectionConfig.createConfigForDefaultDisplay();
                captureIntent = manager.createScreenCaptureIntent(config);
            } else {
                captureIntent = manager.createScreenCaptureIntent();
            }
            ProbeState.get().captureUserChoice = allowUserChoice;
            startActivityForResult(captureIntent, REQ_CAPTURE);
        } catch (Throwable t) {
            fail("打开抓屏授权失败", t);
        }
    }

    private String captureModeLabel() {
        return allowUserChoice
                ? "抓屏模式：允许改选单个应用（点我切回整屏）"
                : "抓屏模式：整屏（点我允许改选单个应用）";
    }

    /** 对当前缓存帧跑一次 OCR；{@code roi} 为 null 表示整屏。 */
    private void ocrLatest(String roi) {
        try {
            Intent intent = new Intent(this, CaptureService.class);
            intent.setAction(CaptureService.ACTION_OCR_LATEST);
            if (roi != null) {
                intent.putExtra(CaptureService.EXTRA_OCR_ROI, roi);
            }
            startService(intent);
            toast("已提交 OCR（当前帧，" + (roi == null ? "整屏" : "面板 ROI") + "）");
        } catch (Throwable t) {
            fail("提交 OCR 失败", t);
        }
    }

    /** 对已存 PNG 批量跑 OCR；{@code roi} 为 null 表示整屏。 */
    private void ocrBatch(int limit, String roi) {
        try {
            Intent intent = new Intent(this, CaptureService.class);
            intent.setAction(CaptureService.ACTION_OCR_BATCH);
            intent.putExtra(CaptureService.EXTRA_OCR_LIMIT, limit);
            if (roi != null) {
                intent.putExtra(CaptureService.EXTRA_OCR_ROI, roi);
            }
            startService(intent);
            toast("已提交批量 OCR：" + limit + " 帧，" + (roi == null ? "整屏" : "面板 ROI"));
        } catch (Throwable t) {
            fail("提交批量 OCR 失败", t);
        }
    }

    /** 当前 OCR 是否走「掉落面板 ROI」。 */
    private String currentRoi() {
        return usePanelRoi ? CaptureService.PANEL_ROI_REGIONS : null;
    }

    private String roiLabel() {
        return usePanelRoi
                ? "OCR 区域：掉落面板（标题+左列+右列，点我改整屏）"
                : "OCR 区域：整屏（点我改面板分区）";
    }

    /**
     * 支持用 adb 直接触发动作，避免依赖屏幕坐标点击：
     * <pre>
     * adb shell am start -n io.loottracker.ingress/.ProbeActivity \
     *     -e auto ocr_batch -e roi panel -ei limit 30
     * </pre>
     */
    private void handleAutomationIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String auto = intent.getStringExtra(EXTRA_AUTO);
        if (auto == null) {
            return;
        }
        boolean panel = "panel".equalsIgnoreCase(intent.getStringExtra(EXTRA_AUTO_ROI));
        // 用持久化的 ROI：换机型跑过 calibrate_roi 之后，这里自动取校准值（M1-6）
        String roi = panel ? RoiPrefs.get(this) : null;
        // -e roiSpec "l,t,r,b;..." 可直接指定任意 ROI（裁切图/其他机型用）
        String custom = intent.getStringExtra(EXTRA_AUTO_ROI_SPEC);
        if (custom != null && !custom.trim().isEmpty()) {
            roi = custom.trim();
        }
        Log.i(TAG, "automation intent: auto=" + auto + " roi=" + (panel ? "panel" : "full"));
        if ("ocr_batch".equals(auto)) {
            // 优先取 int extra；某些 am 版本对 -ei 处理不一致，再回退按字符串解析
            int limit = intent.getIntExtra(EXTRA_AUTO_LIMIT, -1);
            if (limit <= 0) {
                String s = intent.getStringExtra(EXTRA_AUTO_LIMIT);
                if (s != null) {
                    try {
                        limit = Integer.parseInt(s.trim());
                    } catch (NumberFormatException e) {
                        limit = CaptureService.DEFAULT_OCR_LIMIT;
                    }
                }
            }
            if (limit <= 0) {
                limit = CaptureService.DEFAULT_OCR_LIMIT;
            }
            ocrBatch(limit, roi);
        } else if ("ocr_all".equals(auto)) {
            ocrBatch(1000, roi);
        } else if ("ocr_latest".equals(auto)) {
            ocrLatest(roi);
        } else if ("db_selftest".equals(auto)) {
            runDbSelfTest();
        } else if ("ingest".equals(auto)) {
            runIngest();
        } else if ("db_dump".equals(auto)) {
            runDbDump();
        } else if ("loot_ui".equals(auto)) {
            // 界面不是 exported，外部 am start 进不来；用这条在应用内部打开，便于截图验证
            openLootActivity();
        } else if ("settings_ui".equals(auto)) {
            openSettings();
        } else if ("calib_ui".equals(auto)) {
            openCalibration();
        } else if ("glyph_ui".equals(auto)) {
            openGlyph();
        } else if ("hud_on".equals(auto)) {
            startOverlay();
        } else if ("hud_off".equals(auto)) {
            stopOverlay();
        } else if ("db_delete".equals(auto)) {
            runDbDelete(intent.getStringExtra("id"));
        } else if ("export_csv".equals(auto)) {
            runExportCsv();
        } else if ("calibrate_roi".equals(auto)) {
            runCalibrateRoi(intent);
        } else {
            Log.w(TAG, "未知的 auto 动作: " + auto);
        }
    }

    /**
     * 自动动作 {@code db_selftest}：数据库读写自检，**不需要游戏画面**。
     *
     * <p>结果写到 {@code probe/db-selftest.json}，可 {@code adb pull} 回来核对。</p>
     */
    private void runDbSelfTest() {
        Log.i(TAG, "auto: db_selftest");
        new Thread(() -> {
            String report;
            boolean pass = false;
            try {
                report = LootDbSelfTest.run(getApplicationContext());
                pass = report.contains("\"pass\": true");
            } catch (Throwable t) {
                Log.e(TAG, "db selftest failed", t);
                report = "{\"pass\": false, \"error\": \"" + t.getClass().getSimpleName() + "\"}";
            }
            writeProbeFile("db-selftest.json", report);
            final boolean ok = pass;
            runOnUiThread(() -> Toast.makeText(this,
                    ok ? "数据库自检通过" : "数据库自检失败，见 db-selftest.json",
                    Toast.LENGTH_LONG).show());
        }, "db-selftest").start();
    }

    /**
     * 自动动作 {@code ingest}：把已有的 OCR 结果重新归组落库。
     *
     * <p>用途：改了归组规则后不用重跑 OCR（388 帧重识别要好几分钟），直接 re-ingest 即可。</p>
     */
    private void runIngest() {
        File frames = CaptureService.framesDir(this);
        File ocr = frames == null ? null : new File(frames, "ocr");
        if (ocr == null || !ocr.isDirectory()) {
            Toast.makeText(this, "还没有 OCR 结果（先跑 ocr_all）", Toast.LENGTH_LONG).show();
            return;
        }
        Log.i(TAG, "auto: ingest " + ocr.getAbsolutePath());
        new Thread(() -> {
            String report;
            try {
                HackIngest.Summary s = HackIngest.ingest(ocr, LootDb.get(getApplicationContext()),
                        SettingsPrefs.groupingOptions(ProbeActivity.this),
                        SettingsPrefs.hudMaxItems(ProbeActivity.this));
                report = s.toJson();
                Log.i(TAG, "ingest: " + s.brief());
            } catch (Throwable t) {
                Log.e(TAG, "ingest failed", t);
                report = "{\"error\": \"" + t.getClass().getSimpleName() + "\"}";
            }
            writeProbeFile("ingest.json", report);
            runOnUiThread(() -> Toast.makeText(this, "归组落库完成，见 ingest.json",
                    Toast.LENGTH_LONG).show());
        }, "loot-ingest").start();
    }

    /** 自动动作 {@code export_csv}：导出 CSV 到 {@code files/exports/}（不需要界面）。 */
    private void runExportCsv() {
        Log.i(TAG, "auto: export_csv");
        new Thread(() -> {
            String result;
            try {
                LootDb db = LootDb.get(getApplicationContext());
                java.util.List<HackRecord> all = db.queryAll();
                String csv = CsvExporter.toCsv(all);
                File base = getExternalFilesDir(null);
                if (base == null) {
                    throw new java.io.IOException("外部文件目录不可用");
                }
                File dir = new File(base, "exports");
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    throw new java.io.IOException("无法创建导出目录");
                }
                File out = new File(dir, CsvExporter.fileName(System.currentTimeMillis()));
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                    fos.write(csv.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                result = "{\"ok\": true, \"path\": " + q(out.getAbsolutePath())
                        + ", \"records\": " + all.size() + ", \"bytes\": " + out.length() + "}";
            } catch (Throwable t) {
                Log.e(TAG, "export csv failed", t);
                result = "{\"ok\": false, \"error\": " + q(t.getClass().getSimpleName()) + "}";
            }
            writeProbeFile("export.json", result);
            Log.i(TAG, "export_csv: " + result);
        }, "csv-export").start();
    }

    /** 自动动作 {@code db_delete}：按 record_id 删除一条记录（误录清理 / 测试用）。 */
    private void runDbDelete(String id) {
        if (id == null || id.trim().isEmpty()) {
            Toast.makeText(this, "缺少 -e id <record_id>", Toast.LENGTH_LONG).show();
            return;
        }
        boolean ok = LootDb.get(this).deleteRecord(id.trim());
        Log.i(TAG, "db_delete " + id + " -> " + ok);
        Toast.makeText(this, ok ? "已删除 " + id.trim() : "删除失败（记录不存在？）",
                Toast.LENGTH_LONG).show();
    }

    /**
     * 自动动作 {@code calibrate_roi}：用 frames 里的一张整屏图自校准面板 ROI（M1-6）。
     *
     * <p>可不带参数（用最新的 PNG），也可 {@code -e frame frame_...png} 指定。
     * 校准成功会写进 {@link RoiPrefs}，之后 {@code -e roi panel} 自动用校准值。</p>
     */
    private void runCalibrateRoi(Intent intent) {
        File dir = CaptureService.framesDir(this);
        if (dir == null || !dir.isDirectory()) {
            Toast.makeText(this, "没有帧目录（先采集）", Toast.LENGTH_LONG).show();
            return;
        }
        String want = intent.getStringExtra("frame");
        File target = null;
        if (want != null && !want.trim().isEmpty()) {
            File f = new File(dir, want.trim());
            if (f.isFile()) {
                target = f;
            }
        }
        if (target == null) {
            File[] pngs = dir.listFiles((d, n) -> n.endsWith(".png"));
            if (pngs == null || pngs.length == 0) {
                Toast.makeText(this, "没有 PNG 可用于校准", Toast.LENGTH_LONG).show();
                return;
            }
            java.util.Arrays.sort(pngs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            target = pngs[0];
        }
        final File file = target;
        Log.i(TAG, "auto: calibrate_roi " + file.getName());
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable t) {
            fail("解码校准图失败", t);
            return;
        }
        if (bmp == null) {
            Toast.makeText(this, "解码失败：" + file.getName(), Toast.LENGTH_LONG).show();
            return;
        }
        RoiCalibrator.calibrate(bmp, new RoiCalibrator.Callback() {
            @Override
            public void onDone(RoiCalibrator.Result r) {
                bmp.recycle();
                StringBuilder sb = new StringBuilder(1024);
                sb.append("{\n  \"frame\": ").append(q(file.getName()))
                        .append(",\n  \"ok\": ").append(r.ok)
                        .append(",\n  \"roiSpec\": ").append(q(r.roiSpec))
                        .append(",\n  \"error\": ").append(q(r.error))
                        .append(",\n  \"warning\": ").append(q(r.warning))
                        .append(",\n  \"itemLines\": ").append(r.itemLines)
                        .append(",\n  \"itemTop\": ").append(fmt4(r.itemTop))
                        .append(",\n  \"itemBottom\": ").append(fmt4(r.itemBottom))
                        .append(",\n  \"titleTop\": ").append(fmt4(r.titleTop))
                        .append(",\n  \"titleBottom\": ").append(fmt4(r.titleBottom))
                        .append(",\n  \"titleDetected\": ").append(r.titleDetected)
                        .append(",\n  \"titleText\": ").append(q(r.titleText))
                        .append(",\n  \"validated\": ").append(r.validated)
                        .append("\n}\n");
                if (r.ok) {
                    RoiPrefs.set(ProbeActivity.this, r.roiSpec);
                }
                writeProbeFile("roi-calibration.json", sb.toString());
                Log.i(TAG, "calibrate_roi done: " + r.summary());
                Toast.makeText(ProbeActivity.this,
                        r.ok ? "自校准完成（校验" + (r.validated ? "通过" : "未通过") + "），已保存 ROI"
                                : "自校准失败：" + r.error,
                        Toast.LENGTH_LONG).show();
            }

            @Override
            public void onError(Throwable t) {
                bmp.recycle();
                fail("自校准失败", t);
            }
        });
    }

    private static String fmt4(double v) {
        return String.format(java.util.Locale.US, "%.4f", v);
    }

    private static String q(String s) {
        if (s == null) {
            return "\"\"";
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    /** 打开设置页（M2-B）。 */
    private void openSettings() {
        try {
            startActivity(new Intent(this, SettingsActivity.class));
        } catch (Throwable t) {
            fail("打开设置页失败", t);
        }
    }

    /** 打开校准向导（M2-C）。 */
    private void openCalibration() {
        try {
            startActivity(new Intent(this, CalibrationActivity.class));
        } catch (Throwable t) {
            fail("打开校准向导失败", t);
        }
    }

    /** 打开画符助手（M2-E）。 */
    private void openGlyph() {
        try {
            startActivity(new Intent(this, GlyphActivity.class));
        } catch (Throwable t) {
            fail("打开画符助手失败", t);
        }
    }

    /** 按设置的保留天数清理过期记录（后台线程，失败只记日志）。 */
    private void purgeOldRecordsAsync() {
        new Thread(() -> {
            try {
                int days = SettingsPrefs.retentionDays(this);
                if (days <= 0) {
                    return;
                }
                int n = LootDb.get(this).purgeOlderThan(days);
                if (n > 0) {
                    Log.i(TAG, "purged " + n + " expired records (older than " + days + " days)");
                }
            } catch (Throwable t) {
                Log.w(TAG, "purge expired records failed", t);
            }
        }, "purge-old").start();
    }

    /** 打开记录与统计界面（M1-3 / M1-5）。 */
    private void openLootActivity() {
        try {
            startActivity(new Intent(this, LootActivity.class));
        } catch (Throwable t) {
            fail("打开记录页失败", t);
        }
    }

    /**
     * 自动动作 {@code db_dump}：把库里的记录导出成 JSON，方便 {@code adb pull} 回来对账。
     *
     * <p>为什么不直接 {@code adb} 读数据库：{@code /data/data/<pkg>/databases} 没有 root 读不到，
     * 而这条路径能顺便验证「界面读到的数据」与「库里真实内容」一致。</p>
     */
    private void runDbDump() {
        Log.i(TAG, "auto: db_dump");
        new Thread(() -> {
            String json;
            try {
                LootDb db = LootDb.get(getApplicationContext());
                LootDb.Stats st = db.stats();
                java.util.List<HackRecord> list = db.queryRecent(200);
                StringBuilder sb = new StringBuilder(4096);
                sb.append("{\n  \"stats\": {\"records\": ").append(st.records)
                        .append(", \"hacks\": ").append(st.hacks())
                        .append(", \"failed\": ").append(st.failed)
                        .append(", \"drops\": ").append(st.drops)
                        .append(", \"drones\": ").append(st.drones)
                        .append(", \"baseQty\": ").append(st.baseQty)
                        .append(", \"bonusQty\": ").append(st.bonusQty)
                        .append("},\n  \"records\": [\n");
                for (int i = 0; i < list.size(); i++) {
                    sb.append("    ").append(list.get(i).toJson())
                            .append(i == list.size() - 1 ? "\n" : ",\n");
                }
                sb.append("  ]\n}\n");
                json = sb.toString();
            } catch (Throwable t) {
                Log.e(TAG, "db dump failed", t);
                json = "{\"error\": \"" + t.getClass().getSimpleName() + "\"}";
            }
            writeProbeFile("records.json", json);
            runOnUiThread(() -> Toast.makeText(this, "记录已导出 records.json",
                    Toast.LENGTH_SHORT).show());
        }, "db-dump").start();
    }

    /** 把文本写到 {@code probe/} 目录，供 adb pull。 */    private void writeProbeFile(String name, String content) {
        try {
            File dir = ProbeReport.probeDir(this);
            if (dir == null) {
                Log.w(TAG, "probe 目录不可用，写 " + name + " 失败");
                return;
            }
            File out = new File(dir, name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                fos.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            Log.i(TAG, "wrote " + out.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "写 " + name + " 失败", t);
        }
    }

    /** 开始/停止连续采集：0.5 s 一帧，最多 {@link CaptureService#DEFAULT_RECORD_MAX_FRAMES} 帧。 */
    private void toggleRecording() {
        try {
            ProbeState.Snapshot snapshot = ProbeState.get().snapshot();
            Intent intent = new Intent(this, CaptureService.class);
            if (snapshot.recording) {
                intent.setAction(CaptureService.ACTION_RECORD_STOP);
                startService(intent);
                toast("停止连续采集：已存 " + snapshot.recordedFrames + " 帧 / Recording stopped");
                return;
            }
            if (!snapshot.capturing) {
                toast("请先授权并开始抓屏 / Start capture first");
                return;
            }
            intent.setAction(CaptureService.ACTION_RECORD_START);
            intent.putExtra(CaptureService.EXTRA_RECORD_INTERVAL_MS, 500L);
            intent.putExtra(CaptureService.EXTRA_RECORD_MAX_FRAMES, CaptureService.DEFAULT_RECORD_MAX_FRAMES);
            startService(intent);
            toast("开始连续采集：0.5s/帧，上限 " + CaptureService.DEFAULT_RECORD_MAX_FRAMES + " 帧");
        } catch (Throwable t) {
            fail("切换连续采集失败", t);
        }
    }

    private void sendCaptureAction(String action, String toastText) {
        try {
            Intent intent = new Intent(this, CaptureService.class);
            intent.setAction(action);
            startService(intent);
            toast(toastText);
        } catch (Throwable t) {
            fail("发送动作失败: " + action, t);
        }
    }

    private void dumpBurst() {
        try {
            Intent intent = new Intent(this, CaptureService.class);
            intent.setAction(CaptureService.ACTION_DUMP_BURST);
            intent.putExtra(CaptureService.EXTRA_BURST_COUNT, 10);
            startService(intent);
            toast("已提交连拍 10 帧 / Burst of 10 queued");
        } catch (Throwable t) {
            fail("提交连拍失败", t);
        }
    }

    private void toggleOverlay() {
        try {
            ProbeState.Snapshot snapshot = ProbeState.get().snapshot();
            if (snapshot.overlayRunning) {
                stopOverlay();
                return;
            }
            startOverlay();
        } catch (Throwable t) {
            fail("切换悬浮窗失败", t);
        }
    }

    /** 确定性启动悬浮窗（测试/自动化用，不做开关判断）。 */
    private void startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            toast("需要悬浮窗权限，先授权 / Overlay permission required");
            openOverlaySettings();
            return;
        }
        Intent intent = new Intent(this, OverlayHudService.class);
        intent.setAction(OverlayHudService.ACTION_START);
        startForegroundService(intent);
        toast("正在启动悬浮窗 / Starting overlay");
    }

    /** 确定性停止悬浮窗。 */
    private void stopOverlay() {
        Intent intent = new Intent(this, OverlayHudService.class);
        intent.setAction(OverlayHudService.ACTION_STOP);
        startService(intent);
        toast("正在停止悬浮窗 / Stopping overlay");
    }

    private void writeReport() {
        try {
            Intent intent = new Intent(this, CaptureService.class);
            intent.setAction(CaptureService.ACTION_WRITE_REPORT);
            startService(intent);
            File report = ProbeReport.reportFile(this);
            toast("已请求写报告 / Report requested\n"
                    + (report == null ? "路径不可用" : report.getAbsolutePath()));
        } catch (Throwable t) {
            fail("写报告失败", t);
        }
    }

    private void requestNotificationPermission() {
        try {
            if (Build.VERSION.SDK_INT < 33) {
                toast("Android 13 以下无需通知权限 / Not required below API 33");
                return;
            }
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) {
                toast("通知权限已授予 / already granted");
                return;
            }
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } catch (Throwable t) {
            fail("申请通知权限失败", t);
        }
    }

    private void openOverlaySettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            fail("打开悬浮窗权限设置失败", t);
        }
    }

    /* ===================== 授权回调 ===================== */

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消屏幕录制授权 / Capture permission cancelled");
            return;
        }
        try {
            Intent serviceIntent = new Intent(this, CaptureService.class);
            serviceIntent.setAction(CaptureService.ACTION_START);
            serviceIntent.putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode);
            serviceIntent.putExtra(CaptureService.EXTRA_RESULT_DATA, data);
            startForegroundService(serviceIntent);
            toast("抓屏服务启动中 / Starting capture service");
        } catch (Throwable t) {
            fail("启动抓屏服务失败", t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NOTIFICATIONS) {
            return;
        }
        boolean granted = grantResults != null
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        toast(granted ? "通知权限已授予 / granted" : "通知权限被拒绝 / denied");
        refreshStatus();
    }

    /* ===================== 状态刷新 ===================== */

    private void refreshStatus() {
        if (statusView == null) {
            return;
        }
        statusView.setText(buildStatusText());
    }

    private String buildStatusText() {
        ProbeState.Snapshot s = ProbeState.get().snapshot();
        StringBuilder sb = new StringBuilder(1600);

        sb.append("== 设备 / Device ==\n");
        sb.append("机型 model: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE)
                .append("  SDK: ").append(Build.VERSION.SDK_INT)
                .append("  ABI: ").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "-")
                .append('\n');

        int screenWidth = -1;
        int screenHeight = -1;
        try {
            WindowManager windowManager = getSystemService(WindowManager.class);
            if (windowManager != null) {
                Rect bounds = windowManager.getMaximumWindowMetrics().getBounds();
                screenWidth = bounds.width();
                screenHeight = bounds.height();
            }
        } catch (Throwable t) {
            Log.w(TAG, "read window metrics failed", t);
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        sb.append("屏幕 screen: ").append(screenWidth).append('x').append(screenHeight)
                .append("  densityDpi: ").append(dm.densityDpi)
                .append("  density: ").append(String.format(Locale.US, "%.2f", dm.density))
                .append('\n');

        int memoryClass = -1;
        int largeMemoryClass = -1;
        boolean lowRam = false;
        try {
            ActivityManager activityManager =
                    (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (activityManager != null) {
                memoryClass = activityManager.getMemoryClass();
                largeMemoryClass = activityManager.getLargeMemoryClass();
                lowRam = activityManager.isLowRamDevice();
            }
        } catch (Throwable t) {
            Log.w(TAG, "read memory class failed", t);
        }
        sb.append("内存 memoryClass: ").append(memoryClass).append("MB")
                .append("  large: ").append(largeMemoryClass).append("MB")
                .append("  lowRam: ").append(lowRam)
                .append('\n');

        boolean overlayPermission = false;
        try {
            overlayPermission = Settings.canDrawOverlays(this);
        } catch (Throwable t) {
            Log.w(TAG, "read overlay permission failed", t);
        }
        sb.append("悬浮窗权限 overlay: ").append(overlayPermission ? "有 yes" : "无 no").append('\n');
        sb.append("通知权限 notification: ").append(notificationPermissionText()).append('\n');

        sb.append("\n== 抓屏 / Capture ==\n");
        sb.append("状态 capturing: ").append(s.capturing ? "是 yes" : "否 no").append('\n');
        if (s.sourceWidth > 0) {
            sb.append("真实尺寸 source: ").append(s.sourceWidth).append('x').append(s.sourceHeight)
                    .append(" @").append(s.densityDpi).append("dpi\n");
        }
        sb.append("虚拟尺寸 virtual: ").append(s.virtualWidth).append('x').append(s.virtualHeight).append('\n');
        sb.append("frames: ").append(s.frames).append("  fps: ").append(fmt(s.fps, 2)).append('\n');
        sb.append("meanLuma: ").append(fmt(s.meanLuma, 2))
                .append("  lumaStdDev: ").append(fmt(s.lumaStdDev, 2)).append('\n');
        sb.append("distinctColors: ").append(s.distinctColors)
                .append("  blackSuspected: ").append(s.blackSuspected ? "是 yes" : "否 no").append('\n');
        sb.append("savedPngs: ").append(s.savedPngs).append('\n');
        sb.append("连续采集 recording: ").append(s.recording ? "进行中 yes" : "否 no")
                .append("  已存 recorded: ").append(s.recordedFrames)
                .append(" / ").append(CaptureService.DEFAULT_RECORD_MAX_FRAMES)
                .append("（0.5s/帧）\n");
        sb.append("抓屏模式 mode: ")
                .append(s.captureUserChoice ? "允许改选单个应用 user-choice" : "整屏 whole-screen")
                .append('\n');
        sb.append("startedAt: ").append(timeText(s.startedAtMs))
                .append("  lastFrameAt: ").append(timeText(s.lastFrameAtMs)).append('\n');

        sb.append("\n== 功耗 / Power ==\n");
        sb.append("thermalStatus: ").append(s.thermalStatus)
                .append(" (").append(ProbeState.thermalLabel(s.thermalStatus)).append(")\n");
        sb.append("cpuPercent: ").append(fmt(s.cpuPercent, 1)).append("%\n");
        sb.append("batteryTempC: ").append(fmt(s.batteryTempC, 1)).append('\n');

        sb.append("\n== 悬浮窗 / Overlay ==\n");
        sb.append("服务 running: ").append(s.overlayRunning ? "是 yes" : "否 no").append('\n');
        sb.append("触摸穿透 pass-through: ").append(s.overlayTouchThrough ? "是 yes" : "否 no").append('\n');

        sb.append("\n== OCR（ML Kit 中文模型）==\n");
        sb.append("状态 ocrBusy: ").append(s.ocrBusy ? "进行中 yes" : "否 no");
        if (s.ocrTotal > 0) {
            sb.append("  进度 ").append(s.ocrDone).append('/').append(s.ocrTotal);
        }
        sb.append('\n');
        sb.append("最近一次 lines: ").append(s.lastOcrLines)
                .append("  cost: ").append(s.lastOcrCostMs).append("ms\n");
        sb.append("文本 text: ").append(s.lastOcrText == null ? "-" : s.lastOcrText.replace('\n', ' ')).append('\n');

        sb.append("\n== 错误 / Errors ==\n");
        sb.append("count: ").append(s.errorCount).append('\n');
        sb.append("last: ").append(s.lastError == null ? "-" : s.lastError).append('\n');

        sb.append("\n== 输出 / Outputs ==\n");
        File framesDir = CaptureService.framesDir(this);
        sb.append("framesDir: ").append(framesDir == null ? "n/a" : framesDir.getAbsolutePath()).append('\n');
        File report = ProbeReport.reportFile(this);
        sb.append("report: ").append(report == null ? "n/a" : report.getAbsolutePath()).append('\n');
        if (s.lastSavedPngPath != null) {
            sb.append("lastPng: ").append(s.lastSavedPngPath).append('\n');
        }
        return sb.toString();
    }

    private String notificationPermissionText() {
        if (Build.VERSION.SDK_INT < 33) {
            return "n/a (API<33)";
        }
        try {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED ? "有 yes" : "无 no";
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static String fmt(float value, int decimals) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return "n/a";
        }
        return String.format(Locale.US, "%." + decimals + "f", value);
    }

    private static String timeText(long epochMs) {
        if (epochMs <= 0L) {
            return "-";
        }
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(epochMs));
    }

    /* ===================== 工具 ===================== */

    private void toast(String message) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Log.w(TAG, "toast failed", t);
        }
    }

    private void fail(String what, Throwable throwable) {
        String message = what;
        if (throwable != null) {
            message = message + ": " + throwable.getClass().getSimpleName();
            if (throwable.getMessage() != null) {
                message = message + " " + throwable.getMessage();
            }
        }
        Log.e(TAG, message, throwable);
        try {
            ProbeState.get().setError(message);
        } catch (Throwable ignored) {
            // 状态写入失败不再递归处理
        }
        toast(message);
        refreshStatus();
    }
}
