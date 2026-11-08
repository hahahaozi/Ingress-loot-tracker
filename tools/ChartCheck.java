import io.loottracker.ingress.ChartSeries;
import io.loottracker.ingress.StatsRange;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M4.5 离线校验：统计可视化的**算数部分**（{@link ChartSeries} / {@link StatsRange}）。
 *
 * <p>为什么这块必须验：刻度和比例算错时图**看起来完全正常**，只是读数不对——
 * 这是最难靠肉眼发现的一类 bug。所以上限取整、比例夹紧、缺日补零、标签抽稀全部在这里钉死。</p>
 *
 * <p>退出码 0 = 全部通过。</p>
 */
public final class ChartCheck {

    private static int failures;

    public static void main(String[] args) {
        ceiling();
        ratio();
        fmtAndTicks();
        fillDays();
        labels();
        ranges();
        if (failures > 0) {
            System.out.println("失败 " + failures + " 项");
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    private static void ceiling() {
        System.out.println("== 上限取整（1/2/5 × 10^k） ==");
        check("0 → 1", 1.0, ChartSeries.niceCeiling(0));
        check("0.4 → 0.5（小数数据不抬到 1，否则柱子被压平）", 0.5, ChartSeries.niceCeiling(0.4));
        check("1 → 1", 1.0, ChartSeries.niceCeiling(1));
        check("1.5 → 2", 2.0, ChartSeries.niceCeiling(1.5));
        check("4 → 5", 5.0, ChartSeries.niceCeiling(4));
        check("7 → 10", 10.0, ChartSeries.niceCeiling(7));
        check("12 → 20", 20.0, ChartSeries.niceCeiling(12));
        check("13 → 20", 20.0, ChartSeries.niceCeiling(13));
        check("45 → 50", 50.0, ChartSeries.niceCeiling(45));
        check("99 → 100", 100.0, ChartSeries.niceCeiling(99));
        check("120 → 200", 200.0, ChartSeries.niceCeiling(120));
        check("负数 → 1", 1.0, ChartSeries.niceCeiling(-5));
        check("NaN → 1", 1.0, ChartSeries.niceCeiling(Double.NaN));
    }

    private static void ratio() {
        System.out.println("== 比例 ==");
        ChartSeries s = new ChartSeries("t", "", false, list(bar("a", 4), bar("b", 12), bar("c", 0)));
        check("max = 12", 12.0, s.max());
        check("ceiling = 20", 20.0, s.ceiling());
        check("4/20 = 0.2", 0.2, round(s.ratio(4)));
        check("12/20 = 0.6", 0.6, round(s.ratio(12)));
        check("0/20 = 0", 0.0, round(s.ratio(0)));
        check("超过上限被夹到 1", 1.0, round(s.ratio(999)));
        check("负数按 0", 0.0, round(s.ratio(-3)));
        check("total = 16", 16.0, s.total());

        ChartSeries empty = new ChartSeries("t", "", false, new ArrayList<>());
        check("空图 isEmpty", Boolean.TRUE, empty.isEmpty());
        check("空图 ceiling = 1（不除零）", 1.0, empty.ceiling());
        check("空图 max = 0", 0.0, empty.max());

        ChartSeries allZero = new ChartSeries("t", "", false, list(bar("a", 0), bar("b", 0)));
        check("全零 ceiling = 1", 1.0, allZero.ceiling());
        check("全零比例 = 0", 0.0, round(allZero.ratio(0)));
    }

    private static void fmtAndTicks() {
        System.out.println("== 数值文字与刻度 ==");
        check("12.0 → \"12\"", "12", ChartSeries.fmt(12.0));
        check("1.5 → \"1.5\"", "1.5", ChartSeries.fmt(1.5));
        check("0 → \"0\"", "0", ChartSeries.fmt(0));
        check("99.96 → \"100\"", "100", ChartSeries.fmt(99.96));

        ChartSeries s = new ChartSeries("t", "件", false, list(bar("a", 13)));
        String[] ticks = s.axisTicks();
        check("刻度上限 = 20", "20", ticks[2]);
        check("刻度中值 = 10", "10", ticks[1]);
        check("刻度零 = 0", "0", ticks[0]);

        // 百分比图：上限必须钉死 100，否则 76% 和 28% 会被画成一样高
        ChartSeries pct = s.withCeiling(100);
        check("固定上限 100", 100.0, pct.ceiling());
        check("固定上限标记", Boolean.TRUE, pct.hasFixedCeiling());
        check("13/100 = 0.13", 0.13, round(pct.ratio(13)));
        check("未固定时 hasFixedCeiling=false", Boolean.FALSE, s.hasFixedCeiling());
        check("固定上限后刻度跟着变", "100", pct.axisTicks()[2]);
    }

    private static void fillDays() {
        System.out.println("== 缺日补零 ==");
        List<String> keys = new ArrayList<>();
        keys.add("2026-11-06");
        keys.add("2026-11-07");
        keys.add("2026-11-08");
        Map<String, Number> values = new LinkedHashMap<>();
        values.put("2026-11-06", 5);
        values.put("2026-11-08", 9);      // 11-07 没数据

        ChartSeries s = ChartSeries.filledDays("每日件数", "件", keys, values,
                ChartSeries.DayLabel.MONTH_DAY);
        check("柱数 = 天数（不是有数据的天数）", 3, s.bars.size());
        check("缺的那天是 0", 0.0, s.bars.get(1).value);
        check("顺序保持（早→晚）", "11-06", s.bars.get(0).label);
        check("标签短形态", "11-08", s.bars.get(2).label);
        check("上限 10", 10.0, s.ceiling());

        ChartSeries full = ChartSeries.filledDays("t", "", keys, null, ChartSeries.DayLabel.FULL);
        check("全空数据也能画出 3 根零柱", 3, full.bars.size());
        check("全空 total = 0", 0.0, full.total());
        check("全空标签是全形态", "2026-11-08", full.bars.get(2).label);
    }

    private static void labels() {
        System.out.println("== 横轴标签抽稀（按像素宽度） ==");
        // 真机实测：2026-11-08 那天 7 根柱子全画标签，10 个字符比槽位还宽 → 糊成一团
        check("标签比槽位窄 → 全画", 1, ChartSeries.labelStep(80f, 120f));
        check("标签刚超过槽位 90% → 隔一个", 2, ChartSeries.labelStep(100f, 100f));
        check("标签远宽于槽位 → 跳 9 个", 9, ChartSeries.labelStep(300f, 40f));
        check("槽宽为 0 不除零", 1, ChartSeries.labelStep(100f, 0f));
        check("标签宽为 0 → 全画", 1, ChartSeries.labelStep(0f, 50f));

        check("步长 1：第 1 个画", Boolean.TRUE, ChartSeries.showLabelAt(0, 7, 1));
        check("步长 1：最后一个画", Boolean.TRUE, ChartSeries.showLabelAt(6, 7, 1));
        check("步长 3：第 2 个不画", Boolean.FALSE, ChartSeries.showLabelAt(1, 30, 3));
        check("步长 3：第 4 个画", Boolean.TRUE, ChartSeries.showLabelAt(3, 30, 3));
        check("步长 3：最后一个一定画（否则不知道截止到哪天）", Boolean.TRUE,
                ChartSeries.showLabelAt(29, 30, 3));
        check("越界不画", Boolean.FALSE, ChartSeries.showLabelAt(30, 30, 1));
    }

    private static void ranges() {
        System.out.println("== 时间范围 ==");
        check("今日 1 天", 1, StatsRange.TODAY.days());
        check("近 7 天", 7, StatsRange.WEEK.days());
        check("近 30 天", 30, StatsRange.MONTH.days());
        check("全部 0（数据驱动）", 0, StatsRange.ALL.days());
        check("全部起点 = 0（不限）", 0L, StatsRange.ALL.sinceMs(1_800_000_000_000L));
        check("全部没有固定日期键", 0, StatsRange.ALL.dayKeys(1_800_000_000_000L).size());
        check("近 7 天有 7 个日期键", 7, StatsRange.WEEK.dayKeys(1_800_000_000_000L).size());
        check("今日只有 1 个日期键", 1, StatsRange.TODAY.dayKeys(1_800_000_000_000L).size());
        check("按名字回读", StatsRange.MONTH, StatsRange.byName("MONTH"));
        check("坏名字退回 WEEK", StatsRange.WEEK, StatsRange.byName("没这个"));
        check("null 退回 WEEK", StatsRange.WEEK, StatsRange.byName(null));

        // 今日起点必须是本地零点，不是 now-24h
        long now = 1_800_000_000_000L;   // 任意时刻
        long since = StatsRange.TODAY.sinceMs(now);
        java.time.ZoneId z = java.time.ZoneId.systemDefault();
        java.time.LocalDate today = java.time.Instant.ofEpochMilli(now).atZone(z).toLocalDate();
        long midnight = today.atStartOfDay(z).toInstant().toEpochMilli();
        check("今日起点 = 本地零点", midnight, since);
        check("今日起点早于 now", Boolean.TRUE, since <= now);

        // 键必须升序、末位是今天
        List<String> keys = StatsRange.MONTH.dayKeys(now);
        boolean asc = true;
        for (int i = 1; i < keys.size(); i++) {
            asc &= keys.get(i - 1).compareTo(keys.get(i)) < 0;
        }
        check("30 天键严格升序", Boolean.TRUE, asc);
        check("末位是今天", today.toString(), keys.get(keys.size() - 1));
    }

    // ------------------------------------------------------------------

    private static ChartSeries.Bar bar(String label, double v) {
        return new ChartSeries.Bar(label, v);
    }

    private static List<ChartSeries.Bar> list(ChartSeries.Bar... bs) {
        List<ChartSeries.Bar> out = new ArrayList<>();
        for (ChartSeries.Bar b : bs) {
            out.add(b);
        }
        return out;
    }

    private static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static void check(String name, Object want, Object got) {
        if (want instanceof Number && got instanceof Number) {
            double a = ((Number) want).doubleValue();
            double b = ((Number) got).doubleValue();
            boolean ok = Math.abs(a - b) < 1e-6;
            System.out.println("  " + (ok ? "PASS" : "FAIL") + "  " + name
                    + (ok ? "" : " 期望 " + want + " 实际 " + got));
            if (!ok) {
                failures++;
            }
            return;
        }
        boolean ok = want == null ? got == null : want.equals(got);
        System.out.println("  " + (ok ? "PASS" : "FAIL") + "  " + name
                + (ok ? "" : " 期望 " + want + " 实际 " + got));
        if (!ok) {
            failures++;
        }
    }
}
