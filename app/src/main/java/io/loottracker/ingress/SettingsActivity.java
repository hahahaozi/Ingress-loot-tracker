package io.loottracker.ingress;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 设置页（M2-B）。
 *
 * <p>把 M1 里写死的四个值放出来：归组簇间隔、会话空档、HUD 最多显示件数、数据保留天数。
 * 这些值在实战里需要按门群密度和打法调整——写死意味着调一次就要改代码重打包。</p>
 *
 * <p>输入会先做区间夹紧（{@link SettingsPrefs} 里也夹了一次，双保险），
 * 因为自由输入是脏值的主要来源，不能让一次手滑把归组搞崩。</p>
 */
public final class SettingsActivity extends Activity {

    private static final String TAG = "M0_PROBE";

    private EditText intervalField;
    private EditText clusterField;
    private EditText sessionField;
    private EditText hudField;
    private EditText retentionField;
    /** 内容根容器（用于插入焦点锚点，避免强转）。 */
    private LinearLayout rootView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView sv = buildUi();
        setContentView(sv);
        Ui.applySystemBarPadding(this);
        // 关键：EditText 会抢默认焦点，ScrollView 为了显示它把第一行顶出屏幕，
        // 视觉上就像「标题栏把第一行挡住了」。而且键盘会自动弹出。
        // 解决：软键盘设为隐藏；焦点交给滚动容器；再强制滚到顶部。
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        // 在内容最前面塞一个不可见的可聚焦视图，让它吃掉初始焦点。
        // 否则第一个 EditText 会抢焦点，ScrollView 为了露出它把首行顶出屏幕
        // （实测现象：标题栏下面直接是「3000」，第一项的标题和说明看不见）。
        android.view.View anchor = new android.view.View(this);
        anchor.setFocusableInTouchMode(true);
        if (rootView != null) {
            rootView.addView(anchor, 0, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        anchor.requestFocus();
        sv.post(() -> sv.scrollTo(0, 0));
        // 焦点可能在布局完成后才生效，再补一次
        sv.postDelayed(() -> sv.scrollTo(0, 0), 350L);
    }

    private ScrollView buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        rootView = root;
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        intervalField = addNumberRow(root, "采集帧间隔（毫秒）",
                "越小越细；画符建议 200（游戏每格只显示 1–2 秒）；默认 "
                        + SettingsPrefs.DEFAULT_RECORD_INTERVAL_MS,
                SettingsPrefs.recordIntervalMs(this));

        clusterField = addNumberRow(root, "同一面板去重间隔（毫秒）",
                "同一面板的多帧在这个间隔内视为同一次；默认 " + SettingsPrefs.DEFAULT_CLUSTER_GAP_MS,
                SettingsPrefs.clusterGapMs(this));
        sessionField = addNumberRow(root, "录制段空档（毫秒）",
                "间隔超过这个值就当作两段录制；默认 " + SettingsPrefs.DEFAULT_SESSION_GAP_MS,
                SettingsPrefs.sessionGapMs(this));
        hudField = addNumberRow(root, "HUD 每类最多显示件数",
                "太多会挡操作区，建议 3–5；默认 " + SettingsPrefs.DEFAULT_HUD_MAX_ITEMS,
                SettingsPrefs.hudMaxItems(this));
        retentionField = addNumberRow(root, "数据保留天数",
                "超过天数的记录会被清理；0 = 永不清理；默认 " + SettingsPrefs.DEFAULT_RETENTION_DAYS,
                SettingsPrefs.retentionDays(this));

        Button save = new Button(this);
        save.setText("保存");
        save.setOnClickListener(v -> saveAll());
        root.addView(save, marginTop(16));

        // 自动采集：检测到画符界面（11 节点符阵）就开录，进游戏不用再切回来点按钮
        android.widget.CheckBox auto = new android.widget.CheckBox(this);
        auto.setText("检测到画符界面时自动开始采集");
        auto.setChecked(SettingsPrefs.autoRecordOnGlyph(this));
        auto.setOnCheckedChangeListener((v, checked) -> {
            SettingsPrefs.setAutoRecordOnGlyph(this, checked);
            Log.i(TAG, "auto_record_on_glyph=" + checked);
        });
        root.addView(auto, marginTop(12));
        Button reset = new Button(this);
        reset.setText("恢复默认值");
        reset.setOnClickListener(v -> {
            SettingsPrefs.resetDefaults(this);
            fillFields();
            toast("已恢复默认值");
        });
        root.addView(reset, marginTop(8));

        // ---- ROI ----
        TextView roiTitle = section("面板 ROI");
        root.addView(roiTitle);
        TextView roiValue = new TextView(this);
        roiValue.setText("当前生效：\n" + RoiPrefs.get(this)
                + (RoiPrefs.hasCalibrated(this) ? "\n（来自自校准）" : "\n（M0 标定默认值）"));
        roiValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        roiValue.setTextColor(Color.DKGRAY);
        root.addView(roiValue);

        Button restoreRoi = new Button(this);
        restoreRoi.setText("恢复 M0 默认 ROI");
        restoreRoi.setOnClickListener(v -> {
            RoiPrefs.clear(this);
            toast("已恢复默认 ROI");
            recreate();
        });
        root.addView(restoreRoi, marginTop(8));

        // ---- 投屏范围 ----
        root.addView(section("投屏范围"));
        Button scope = new Button(this);
        scope.setAllCaps(false);
        scope.setText(SettingsPrefs.allowSingleAppCapture(this)
                ? "当前：允许改选单个应用（默认）→ 点我锁定整屏"
                : "当前：锁定整屏 → 点我改为可选择单个应用");
        scope.setOnClickListener(v -> {
            boolean on = !SettingsPrefs.allowSingleAppCapture(this);
            SettingsPrefs.setAllowSingleAppCapture(this, on);
            toast(on ? "已允许改选单个应用（注意：选错应用会抓不到游戏）" : "已改回整屏");
            recreate();
        });
        root.addView(scope);
        TextView scopeNote = new TextView(this);
        scopeNote.setText("单个应用（默认）：只录游戏，省电也不碰其它应用的画面；"
                + "但选成别的应用时会「采集在跑却抓不到游戏」，那时切回锁定整屏即可。");
        scopeNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        scopeNote.setTextColor(Color.DKGRAY);
        root.addView(scopeNote);

        // ---- M5-3 游戏前台检测 ----
        root.addView(section("游戏前台检测（省电）"));
        TextView detectDesc = new TextView(this);
        detectDesc.setText("不玩游戏时暂停识别，省电。当前：" + ForegroundWatcher.describeMode(this)
                + (ForegroundWatcher.ready(this) ? "" : "（尚未就绪）"));
        detectDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        detectDesc.setTextColor(Color.DKGRAY);
        root.addView(detectDesc);

        String[] labels = {
                "使用情况统计（推荐）",
                "无障碍服务（实时，需手动开启）",
                "关闭（采集常驻）"
        };
        String[] modes = {
                ForegroundWatcher.MODE_USAGE,
                ForegroundWatcher.MODE_ACCESSIBILITY,
                ForegroundWatcher.MODE_OFF
        };
        String currentMode = SettingsPrefs.gameDetectMode(this);
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < modes.length; i++) {
            final String mode = modes[i];
            Button b = new Button(this);
            b.setText((mode.equals(currentMode) ? "● " : "○ ") + labels[i]);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setOnClickListener(v -> {
                SettingsPrefs.setGameDetectMode(this, mode);
                toast("已切换：" + ForegroundWatcher.describeMode(this));
                recreate();
            });
            modeRow.addView(b);
        }
        root.addView(modeRow, marginTop(4));

