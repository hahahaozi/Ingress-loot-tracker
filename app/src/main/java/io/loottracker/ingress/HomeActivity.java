package io.loottracker.ingress;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 用户端主界面（M5-2）：一个按钮 + 一张「最近一次 hack」卡 + 今日汇总。
 *
 * <h3>和探针页的区别</h3>
 * 探针页有 18 个按钮（连拍、批量 OCR、写报告…），那是给开发看的；
 * 这里只保留用户日常需要的三件事：<b>开始采集</b>、<b>看上次掉了什么</b>、<b>看今天掉了多少</b>。
 * 其余全部收进「统计 / 记录 / 设置」三个入口，探针页藏在开发者入口后面（连点标题 7 次）。
 *
 * <h3>「准备清单」为什么不单独做引导页</h3>
 * 四项权限各自是「点一下、去系统里开、回来」的循环。做成一次性引导页要么很啰嗦，
 * 要么用户中途退出就卡住；做成主界面上的清单则**随时能看还差哪项**，
 * 全部就绪后整块自动消失。
 */
public final class HomeActivity extends Activity {

    private static final int REQ_NOTIFICATIONS = 2202;
    private static final long REFRESH_MS = 800L;
    private static final int DEV_TAPS = 7;

    private static final String PREF = "home";
    private static final String KEY_DEV = "dev_unlocked";

    private LootDb db;
    private ScrollView scroll;
    private LinearLayout content;
    private TextView statusView;
    private Button mainButton;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean refreshing;

