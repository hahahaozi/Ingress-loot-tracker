package io.loottracker.ingress;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

/**
 * 记录与统计界面（M1-3 / M1-5）。
 *
 * <ul>
 *   <li><b>记录列表</b>：时间 / 门名 / 原始与奖励件数 / 模式徽标；点开看明细。</li>
 *   <li><b>长按标记无人机</b>（ADR-018）：自动判不出「返回主界面」路径的无人机 hack 时，
 *       在列表里长按那一条手工标一下——这是自动判定延后期间的数据保底。</li>
 *   <li><b>统计</b>：总体 / 物品累计 / 按传送门 / 按天。</li>
 * </ul>
 *
 * <p>UI 用代码构建（与 {@link ProbeActivity} 一致），不引入 XML 布局与额外依赖。</p>
 */
public final class LootActivity extends Activity {

    private static final String TAG = "M0_PROBE";
    /** 列表最多展示多少条（避免一次布局太多 View）。 */
    private static final int MAX_ROWS = 80;
    private LootDb db;
    private LinearLayout content;
    private ScrollView scroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = LootDb.get(this);
        setContentView(buildShell());
        Ui.applySystemBarPadding(this);
        // 别让焦点把页面滚偏（与设置页同一个坑）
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
        // 从后台回来（或刚标完记）时重读一次，保证显示与库一致
        if (content != null) {
            refresh();
        }
    }

    private View buildShell() {
        scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        content.setPadding(pad, pad, pad, pad);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /** 重建整页内容。数据量小（本机记录），全量重建最简单也最不容易出错。 */
    private void refresh() {
        content.removeAllViews();

        TextView title = new TextView(this);
        title.setText("记录与统计");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title);

        Button refresh = new Button(this);
        refresh.setText("刷新");
        refresh.setOnClickListener(v -> refresh());
        content.addView(refresh, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button export = new Button(this);
        export.setText("导出 CSV（iOS 兼容格式）");
        export.setOnClickListener(v -> exportCsv());
        content.addView(export, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button settings = new Button(this);
        settings.setText("设置");
        settings.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(this, SettingsActivity.class));
            } catch (Throwable t) {
                Toast.makeText(this, "打开设置失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        content.addView(settings, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button charts = new Button(this);
        charts.setText("统计图表");
        charts.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(this, StatsActivity.class));
            } catch (Throwable t) {
                Toast.makeText(this, "打开统计图表失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        content.addView(charts, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LootDb.Stats stats = db.stats();
        content.addView(section("总体"));
        content.addView(body(stats.summary()));

        List<HackRecord> recent = db.queryRecent(MAX_ROWS);
        content.addView(section("最近记录（长按可标记无人机）"));
        if (recent.isEmpty()) {
            content.addView(body("还没有记录。采集一段 hack 后会自动归组入库。"));
        } else {
            for (HackRecord r : recent) {
                content.addView(recordRow(r));
            }
        }

        List<LootDb.ItemTotal> items = db.itemTotals();
        content.addView(section("物品累计"));
        if (items.isEmpty()) {
            content.addView(body("（无）"));
        } else {
            StringBuilder sb = new StringBuilder();
            int n = Math.min(30, items.size());
            for (int i = 0; i < n; i++) {
                sb.append(items.get(i)).append('\n');
            }
            if (items.size() > n) {
                sb.append("…共 ").append(items.size()).append(" 种\n");
            }
            content.addView(body(sb.toString().trim()));
        }

        // M4-2：按稀有度统计（固定目录 + 面板读写出来的稀有度条）
        List<LootDb.RarityTotal> rarities = db.rarityTotals();
        content.addView(section("按稀有度"));
        if (rarities.isEmpty()) {
            content.addView(body("（无）"));
        } else {
            StringBuilder sb = new StringBuilder();
            for (LootDb.RarityTotal t : rarities) {
                sb.append(t).append('\n');
            }
            content.addView(body(sb.toString().trim()));
        }

        // M4-3：红字倍率（数量被游戏印成红色的那些，通常是当天第一次 hack）
        content.addView(section("红字倍率"));
        content.addView(body(db.multipliedTotals().toString()));

        List<LootDb.PortalTotal> portals = db.portalTotals();
        content.addView(section("按传送门"));
        if (portals.isEmpty()) {
            content.addView(body("（无）"));
        } else {
            StringBuilder sb = new StringBuilder();
            for (LootDb.PortalTotal t : portals) {
                sb.append(t).append('\n');
            }
            content.addView(body(sb.toString().trim()));
        }

        List<LootDb.DayTotal> days = db.dailyTotals();
        content.addView(section("按天"));
        if (days.isEmpty()) {
            content.addView(body("（无）"));
        } else {
            StringBuilder sb = new StringBuilder();
            for (LootDb.DayTotal t : days) {
                sb.append(t).append('\n');
            }
            content.addView(body(sb.toString().trim()));
        }

        // M2-D：失败 hack 的原因分布（hack 失败时没有掉落面板，只能靠提示文案归类）
        List<LootDb.FailTotal> fails = db.failReasonTotals();
        content.addView(section("失败原因"));
        if (fails.isEmpty()) {
            content.addView(body("还没有失败的 hack 记录。"));
        } else {
            StringBuilder sb = new StringBuilder();
            for (LootDb.FailTotal t : fails) {
                sb.append(t).append('\n');
            }
            content.addView(body(sb.toString().trim()));
        }

        // onResume 会二次重建。重建时 ScrollView 会保留旧的滚动位置，
        // 表现为「一打开就停在列表中间、看不到标题和最新记录」。重排完成后强制回顶部。
        if (scroll != null) {
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
    }

    /** 一条记录：两行文本，点击看明细，长按标记。 */
    private View recordRow(final HackRecord r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        TextView head = new TextView(this);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        StringBuilder h = new StringBuilder();
        h.append(r.timeHm()).append("  ");
        h.append(r.failed ? "（hack 失败）" : r.portalName);
        String badge = modeBadge(r);
        if (!badge.isEmpty()) {
            h.append("  ").append(badge);
        }
        head.setText(h.toString());

        TextView sub = new TextView(this);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        sub.setTextColor(Color.DKGRAY);
        if (r.failed) {
            sub.setText("失败原因：" + (r.failReason.isEmpty() ? "未知" : r.failReason));
        } else {
            sub.setText("原始 " + r.baseCount() + " 项（" + r.baseQuantity() + " 个） · 奖励 "
                    + r.bonusCount() + " 项（" + r.bonusQuantity() + " 个）");
        }

        row.addView(head);
        row.addView(sub);

        row.setOnClickListener(v -> showDetail(r));
        row.setOnLongClickListener(v -> {
            showTagDialog(r);
            return true;
        });
        return row;
    }

    /** 模式徽标：无人机/现场，手工标记的加「手」以示区别。 */
    private String modeBadge(HackRecord r) {
        String m = r.commandModeOverride;
        if (m == null || m.isEmpty()) {
            m = r.mode.name();
        }
        boolean manual = r.isManuallyTagged();
        switch (m) {
            case "DRONE":
                return "[无人机]";
            case "DRONE_MANUAL":
                return "[无人机·手工]";
            case "ONSITE":
                return "[现场]";
            case "ONSITE_MANUAL":
                return "[现场·手工]";
            case "UNKNOWN":
                return manual ? "[未知]" : "";
            default:
                return "[" + m + "]";
        }
    }

    /** 明细弹窗：原始掉落与画符奖励分两段（ADR-011）。 */
    private void showDetail(HackRecord r) {
        StringBuilder sb = new StringBuilder();
        sb.append(r.failed ? "hack 失败" : r.portalName).append('\n');
        sb.append(r.timeHm()).append(" · 会话 ").append(r.sessionIndex)
                .append(" #").append(r.orderInSession).append('\n');
        String badge = modeBadge(r);
        if (!badge.isEmpty()) {
            sb.append("模式 ").append(badge).append('\n');
        }
        sb.append('\n');
        sb.append("原始掉落（").append(r.baseCount()).append(" 项，")
                .append(r.baseQuantity()).append(" 个）\n");
        appendItems(sb, r.baseItems);
        sb.append('\n');
        sb.append("画符奖励（").append(r.bonusCount()).append(" 项，")
                .append(r.bonusQuantity()).append(" 个）\n");
        appendItems(sb, r.bonusItems);
        if (r.failed) {
            sb.append('\n').append("失败原因：").append(r.failReason);
        }

        new AlertDialog.Builder(this)
                .setTitle("记录明细")
                .setMessage(sb.toString().trim())
                .setPositiveButton("关闭", null)
                .show();
    }

    private void appendItems(StringBuilder sb, List<PanelParser.Item> items) {
        if (items.isEmpty()) {
            sb.append("  （无）\n");
            return;
        }
        for (PanelParser.Item it : items) {
            sb.append("  ");
            if (!it.level.isEmpty()) {
                sb.append(it.level).append(' ');
            }
            sb.append(it.count).append(' ').append(it.name);
            String canonical = ItemCatalog.canonical(it.name);
            if (!canonical.isEmpty() && !canonical.equals(it.name)) {
                sb.append("  (").append(canonical).append(')');
            }
            sb.append('\n');
        }
    }

    /**
     * 导出 CSV（M2-A）：写进 {@code Android/data/<pkg>/files/exports/}，可用 adb 拉走。
     *
     * <p>编码约束见 {@link CsvExporter}：UTF-8 **无 BOM**、CRLF。这里绝不能加 BOM、也不能改行尾，
     * 否则 iOS 侧的读取方会读出一个多余的空字段。</p>
     */
    private void exportCsv() {
        try {
            List<HackRecord> all = db.queryAll();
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
            int rows = Math.max(0, csv.split("\r\n", -1).length - 2); // 去掉表头与末尾空串
            String msg = out.getAbsolutePath()
                    + "\n\n记录 " + all.size() + " 条、物品行 " + rows + " 行"
                    + "\n\n用 adb 拉走：\nadb pull " + out.getAbsolutePath();
            Log.i(TAG, "csv exported: " + out.getAbsolutePath() + " records=" + all.size());
            new AlertDialog.Builder(this)
                    .setTitle("已导出 CSV")
                    .setMessage(msg)
                    .setPositiveButton("好", null)
                    .show();
        } catch (Throwable t) {
            Log.e(TAG, "export csv failed", t);
            Toast.makeText(this, "导出失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 长按标记（ADR-018）。 */
    private void showTagDialog(final HackRecord r) {
        final String[] options = {"标记为现场 hack", "标记为无人机 hack", "清除标记（回到自动判定）"};
        new AlertDialog.Builder(this)
                .setTitle("标记这条记录")
                .setItems(options, (dialog, which) -> {
                    String mode;
                    if (which == 0) {
                        mode = "ONSITE_MANUAL";
                    } else if (which == 1) {
                        mode = "DRONE_MANUAL";
                    } else {
                        mode = r.mode.name();
                    }
                    boolean ok = db.setCommandMode(r.recordId(), mode);
                    Toast.makeText(this, ok ? "已标记：" + mode : "标记失败（记录不存在？）",
                            Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private View section(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(20), 0, dp(6));
        return tv;
    }

    private View body(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTextColor(Color.DKGRAY);
        tv.setGravity(Gravity.START);
        return tv;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