        Button grantDetect = new Button(this);
        grantDetect.setText(currentMode.equals(ForegroundWatcher.MODE_ACCESSIBILITY)
                ? "去开启无障碍服务" : "去开启「使用情况访问」权限");
        grantDetect.setOnClickListener(v -> {
            if (currentMode.equals(ForegroundWatcher.MODE_ACCESSIBILITY)) {
                ForegroundWatcher.openAccessibilitySettings(this);
            } else {
                ForegroundWatcher.openUsageAccessSettings(this);
            }
        });
        root.addView(grantDetect, marginTop(4));

        TextView pkgLabel = new TextView(this);
        pkgLabel.setText("游戏包名（不同渠道可能不同）");
        pkgLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        pkgLabel.setTextColor(Color.DKGRAY);
        pkgLabel.setPadding(0, dp(8), 0, 0);
        root.addView(pkgLabel);
        EditText pkgField = new EditText(this);
        pkgField.setText(SettingsPrefs.gamePackage(this));
        pkgField.setHint(SettingsPrefs.DEFAULT_GAME_PACKAGE);
        pkgField.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        root.addView(pkgField);
        Button savePkg = new Button(this);
        savePkg.setText("保存包名");
        savePkg.setOnClickListener(v -> {
            SettingsPrefs.setGamePackage(this, pkgField.getText().toString());
            toast("已保存：" + SettingsPrefs.gamePackage(this));
        });
        root.addView(savePkg);

