package io.loottracker.ingress;

import android.os.Bundle;
import android.app.Activity;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统计可视化（M4.5）：趋势、物品排名、稀有度占比、门等级分布。
 *
 * <h3>为什么不合并进「记录与统计」页</h3>
 * 那一页是**列表**（一次 hack 一行，要能长按标记、点开看明细），
 * 这一页是**图表**（要看趋势和占比）。两种信息密度差太远，塞在一页会互相挤。
 * 等 M5 重写主界面时，这里会被「统计」入口直接打开。
 *
 * <h3>为什么每张图上方都写一句人话</h3>
 * 图表最容易「看起来有数据但读错」——所以每张图都配一行文字结论
 * （例如「30 天共 12 次 hack / 206 件」），图看形状、字看数字，互相校验。
 */
public final class StatsActivity extends Activity {

    /** 范围选择记在这里（用户下次进来还是上次那个范围）。 */
    private static final String PREF = "stats_viz";
    private static final String KEY_RANGE = "range";

    private static final int TOP_ITEMS = 8;

    private LootDb db;
    private ScrollView scroll;
    private LinearLayout content;
    private StatsRange range = StatsRange.WEEK;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = LootDb.get(this);
        range = StatsRange.byName(getSharedPreferences(PREF, MODE_PRIVATE)
                .getString(KEY_RANGE, StatsRange.WEEK.name()));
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

    private void refresh() {
        content.removeAllViews();
        long now = System.currentTimeMillis();
        long since = range.sinceMs(now);

        // ---- 标题 ----
        TextView title = new TextView(this);
        title.setText("统计图表");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("范围：" + range.label + "（" + describeRange(now, since) + "）");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        subtitle.setTextColor(0xFF70707C);
        content.addView(subtitle);

        // ---- 范围切换 ----
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, dp(8), 0, dp(4));
        for (final StatsRange r : StatsRange.values()) {
            Button b = new Button(this);
            b.setText(r.label);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setAlpha(r == range ? 1f : 0.55f);
            b.setOnClickListener(v -> {
                range = r;
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                        .putString(KEY_RANGE, r.name()).apply();
                refresh();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (r != StatsRange.TODAY) {
                lp.setMargins(dp(4), 0, 0, 0);
            }
            chips.addView(b, lp);
        }
        content.addView(chips);

        // ---- 数据 ----
        List<LootDb.DayPoint> days = db.dailySeries(since);
        List<LootDb.ItemTotal> items = db.topItems(since, TOP_ITEMS);
        List<LootDb.RarityTotal> rarities = db.rarityTotals(since);
        List<LootDb.LevelTotal> levels = db.levelTotals(since);

        // ---- 总览结论 ----
        int hacks = 0;
        int failed = 0;
        int qty = 0;
        int redQty = 0;
        double speedSum = 0;
        int speedDays = 0;
        for (LootDb.DayPoint d : days) {
            hacks += d.hacks;
            failed += d.failed;
            qty += d.quantity;
            redQty += d.redQty;
            if (d.avgSpeed >= 0) {
                speedSum += d.avgSpeed;
                speedDays++;
            }
        }
        StringBuilder head = new StringBuilder();
        head.append("hack ").append(hacks).append(" 次");
        if (failed > 0) {
            head.append("（失败 ").append(failed).append("）");
        }
        head.append(" · 掉落 ").append(qty).append(" 件");
        if (hacks > 0) {
            head.append(" · 平均 ").append(String.format(java.util.Locale.US, "%.1f", qty / (double) hacks))
                    .append(" 件/次");
        }
        if (redQty > 0) {
            head.append(" · 红字 ").append(redQty).append(" 件");
        }
        if (speedDays > 0) {
            head.append(" · 画符均分 ").append(String.format(java.util.Locale.US, "%.0f%%", speedSum / speedDays));
        }
        addHeadline(head.toString());

        // ---- 图 1：每日掉落件数 ----
        List<String> keys = range.dayKeys(now);
        if (keys.isEmpty()) {
            // 「全部」没有固定天数，用数据自己的日期（按自然顺序）
            keys = new ArrayList<>();
            for (LootDb.DayPoint d : days) {
                keys.add(d.day);
            }
        }
        Map<String, Number> qtyByDay = new LinkedHashMap<>();
        Map<String, Number> speedByDay = new LinkedHashMap<>();
        for (LootDb.DayPoint d : days) {
            qtyByDay.put(d.day, d.quantity);
            if (d.avgSpeed >= 0) {
                speedByDay.put(d.day, d.avgSpeed);
            }
        }
        // 横轴一律用 MM-DD（年份在「范围」那行写着）；跨度超过四个月才退回全形态
        ChartSeries.DayLabel label = keys.size() > 120
                ? ChartSeries.DayLabel.FULL : ChartSeries.DayLabel.MONTH_DAY;
        addChart("每日掉落件数",
                "看「哪天没玩」比看「哪天多」更有用：缺的天画成 0 高度，不会被接在一起。",
                ChartSeries.filledDays("", "件", keys, qtyByDay, label));

        // ---- 图 2：画符成绩趋势 ----
        ChartSeries speed = ChartSeries.filledDays("", "%", keys, speedByDay, label);
        addChart("画符成绩趋势",
                "速度奖励的日均值。0% = 画符失败或没画，高值 = 画得完整。",
                speed, true);

        // ---- 图 3：物品 Top N ----
        List<ChartSeries.Bar> itemBars = new ArrayList<>();
        for (LootDb.ItemTotal t : items) {
            String name = t.item == null || t.item.isEmpty() ? "（未识别）" : t.item;
            if (t.level > 0) {
                name = name + " L" + t.level;
            }
            itemBars.add(new ChartSeries.Bar(name, t.quantity, rarityKey(t.rarity)));
        }
        addChart("物品 Top " + TOP_ITEMS, "按件数排名；颜色表示稀有度。",
                new ChartSeries("", "件", true, itemBars));

        // ---- 图 4：稀有度占比 ----
        List<ChartSeries.Bar> rarityBars = new ArrayList<>();
        for (LootDb.RarityTotal t : rarities) {
            rarityBars.add(new ChartSeries.Bar(labelOfRarity(t.rarity), t.quantity, t.rarity));
        }
        addChart("稀有度占比",
                "「未记录」= 没有稀有度条（带等级物品 / Portal Key / Media），不是读失败。",
                new ChartSeries("", "件", true, rarityBars));

        // ---- 图 5：门等级分布 ----
        List<ChartSeries.Bar> levelBars = new ArrayList<>();
        for (LootDb.LevelTotal t : levels) {
            levelBars.add(new ChartSeries.Bar(t.level > 0 ? "L" + t.level : "未知", t.quantity));
        }
        addChart("门等级分布", "按门等级看掉落件数；「未知」= 没读到门等级。",
                new ChartSeries("", "件", true, levelBars));

        // ---- 文字版明细（图看不清时用）----
        addSection("按天明细");
        if (days.isEmpty()) {
            addBody("（这个范围内没有数据）");
        } else {
            StringBuilder sb = new StringBuilder();
            for (LootDb.DayPoint d : days) {
                sb.append(d).append('\n');
            }
            addBody(sb.toString().trim());
        }

        if (scroll != null) {
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
    }

    // ------------------------------------------------------------------

    /** 范围的人话描述。 */
    private String describeRange(long now, long since) {
        if (since <= 0) {
            return "不限时间";
        }
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm",
                java.util.Locale.US);
        return "自 " + f.format(new java.util.Date(since));
    }

    private void addHeadline(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(10), 0, dp(6));
        content.addView(tv);
    }

