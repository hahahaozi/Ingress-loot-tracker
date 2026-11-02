package io.loottracker.ingress;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Random;

/**
 * 画符助手（M2-E）：题库浏览 + 手画识别 + 练习。
 *
 * <p><b>题库由使用者提供</b>：{@code Android/data/<pkg>/files/glyph-table.csv}，
 * 两列 {@code name,shape}。不随 App 分发的原因见 {@link GlyphTable} 的类注释
 * （参考工程同样把题库当输入，因为数据集没有许可）。</p>
 *
 * <p>识别是**精确匹配**而不是「像不像」：把笔画吸附成 11 个节点、取无向边集，
 * 再和题库里的边集键比对。参考工程验证过「词表里没有两个画符共享同一无向边集」，
 * 所以这个方法既准又快（O(1) 查表），也不会因为画的方向反了就认不出。</p>
 */
public final class GlyphActivity extends Activity {

    private static final String TAG = "M0_PROBE";
    private static final String TABLE_FILE = "glyph-table.csv";

    private GlyphBoardView board;
    private TextView status;
    private TextView modeLine;
    private LinearLayout nameList;

    private GlyphTable table = GlyphTable.empty();
    private String practiceName;
    private final Random random = new Random();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView sv = buildUi();
        setContentView(sv);
        Ui.applySystemBarPadding(this);
        // 同上：别让输入控件/焦点把页面滚偏
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        sv.setFocusableInTouchMode(true);
        sv.requestFocus();
        // 进来先回到顶部：否则上次的滚动位置会让画板顶部（节点 0）落在标题栏后面
        sv.post(() -> sv.scrollTo(0, 0));
        loadTable();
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
        title.setText("画符助手");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        status.setTextColor(Color.DKGRAY);
        root.addView(status, marginTop(6));