        // ---- 维护 ----
        root.addView(section("数据维护"));
        Button purge = new Button(this);
        purge.setText("立即清理过期记录");
        purge.setOnClickListener(v -> confirmPurge());
        root.addView(purge, marginTop(4));

        Button clearAll = new Button(this);
        clearAll.setText("清空全部记录（不可恢复）");
        clearAll.setOnClickListener(v -> confirmClearAll());
        root.addView(clearAll, marginTop(8));

        TextView about = new TextView(this);
        about.setText("\n版本 " + AppInfo.VERSION + "（build " + AppInfo.BUILD + "）\n"
                + "记录数：" + LootDb.get(this).recordCount());
        about.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        about.setTextColor(Color.DKGRAY);
        root.addView(about);

        return scroll;
    }

    private EditText addNumberRow(LinearLayout parent, String label, String hint, int value) {
        parent.addView(section(label));
        TextView h = new TextView(this);
        h.setText(hint);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        h.setTextColor(Color.GRAY);
        parent.addView(h);

        EditText field = new EditText(this);
        field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        field.setText(String.valueOf(value));
        parent.addView(field, marginTop(4));
        return field;
    }

    private void fillFields() {
        intervalField.setText(String.valueOf(SettingsPrefs.recordIntervalMs(this)));
        clusterField.setText(String.valueOf(SettingsPrefs.clusterGapMs(this)));
        sessionField.setText(String.valueOf(SettingsPrefs.sessionGapMs(this)));
        hudField.setText(String.valueOf(SettingsPrefs.hudMaxItems(this)));
        retentionField.setText(String.valueOf(SettingsPrefs.retentionDays(this)));
    }

    private void saveAll() {
        try {
            SettingsPrefs.setRecordIntervalMs(this, parseInt(intervalField));
            SettingsPrefs.setClusterGapMs(this, parseInt(clusterField));
            SettingsPrefs.setSessionGapMs(this, parseInt(sessionField));
            SettingsPrefs.setHudMaxItems(this, parseInt(hudField));
            SettingsPrefs.setRetentionDays(this, parseInt(retentionField));
            // 回填夹紧后的实际值，让用户看到真实生效的是什么
            fillFields();
            Log.i(TAG, "settings saved: cluster=" + SettingsPrefs.clusterGapMs(this)
                    + " session=" + SettingsPrefs.sessionGapMs(this)
                    + " hud=" + SettingsPrefs.hudMaxItems(this)
                    + " retention=" + SettingsPrefs.retentionDays(this));
            toast("已保存（超出范围的值已自动夹紧）");
        } catch (Throwable t) {
            Log.e(TAG, "save settings failed", t);
            toast("保存失败：" + t.getMessage());
        }
    }

    private int parseInt(EditText field) {
        String s = field.getText() == null ? "" : field.getText().toString().trim();
        if (s.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void confirmPurge() {
        final int days = SettingsPrefs.retentionDays(this);
        if (days <= 0) {
            toast("保留天数设为 0（永不清理），请先改设置");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清理过期记录")
                .setMessage("将删除 " + days + " 天之前的记录（其掉落物品一并删除）。继续？")
                .setPositiveButton("清理", (d, w) -> {
                    int n = LootDb.get(this).purgeOlderThan(days);
                    toast("已清理 " + n + " 条记录");
                    Log.i(TAG, "purged " + n + " records older than " + days + " days");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmClearAll() {
        new AlertDialog.Builder(this)
                .setTitle("清空全部记录")
                .setMessage("这会删除库里所有 hack 记录与掉落物品，**不可恢复**。\n"
                        + "导出 CSV 之后再清会更安全。继续？")
                .setPositiveButton("确认清空", (d, w) -> {
                    int before = LootDb.get(this).recordCount();
                    LootDb.get(this).purgeOlderThan(1_000_000); // 等价于全部删除
                    toast("已清空（原 " + before + " 条）");
                    Log.i(TAG, "cleared all records, before=" + before);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView section(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(18), 0, dp(2));
        return tv;
    }

    private LinearLayout.LayoutParams marginTop(int dpValue) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(dpValue);
        return p;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