    private void addSection(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(18), 0, dp(4));
        content.addView(tv);
    }

    private void addBody(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextColor(0xFF50505C);
        content.addView(tv);
    }

    /** 一张图：标题 + 一句结论 + 图（+ 可选脚注）。 */
    private void addChart(String title, String note, ChartSeries series) {
        addChart(title, note, series, false);
    }

    private void addChart(String title, String note, ChartSeries series, boolean percentAxis) {
        addSection(title);
        if (note != null && !note.isEmpty()) {
            TextView n = new TextView(this);
            n.setText(note);
            n.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            n.setTextColor(0xFF80808C);
            n.setPadding(0, 0, 0, dp(4));
            content.addView(n);
        }
        if (percentAxis && series.total() > 0) {
            // 百分比图的上限固定成 100，不是「当日最大值的整」，否则 76% 和 28% 看起来一样高
            TextView cap = new TextView(this);
            cap.setText("上限固定 100%（不是按当日最大值缩放）");
            cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            cap.setTextColor(0xFFA0A0AC);
            content.addView(cap);
        }
        ChartView view = new ChartView(this);
        view.setSeries(percentAxis ? series.withCeiling(100) : series);
        content.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static String rarityKey(String rarity) {
        return rarity == null || rarity.isEmpty() ? null : rarity;
    }

    private static String labelOfRarity(String rarity) {
        if (rarity == null || rarity.isEmpty()) {
            return "未记录";
        }
        return RarityCatalog.label(rarity);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
