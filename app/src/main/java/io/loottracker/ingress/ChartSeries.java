package io.loottracker.ingress;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 一张图的数据（M4.5 统计可视化）：标题 + 一组柱子 + 刻度上限。
 *
 * <h3>为什么把「画图」和「算数」分开</h3>
 * 画柱子要 Android 的 Canvas，**算刻度**不要。刻度和比例算错，图会「看起来有数据但读错」——
 * 这是最难发现的一类 bug（比如上限取整过头，两根柱子高度差被压平）。
 * 所以比例/刻度/补零这几件事放在这个纯 Java 类里，用 {@code tools/ChartCheck} 离线验。
 *
 * <h3>刻度上限为什么要「取整」</h3>
 * 12、13、14 三个数画柱状图，如果上限就是 14，柱子会顶到天花板、视觉上很挤；
 * 取整到 15（或 20）之后柱子之间才有可读的留白，而且 y 轴刻度是整数好读。
 */
public final class ChartSeries {

    /** 一根柱子。 */
    public static final class Bar {
        /** 横轴标签（日期 / 物品名 / 稀有度…）。 */
        public final String label;
        public final double value;
        /**
         * 着色键：{@code null} 用默认色；稀有度图用 {@code common/rare/veryRare/unreadable}。
         */
        public final String colorKey;

        public Bar(String label, double value) {
            this(label, value, null);
        }

        public Bar(String label, double value, String colorKey) {
            this.label = label;
            this.value = value;
            this.colorKey = colorKey;
        }

        @Override
        public String toString() {
            return label + "=" + fmt(value);
        }
    }

    public final String title;
    /** 单位（写在线标与数值后缀），空串表示不带单位。 */
    public final String unit;
    /** 横向柱状图（适合标签很长的「物品 Top N」）。 */
    public final boolean horizontal;
    public final List<Bar> bars;
    /** 固定上限；{@code <= 0} 表示按数据自动取整（见 {@link #niceCeiling}）。 */
    private final double ceilingFix;

    public ChartSeries(String title, String unit, boolean horizontal, List<Bar> bars) {
        this(title, unit, horizontal, bars, 0);
    }

    public ChartSeries(String title, String unit, boolean horizontal, List<Bar> bars,
                       double ceilingFix) {
        this.title = title == null ? "" : title;
        this.unit = unit == null ? "" : unit;
        this.horizontal = horizontal;
        this.bars = bars == null ? new ArrayList<>() : bars;
        this.ceilingFix = ceilingFix;
    }

    /**
     * 把上限钉成固定值（百分比图用 100）。
     *
     * <p>为什么需要：画符成绩是 0~100% 的绝对量，如果按「当天最大值」缩放，
     * 76% 和 28% 会被画得一样高，完全看不出好坏。</p>
     */
    public ChartSeries withCeiling(double ceiling) {
        return new ChartSeries(title, unit, horizontal, bars, ceiling);
    }

    /** 上限是否被固定过。 */
    public boolean hasFixedCeiling() {
        return ceilingFix > 0;
    }

    public boolean isEmpty() {
        return bars.isEmpty();
    }

    /** 数据总和（判断「全空」用）。 */
    public double total() {
        double sum = 0;
        for (Bar b : bars) {
            sum += b.value;
        }
        return sum;
    }

    /** 最大值（全是负数或空时返回 0）。 */
    public double max() {
        double m = 0;
        for (Bar b : bars) {
            if (b.value > m) {
                m = b.value;
            }
        }
        return m;
    }

    /** 画图用的上限：固定值优先，否则取整到 1/2/5×10^k，且不小于 1。 */
    public double ceiling() {
        return ceilingFix > 0 ? ceilingFix : niceCeiling(max());
    }

    /** 某一根柱子占上限的比例（0~1；负数按 0 处理）。 */
    public double ratio(double value) {
        double top = ceiling();
        if (top <= 0) {
            return 0;
        }
        double r = value / top;
        if (r < 0) {
            return 0;
        }
        return r > 1 ? 1 : r;
    }