        board = new GlyphBoardView(this);
        LinearLayout.LayoutParams boardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(360));
        // 上边距给足：实测节点 0 会被标题栏压住（画板顶边贴着 ActionBar 时，顶点落在遮挡区里）
        boardParams.topMargin = dp(24);
        root.addView(board, boardParams);

        modeLine = new TextView(this);
        modeLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        modeLine.setTextColor(Color.parseColor("#374151"));
        root.addView(modeLine, marginTop(8));

        Button reload = new Button(this);
        reload.setText("重新载入题库");
        reload.setOnClickListener(v -> loadTable());
        root.addView(reload, marginTop(8));

        Button sample = new Button(this);
        sample.setText("写入自测示例表（非游戏数据）");
        sample.setOnClickListener(v -> writeSampleTable());
        root.addView(sample, marginTop(8));

        Button practice = new Button(this);
        practice.setText("开始练习（随机出一个画符，你画一遍）");
        practice.setOnClickListener(v -> startPractice());
        root.addView(practice, marginTop(8));

        // 屏幕笔画提取：把最新一帧画符截图还原成节点/边并查表
        Button fromFrame = new Button(this);
        fromFrame.setText("识别最近一帧的屏幕笔画");
        fromFrame.setOnClickListener(v -> {
            modeLine.setText("正在识别最近一帧（需先抓到画符界面）…");
            new Thread(() -> {
                GlyphStrokeReader.Result r = LootCommands.readLatestStroke(GlyphActivity.this);
                runOnUiThread(() -> showStrokeResult(r));
            }, "glyph-stroke").start();
        });
        root.addView(fromFrame, marginTop(8));

        Button browse = new Button(this);
        browse.setText("退出练习，浏览全部画符");        browse.setOnClickListener(v -> {
            practiceName = null;
            board.setInteractive(false);
            board.setShape(null);
            modeLine.setText("浏览模式：点下面的名字看画法");
        });
        root.addView(browse, marginTop(8));

        root.addView(section("题库"));
        nameList = new LinearLayout(this);
        nameList.setOrientation(LinearLayout.VERTICAL);
        root.addView(nameList);

        board.setOnStrokeListener((nodes, matched) -> OnStroke(matched));
        return scroll;
    }

    private void OnStroke(String matched) {
        if (practiceName == null) {
            modeLine.setText(matched == null
                    ? "识别：没有匹配（边集不在题库里）"
                    : "识别：" + matched);
            return;
        }
        if (practiceName.equals(matched)) {
            modeLine.setText("✅ 正确：" + practiceName + "（识别一致）");
            Toast.makeText(this, "正确！", Toast.LENGTH_SHORT).show();
        } else {
            modeLine.setText("❌ 不对：目标是 " + practiceName
                    + "，识别成 " + (matched == null ? "（无匹配）" : matched)
                    + "\n画法：" + table.shapeOf(practiceName));
        }
    }

    /** 展示「识别最近一帧」的结果：认出来就把该画符的形状画在板上，方便一眼核对。 */
    private void showStrokeResult(GlyphStrokeReader.Result r) {
        if (r == null) {
            modeLine.setText("没有可识别的帧：先抓屏并切到画符界面，或检查 frames 目录");
            return;
        }
        if (r.name == null) {
            modeLine.setText("没认出来：" + (r.detail.isEmpty() ? "未知原因" : r.detail)
                    + "\n被经过节点 " + r.visited + "，提取到 " + r.edges.size() + " 条边");
            return;
        }
        modeLine.setText("识别结果：" + r.name + "（" + r.edges.size() + " 条边）");
        String shape = table.shapeOf(r.name);
        if (shape != null) {
            practiceName = null;
            board.setInteractive(false);
            board.setShape(GlyphGrid.parseShape(shape));
        }
    }
    /** 读题库文件并解析。 */
    private void loadTable() {        File file = tableFile();
        if (file == null || !file.isFile()) {
            status.setText("还没有题库文件。\n\n把 glyph-table.csv 放到：\n"
                    + (file == null ? "(外部目录不可用)" : file.getAbsolutePath())
                    + "\n\n格式（两列，表头可选）：\nname,shape\n某个画符名,038\n\n"
                    + "题库属于第三方数据、无许可，所以不随 App 分发。\n"
                    + "想先验证功能，可以点下面的「写入自测示例表」。");
            table = GlyphTable.empty();
            rebuildNameList();
            board.setTable(table);
            return;
        }
        try {
            String csv = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            table = GlyphTable.parse(csv);
            status.setText("已载入 " + table.size() + " 个画符（" + file.getName() + "）");
            Log.i(TAG, "glyph table loaded: " + table.size());
        } catch (GlyphTable.ParseException e) {
            table = GlyphTable.empty();
            status.setText("题库解析失败：" + e.getMessage()
                    + "\n\n文件：" + file.getAbsolutePath());
            Log.w(TAG, "glyph table parse failed", e);
        } catch (Throwable t) {
            table = GlyphTable.empty();
            status.setText("读题库失败：" + t);
            Log.e(TAG, "glyph table read failed", t);
        }
        board.setTable(table);
        rebuildNameList();
    }

    private File tableFile() {
        File base = getExternalFilesDir(null);
        return base == null ? null : new File(base, TABLE_FILE);
    }

    /**
     * 写入一份**自测用的假题库**（名字都是 TEST_ 开头，形状是随手挑的线条）。
     * 只为验证「解析 → 绘制 → 识别」这条链路，不含任何游戏数据。
     */
    private void writeSampleTable() {
        File file = tableFile();
        if (file == null) {
            Toast.makeText(this, "外部目录不可用", Toast.LENGTH_LONG).show();
            return;
        }
        String csv = "name,shape\n"
                + "TEST_LINE,05a\n"
                + "TEST_TRI,1298a0\n"
                + "TEST_CROSS,112345\n"
                + "TEST_SIDE,13579a\n";
        try {
            Files.write(file.toPath(), csv.getBytes(StandardCharsets.UTF_8));
            Toast.makeText(this, "已写入示例题库", Toast.LENGTH_SHORT).show();
            loadTable();
        } catch (Throwable t) {
            Log.e(TAG, "write sample table failed", t);
            Toast.makeText(this, "写入失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void rebuildNameList() {
        nameList.removeAllViews();
        List<String> names = table.names();
        if (names.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("（题库为空）");
            empty.setTextColor(Color.GRAY);
            nameList.addView(empty);
            return;
        }
        for (String name : names) {
            TextView row = new TextView(this);
            row.setText(name + "    " + table.shapeOf(name));
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            row.setPadding(0, dp(8), 0, dp(8));
            row.setOnClickListener(v -> {
                practiceName = null;
                board.setInteractive(false);
                int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
                board.setShape(nodes);
                board.clearStroke();
                modeLine.setText("画法：" + name + " = " + table.shapeOf(name)
                        + "\n（上面是目标形状；想看识别效果点「开始练习」）");
            });
            nameList.addView(row);
        }
    }

    private void startPractice() {
        List<String> names = table.names();
        if (names.isEmpty()) {
            Toast.makeText(this, "题库为空，先放 glyph-table.csv", Toast.LENGTH_LONG).show();
            return;
        }
        practiceName = names.get(random.nextInt(names.size()));
        board.setShape(null);          // 练习时不显示答案
        board.clearStroke();
        board.setInteractive(true);
        modeLine.setText("练习：请画出 " + practiceName + "（画完自动判）");
    }

    private TextView section(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(18), 0, dp(4));
        return tv;
    }

    private LinearLayout.LayoutParams marginTop(int v) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(v);
        return p;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