    private int titleTaps;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = LootDb.get(this);
        setContentView(buildShell());
        Ui.applySystemBarPadding(this);
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        if (scroll != null) {
            scroll.setFocusableInTouchMode(true);
            scroll.requestFocus();
        }
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        startTicker();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopTicker();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (CaptureLauncher.handleResult(this, requestCode, resultCode, data)) {
            refresh();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) {
            refresh();
        }
    }

    private View buildShell() {
        scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        content.setPadding(pad, pad, pad, pad);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    // ------------------------------------------------------------------
    // 刷新
    // ------------------------------------------------------------------

    private void startTicker() {
        if (refreshing) {
            return;
        }
        refreshing = true;
        handler.postDelayed(tick, REFRESH_MS);
    }

    private void stopTicker() {
        refreshing = false;
        handler.removeCallbacks(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!refreshing) {
                return;
            }
            updateVolatile();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    private void refresh() {
        if (content == null) {
            return;
        }
        content.removeAllViews();

        // ---- 标题（连点 7 次进开发者） ----
        TextView title = new TextView(this);
        title.setText("掉落统计");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setOnClickListener(v -> {
            titleTaps++;
            if (titleTaps >= DEV_TAPS) {
                titleTaps = 0;
                open(ProbeActivity.class, "开发者/探针页");
            } else if (titleTaps >= DEV_TAPS - 3) {
                toast("再点 " + (DEV_TAPS - titleTaps) + " 次进入开发者页");
            }
        });
        content.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        statusView.setPadding(0, dp(2), 0, dp(12));
        content.addView(statusView);

        // ---- 主按钮 ----
        mainButton = new Button(this);
        mainButton.setAllCaps(false);
        mainButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        mainButton.setOnClickListener(v -> onMainButton());
        content.addView(mainButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        // ---- 准备清单（有未完成项才显示） ----
        addChecklist();

        // ---- 最近一次 hack ----
        addLastHackCard();

        // ---- 今日 ----
        addTodayCard();

        // ---- 入口 ----
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, dp(14), 0, 0);
        rows.addView(entry("统计图表", StatsActivity.class));
        rows.addView(entry("记录与统计", LootActivity.class));
        rows.addView(entry("设置", SettingsActivity.class));
        rows.addView(entry("画符助手", GlyphActivity.class));
        content.addView(rows);

        TextView footer = new TextView(this);
        footer.setText("数据只保存在本机，不上传任何服务器。");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        footer.setTextColor(0xFF909098);
        footer.setPadding(0, dp(18), 0, 0);
        content.addView(footer);

        updateVolatile();
    }

    /** 状态行 + 主按钮文案（每 800 ms 刷一次，不需要重建整页）。 */
    private void updateVolatile() {
        ProbeState.Snapshot s = ProbeState.get().snapshot();
        if (statusView != null) {
            String text;
            if (s.capturing) {
                text = "● 采集中";
                if (s.fps > 0) {
                    text += String.format(java.util.Locale.US, " · %.0f fps", s.fps);
                }
                text += s.recording ? " · 正在记录掉落" : " · 等符阵出现";
            } else {
                text = "○ 未在采集";
            }
            statusView.setText(text);
            statusView.setTextColor(s.capturing ? 0xFF2E9E6B : 0xFF80808C);
        }
        if (mainButton != null) {
            mainButton.setText(s.capturing ? "停止采集" : "开始采集");
        }
    }

    private void onMainButton() {
        ProbeState.Snapshot s = ProbeState.get().snapshot();
        if (s.capturing) {
            CaptureLauncher.stop(this);
            handler.postDelayed(this::updateVolatile, 600);
            return;
        }
        // 投屏授权每次都要（系统限制），这里直接弹
        CaptureLauncher.requestCapture(this);
    }

    // ------------------------------------------------------------------
    // 各区块
    // ------------------------------------------------------------------

    /**
     * 「准备情况」：通知 / 悬浮窗 / 电池 / 投屏 四项。
     *
     * <p>为什么**就算全部就绪也显示**：一开始是「有缺项才显示」，结果真机上三项都已授权时
     * 整块直接消失——用户看不到「都好了」，也就不知道还差什么；而且这段渲染代码平时根本不跑，
     * 出问题要等真缺权限时才发现。现在四项常驻，状态用 ✅/⚠️ 区分。</p>
     */
    private void addChecklist() {
        boolean notifOk = Permissions.notificationsEnabled(this);
        boolean overlayOk = Permissions.overlayGranted(this);
        boolean batteryOk = Permissions.batteryUnrestricted(this);
        boolean capturing = ProbeState.get().snapshot().capturing;

        addSection("准备情况");
        addCheckRow(notifOk, "允许通知（采集是前台服务，必须挂通知）", "去开启",
                () -> Permissions.requestNotificationPermission(this, REQ_NOTIFICATIONS));
        addCheckRow(overlayOk, "悬浮窗权限（在游戏上显示 HUD）", "去开启",
                () -> Permissions.openOverlaySettings(this));
        addCheckRow(batteryOk, "电池不优化（否则后台会被系统杀掉）", "去开启",
                () -> Permissions.openBatterySettings(this));
        // 投屏是「每次会话」授权，没有可以持久检查的状态
        addCheckRow(capturing, "投屏（每次重启手机后需要重新确认一次）", "去开启",
                () -> CaptureLauncher.requestCapture(this));
        // M5-3：游戏前台检测（不玩时暂停识别）
        String detectMode = SettingsPrefs.gameDetectMode(this);
        boolean detectReady = ForegroundWatcher.ready(this);
        String detectLabel;
        if (ForegroundWatcher.MODE_OFF.equals(detectMode)) {
            detectLabel = "游戏前台检测（已关闭：采集常驻）";
        } else if (ForegroundWatcher.MODE_ACCESSIBILITY.equals(detectMode)) {
            detectLabel = "游戏前台检测（无障碍服务）";
        } else {
            detectLabel = "游戏前台检测（使用情况统计）";
        }
        addCheckRow(detectReady, detectLabel, "去设置",
                () -> open(SettingsActivity.class, "设置"));
    }

    private void addCheckRow(boolean ok, String text, String action, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView mark = new TextView(this);
        mark.setText(ok ? "✅" : "⚠️");
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        mark.setPadding(0, dp(3), dp(6), dp(3));
        row.addView(mark);
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        label.setTextColor(ok ? 0xFF50505C : 0xFF8A5A00);
        row.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (ok) {
            TextView done = new TextView(this);
            done.setText("已就绪");
            done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            done.setTextColor(0xFF2E9E6B);
            done.setPadding(dp(6), 0, dp(6), 0);
            row.addView(done);
        } else {
            Button b = new Button(this);
            b.setText(action);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setOnClickListener(v -> {
                onClick.run();
                handler.postDelayed(this::refresh, 1200);
            });
            row.addView(b);
        }
        content.addView(row);
    }

    /** 最近一次 hack：门等级 / 画符成绩 / 掉落件数 + 一行明细。 */
    private void addLastHackCard() {
        List<HackRecord> recent = db.queryRecent(1);
        addSection("最近一次 hack");
        if (recent.isEmpty()) {
            addBody("还没有记录。开始采集后，进游戏 hack 一个门就会出现在这里。");
            return;
        }
        HackRecord r = recent.get(0);
        StringBuilder sb = new StringBuilder();
        if (r.portalLevelLow > 0) {
            sb.append("门 L").append(r.portalLevelLow);
        } else {
            sb.append("门等级未知");
        }
        if (r.hackGlyphCount > 0) {
            sb.append(" · ").append(r.hackGlyphCount).append(" 符");
        }
        if (r.speedBonus >= 0) {
            sb.append(" · 画符 ").append(r.speedBonus).append('%');
        }
        int qty = r.baseQuantity() + r.bonusQuantity();
        sb.append(" · 掉落 ").append(qty).append(" 件");

        TextView head = new TextView(this);
        head.setText(sb.toString());
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(head);

        String detail = r.hudText(6);
        if (detail != null && !detail.trim().isEmpty()) {
            TextView d = new TextView(this);
            d.setText(detail.replace('\n', ' '));
            d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            d.setTextColor(0xFF50505C);
            d.setPadding(0, dp(2), 0, 0);
            content.addView(d);
        }
    }

    /** 今日汇总。 */
    private void addTodayCard() {
        long since = StatsRange.TODAY.sinceMs(System.currentTimeMillis());
        List<LootDb.DayPoint> days = db.dailySeries(since);
        int hacks = 0;
        int qty = 0;
        int red = 0;
        for (LootDb.DayPoint d : days) {
            hacks += d.hacks;
            qty += d.quantity;
            red += d.redQty;
        }
        addSection("今日");
        StringBuilder sb = new StringBuilder();
        sb.append("hack ").append(hacks).append(" 次 · 掉落 ").append(qty).append(" 件");
        if (red > 0) {
            sb.append(" · 红字 ").append(red).append(" 件");
        }
        addBody(sb.toString());
    }

    // ------------------------------------------------------------------

    private View entry(String label, Class<?> target) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(v -> open(target, label));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void open(Class<?> target, String label) {
        try {
            startActivity(new Intent(this, target));
        } catch (Throwable t) {
            toast("打开" + label + "失败：" + t.getMessage());
        }
    }

    private void addSection(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(16), 0, dp(4));
        content.addView(tv);
    }

    private void addBody(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTextColor(0xFF50505C);
        content.addView(tv);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