    /** y 轴刻度文字（0 / 半 / 满）。横向图不用。 */
    public String[] axisTicks() {
        double top = ceiling();
        return new String[]{fmt(0), fmt(top / 2), fmt(top)};
    }

    /**
     * 取整上限：1 / 2 / 5 × 10^k。
     *
     * <p>例：4→5、7→10、12→20、13→20、45→50、99→100、120→200、0→1。</p>
     */
    public static double niceCeiling(double max) {
        if (max <= 0 || Double.isNaN(max) || Double.isInfinite(max)) {
            return 1;
        }
        double exp = Math.floor(Math.log10(max));
        double pow = Math.pow(10, exp);
        double n = max / pow;
        double step;
        if (n <= 1) {
            step = 1;
        } else if (n <= 2) {
            step = 2;
        } else if (n <= 5) {
            step = 5;
        } else {
            step = 10;
        }
        return step * pow;
    }

    /** 整数优先的数值文字（12.0 → "12"，1.5 → "1.5"）。 */
    public static String fmt(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.05) {
            return String.valueOf((long) Math.rint(v));
        }
        return String.format(java.util.Locale.US, "%.1f", v);
    }

    /**
     * 按 {@link StatsRange#dayKeys} 的顺序补零成柱状图。
     *
     * <p>缺的天要画成 0 高度，不能跳过——跳过会让两头的柱子挨在一起，看起来像连续的。</p>
     *
     * @param keys   日期键（{@code yyyy-MM-dd}，早到晚）
     * @param values 该日期的值（没有就是 0）
     * @param mode   见 {@link DayLabel}
     */
    public static ChartSeries filledDays(String title, String unit, List<String> keys,
                                         Map<String, ? extends Number> values, DayLabel mode) {
        List<Bar> bars = new ArrayList<>();
        if (keys != null) {
            for (String k : keys) {
                Number n = values == null ? null : values.get(k);
                double v = n == null ? 0 : n.doubleValue();
                bars.add(new Bar(mode == DayLabel.MONTH_DAY ? shortDay(k) : k, v));
            }
        }
        return new ChartSeries(title, unit, false, bars);
    }

    /** 日期标签的形态。 */
    public enum DayLabel {
        /** {@code 2026-11-08}（柱少时用，信息全）。 */
        FULL,
        /** {@code 11-08}（30 天时用，省宽度）。 */
        MONTH_DAY
    }

    /** {@code 2026-11-08} → {@code 11-08}。 */
    public static String shortDay(String key) {
        if (key == null) {
            return "";
        }
        int dash = key.indexOf('-');
        return dash >= 0 && key.length() > dash + 1 ? key.substring(dash + 1) : key;
    }

    /**
     * 横轴标签抽稀的**步长**：每隔几个画一个。
     *
     * <h3>为什么按像素宽度算，而不是按「几个点」</h3>
     * 实测（2026-11-08 真机）：7 根柱子按「≤7 就全画」的规则全画了，
     * 但标签是 {@code 2026-11-02} 这种 10 个字符，比槽位还宽 → 直接糊成一团。
     * 同一个规则在粗体/大字号/主题字体下也会失效。所以这里直接比像素：
     * 标签宽度超过槽位的 90% 就跳着画。
     *
     * @param labelWidthPx 单个标签的像素宽（调用方用 {@code Paint.measureText} 量）
     * @param slotWidthPx  每个槽位的像素宽
     * @return 步长（1 = 每个都画）
     */
    public static int labelStep(float labelWidthPx, float slotWidthPx) {
        if (slotWidthPx <= 0 || labelWidthPx <= 0) {
            return 1;
        }
        int step = (int) Math.ceil(labelWidthPx / Math.max(1f, slotWidthPx * 0.9f));
        return Math.max(1, step);
    }

    /**
     * 这个下标要不要画标签。
     *
     * <p>最后一个**一定**画：否则看不出图截止到哪天。</p>
     */
    public static boolean showLabelAt(int index, int count, int step) {
        if (count <= 0 || index < 0 || index >= count) {
            return false;
        }
        return index % Math.max(1, step) == 0 || index == count - 1;
    }
}
