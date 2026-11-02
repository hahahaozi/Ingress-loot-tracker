package io.loottracker.ingress;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 校准向导（M2-C）：把 {@code calibrate_roi} 从 adb 动作变成能点的界面。
 *
 * <p>什么时候用：换机型、改分辨率/宽高比、改游戏 UI 缩放之后。写死的比例 ROI 会切偏，
 * 典型症状是**面板标题读不出来**（BONUS 面板被误判成 BASE）或者**最后一行被切掉**。</p>
 *
 * <p>流程刻意做成「先看结果再决定保存」：校准值不一定比手调值好（见 ADR-020），
 * 所以结果里会明确写出识别到的标题、面板边界、自校验是否通过，由人来判断要不要应用。</p>
 */
public final class CalibrationActivity extends Activity {

    private static final String TAG = "M0_PROBE";
    /** 最多列出多少个候选帧（按修改时间倒序）。 */
    private static final int MAX_FRAME_ROWS = 12;

    private TextView output;
    private LinearLayout frameList;
    private Button saveButton;
    private RoiCalibrator.Result lastResult;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView sv = buildUi();
        setContentView(sv);
        Ui.applySystemBarPadding(this);
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        sv.post(() -> sv.scrollTo(0, 0));
        listFrames();
    }

    private ScrollView buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("校准面板 ROI");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("用法：准备一张**带掉落面板**的整屏截图（采集时自动存进 frames/），"
                + "选它开始校准。校准会找出面板的标题与物品两列，并做一次自校验。\n\n"
                + "当前生效的 ROI：\n" + RoiPrefs.get(this)
                + (RoiPrefs.hasCalibrated(this) ? "\n（来自自校准）" : "\n（M0 标定默认值）"));
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        desc.setTextColor(Color.DKGRAY);
        root.addView(desc, marginTop(8));

        Button latest = new Button(this);
        latest.setText("用最新一帧校准");
        latest.setOnClickListener(v -> calibrateLatest());
        root.addView(latest, marginTop(12));

        root.addView(section("或从这些帧里选一张"));
        frameList = new LinearLayout(this);
        frameList.setOrientation(LinearLayout.VERTICAL);
        root.addView(frameList);

        output = new TextView(this);
        output.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        output.setTypeface(Typeface.MONOSPACE);
        output.setText("");
        root.addView(output, marginTop(16));

        saveButton = new Button(this);
        saveButton.setText("保存并应用这次校准");
        saveButton.setEnabled(false);
        saveButton.setOnClickListener(v -> saveResult());
        root.addView(saveButton, marginTop(8));

        Button clear = new Button(this);
        clear.setText("恢复 M0 默认 ROI");
        clear.setOnClickListener(v -> {
            RoiPrefs.clear(this);
            Toast.makeText(this, "已恢复默认 ROI", Toast.LENGTH_SHORT).show();
            recreate();
        });
        root.addView(clear, marginTop(8));

        return scroll;
    }

    /** 列出最近的若干 PNG。 */
    private void listFrames() {
        frameList.removeAllViews();
        List<File> pngs = recentFrames();
        if (pngs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("frames/ 里还没有截图。先去采集几帧（或把带面板的截图传进来）。");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            empty.setTextColor(Color.GRAY);
            frameList.addView(empty);
            return;
        }
        for (int i = 0; i < pngs.size(); i++) {
            final File f = pngs.get(i);
            TextView row = new TextView(this);
            row.setText("• " + f.getName());
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            row.setPadding(0, dp(8), 0, dp(8));
            row.setOnClickListener(v -> calibrate(f));
            frameList.addView(row);
        }
    }

    private List<File> recentFrames() {
        List<File> out = new ArrayList<>();
        File dir = CaptureService.framesDir(this);
        if (dir == null || !dir.isDirectory()) {
            return out;
        }
        File[] pngs = dir.listFiles((d, n) -> n.toLowerCase().endsWith(".png") || n.toLowerCase().endsWith(".jpg"));
        if (pngs == null) {
            return out;
        }
        Arrays.sort(pngs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = 0; i < Math.min(MAX_FRAME_ROWS, pngs.length); i++) {
            out.add(pngs[i]);
        }
        return out;
    }

    private void calibrateLatest() {
        List<File> pngs = recentFrames();
        if (pngs.isEmpty()) {
            toast("frames/ 里没有截图");
            return;
        }
        calibrate(pngs.get(0));
    }

    private void calibrate(final File file) {
        output.setText("正在校准：" + file.getName() + " …");
        saveButton.setEnabled(false);
        lastResult = null;

        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "decode failed", t);
            output.setText("解码失败：" + t);
            return;
        }
        if (bmp == null) {
            output.setText("解码失败（文件损坏？）");
            return;
        }
        RoiCalibrator.calibrate(bmp, new RoiCalibrator.Callback() {
            @Override
            public void onDone(RoiCalibrator.Result r) {
                bmp.recycle();
                lastResult = r;
                output.setText(format(r, file));
                saveButton.setEnabled(r.ok);
                Log.i(TAG, "calibrate " + file.getName() + ": " + r.summary());
            }

            @Override
            public void onError(Throwable t) {
                bmp.recycle();
                Log.e(TAG, "calibrate failed", t);
                output.setText("校准失败：" + t.getMessage());
            }
        });
    }

    private String format(RoiCalibrator.Result r, File file) {
        if (!r.ok) {
            return "校准失败：" + r.error
                    + "\n\n换个带面板的帧再试（这张可能不是掉落面板画面）。";
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append("文件：").append(file.getName()).append('\n');
        sb.append(String.format(java.util.Locale.US, "面板上下：%.4f – %.4f（物品行 %d 条）%n",
                r.itemTop, r.itemBottom, r.itemLines));
        sb.append(String.format(java.util.Locale.US, "标题区：%.4f – %.4f %s%n",
                r.titleTop, r.titleBottom,
                r.titleDetected ? "（识别到「" + r.titleText + "」）" : "（未识别到标题，按几何推算）"));
        sb.append("自校验：").append(r.validated ? "通过（两列都读到物品行）" : "未通过（ROI 可能不准）");
        if (!r.warning.isEmpty()) {
            sb.append("\n注意：").append(r.warning);
        }
        sb.append("\n\n新 ROI：\n").append(r.roiSpec);
        if (RoiPrefs.hasCalibrated(this)) {
            sb.append("\n\n（当前已有一个校准值，保存会覆盖它）");
        }
        return sb.toString();
    }

    private void saveResult() {
        if (lastResult == null || !lastResult.ok) {
            toast("没有可保存的校准结果");
            return;
        }
        final RoiCalibrator.Result r = lastResult;
        String warn = r.validated
                ? ""
                : "\n\n⚠️ 这次校准的**自校验没通过**，保存后可能导致识别变差。";
        new AlertDialog.Builder(this)
                .setTitle("应用这次校准？")
                .setMessage("保存后所有 OCR 都会用新 ROI。\n\n"
                        + "面板 " + String.format(java.util.Locale.US, "%.4f–%.4f", r.itemTop, r.itemBottom)
                        + "\n标题 " + (r.titleDetected ? "「" + r.titleText + "」" : "未识别，按几何推算")
                        + warn)
                .setPositiveButton("保存并应用", (d, w) -> {
                    RoiPrefs.set(this, r.roiSpec);
                    Toast.makeText(this, "已保存，之后 OCR 使用新 ROI", Toast.LENGTH_LONG).show();
                    Log.i(TAG, "roi applied: " + r.roiSpec);
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView section(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(18), 0, dp(4));
        return tv;
    }

    private LinearLayout.LayoutParams marginTop(int dpValue) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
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
