package io.loottracker.ingress;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 统计的时间范围（M4.5 统计可视化）。
 *
 * <p>为什么单独一个类：范围决定「起点毫秒」和「要画几根柱子」，两件事都必须**确定**，
 * 否则图表的横轴会随数据多少而变形。它是纯 Java，可以在 PC 上离线验（{@code tools/ChartCheck}）。</p>
 */
public enum StatsRange {

    TODAY("今日"),
    WEEK("近 7 天"),
    MONTH("近 30 天"),
    ALL("全部");

    /** 按钮上的文字。 */
    public final String label;

    StatsRange(String label) {
        this.label = label;
    }

    /** 覆盖天数；{@link #ALL} 返回 0（数据驱动，没有固定天数）。 */
    public int days() {
        switch (this) {
            case TODAY:
                return 1;
            case WEEK:
                return 7;
            case MONTH:
                return 30;
            default:
                return 0;
        }
    }

    /**
     * 起点（epoch ms）。
     *
     * <p>「今日」取的是**本地零点**，不是「now − 24h」——否则凌晨看「今日」会带上前一天下午的数据。</p>
     *
     * @return {@link #ALL} 返回 0，表示不限
     */
    public long sinceMs(long nowMs) {
        int d = days();
        if (d <= 0) {
            return 0L;
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
        return today.minusDays((long) d - 1).atStartOfDay(zone).toInstant().toEpochMilli();
    }

    /**
     * 这个范围的每一天（本地日期，{@code yyyy-MM-dd}，**从早到晚**）。
     *
     * <p>为什么要把「没有数据的那天」也列出来：趋势图缺一天就会把两头接在一起，
     * 看起来像「一直有掉」，实际是「那天没玩」。{@link #ALL} 由数据决定，所以返回空表。</p>
     */
    public List<String> dayKeys(long nowMs) {
        List<String> out = new ArrayList<>();
        int d = days();
        if (d <= 0) {
            return out;
        }
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
        for (int i = d - 1; i >= 0; i--) {
            out.add(today.minusDays(i).toString());
        }
        return out;
    }

    /** 按名字找（持久化设置里存的是名字）。找不到返回 {@link #WEEK}。 */
    public static StatsRange byName(String name) {
        if (name != null) {
            for (StatsRange r : values()) {
                if (r.name().equals(name)) {
                    return r;
                }
            }
        }
        return WEEK;
    }
}
