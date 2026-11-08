package io.loottracker.ingress;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * CSV 导出（M2-A）：按 **iOS `GEAR_EXPORT_FORMAT.md` 的 `format_version 1` 列序**输出。
 *
 * <h3>为什么照 iOS 的列来写</h3>
 * ADR-016 已经把数据库字段对齐了 iOS 命名，所以导出器基本是「填空」：Android 有的填上、
 * 没有的**留空**。规范的关键条款允许这样做——**「空白 = 未知，绝不是 0 或 false」**。
 * 这样同一份文件既能被 iOS 侧的读取方式消化，也不会因为缺字段而撒谎。
 *
 * <h3>硬约束（规范原文要求，少一条就不合规）</h3>
 * <ul>
 *   <li>UTF-8、**无 BOM**、**CRLF** 换行、RFC 4180 引号规则；</li>
 *   <li>一个表头行，列序固定，**每个文件都有全部列**，不加注释行；</li>
 *   <li>**一个物品一行**，记录级列重复；没有物品的记录也占一行（物品列留空）；</li>
 *   <li>按时间排序；</li>
 *   <li>表格安全：`text`/`id` 单元格若以 `= + - @ TAB CR` 开头，前面加单引号。</li>
 * </ul>
 *
 * <h3>Android 侧填不了、故意留空的列</h3>
 * {@code panel_effects}（需要读 ITO EN 效果行）、
 * {@code capture_mode} / {@code game_language_source}（所有者决定不做）、
 * {@code portal_faction} / {@code player_faction} / {@code portal_alignment}（阵营信息，所有者决定不做）。
 *
 * <p>M4 起已填：{@code rarity} / {@code rarity_source}（物品目录 + 面板稀有度条）、
 * {@code multiplied}（数量红字）、{@code slot}（行×2+列）。</p>
 *
 * <p>本类**只依赖 JDK**，可以在 PC 上用 {@code tools/CsvCheck.java} 验证格式，不需要跑 Android。</p>
 */
public final class CsvExporter {

    /** iOS {@code format_version 1} 的完整列序（52 列，顺序不能变）。 */
    public static final String[] HEADER = {
            "format_version",
            "record_id",
            "kind",
            "time_basis",
            "time_bucket_start_utc",
            "time_bucket_end_utc",
            "local_date",
            "local_hour",
            "utc_offset_minutes",
            "session",
            "order",
            "read_status",
            "read_reason",
            "association",
            "observed_panels_read_in_full",
            "both_panels_read",
            "panel",
            "panel_partial",
            "panel_effects",
            "slot",
            "item",
            "level",
            "level_state",
            "rarity",
            "rarity_source",
            "quantity",
            "multiplied",
            "hack_state",
            "hack_glyph_count",
            "hacking_bonus",
            "speed_bonus",
            "hacking_bonus_final",
            "speed_bonus_final",
            "command_mode",
            "speed_command",
            "key_command",
            "speed_command_status",
            "key_command_status",
            "portal_level_low",
            "portal_level_high",
            "portal_level_confidence",
            "portal_level_conflict",
            "capture_mode",
            "game_language",
            "game_language_source",
            "source_app_version",
            "source_app_build",
            "exporter_app_version",
            "exporter_app_build",
            "portal_faction",
            "player_faction",
            "portal_alignment",
    };

    /** 单物品行里用到的空占位（规范：空白=未知）。 */
    private static final String NA = "";

    private CsvExporter() {
    }

    /** 生成的默认文件名：{@code LootTracker-gear-v1-2026-11-02.csv}。 */
    public static String fileName(long epochMs) {
        LocalDateTime t = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneOf(offsetMinutes(epochMs)));
        return String.format(Locale.US, "LootTracker-gear-v1-%04d-%02d-%02d.csv",
                t.getYear(), t.getMonthValue(), t.getDayOfMonth());
    }

    /**
     * 把记录列表转成 CSV 文本。
     *
     * @param records 已按时间排序的记录
     */
    public static String toCsv(List<HackRecord> records) {
        StringBuilder sb = new StringBuilder(4096);
        appendRow(sb, HEADER);
        if (records != null) {
            for (HackRecord r : records) {
                boolean wroteAny = false;
                int slot = 0;
                for (PanelParser.Item it : r.baseItems) {
                    appendRow(sb, itemRow(r, "portal", it, slot++));
                    wroteAny = true;
                }
                slot = 0;
                for (PanelParser.Item it : r.bonusItems) {
                    appendRow(sb, itemRow(r, "bonus", it, slot++));
                    wroteAny = true;
                }
                if (!wroteAny) {
                    // 没有物品的记录也要占一行：记录级列有值，物品列留空
                    appendRow(sb, itemRow(r, NA, null, -1));
                }
            }
        }
        return sb.toString();
    }

    /** 组装一行（52 列，顺序与 {@link #HEADER} 一一对应）。 */
    private static String[] itemRow(HackRecord r, String panel, PanelParser.Item it, int slot) {
        int offsetMin = r.utcOffsetMinutes != 0 ? r.utcOffsetMinutes : offsetMinutes(r.startedAtMs);
        long bucketStart = hourBucketStart(r.startedAtMs, offsetMin);
        long bucketEnd = bucketStart + 3_600_000L;

        String[] f = new String[HEADER.length];
        int i = 0;
        f[i++] = "1";
        f[i++] = safeText(r.recordId());
        f[i++] = r.kind == HackRecord.Kind.DROP ? "drop" : "hack";
        f[i++] = r.kind == HackRecord.Kind.DROP ? "drop_closed" : "hack_first_seen";
        f[i++] = isoSecond(bucketStart);
        f[i++] = isoSecond(bucketEnd);
        f[i++] = localDate(bucketStart, offsetMin);
        f[i++] = String.valueOf(localHour(bucketStart, offsetMin));
        f[i++] = String.valueOf(offsetMin);
        f[i++] = String.valueOf(r.sessionIndex);
        f[i++] = String.valueOf(r.orderInSession);
        f[i++] = emptyIfBlank(r.readStatus);
        f[i++] = emptyIfBlank(r.readReason);        // read_reason（notRead 时才有值）
        f[i++] = emptyIfBlank(r.association);
        f[i++] = String.valueOf(r.baseCount() > 0 && r.bonusCount() > 0);   // observed_panels_read_in_full
        f[i++] = String.valueOf(r.baseCount() > 0 && r.bonusCount() > 0);
        f[i++] = panel;
        f[i++] = String.valueOf((r.baseCount() > 0) != (r.bonusCount() > 0)); // panel_partial（只读到一面）
        f[i++] = NA;                                   // panel_effects：未读（ITO EN 效果行）
        // slot：规范定义「行×2+列」，M4 起由数量文本框位置算出；算不出来时退化成面板内行序
        f[i++] = it == null ? NA
                : String.valueOf(it.slot != null && it.slot >= 0 ? it.slot : slot);
        f[i++] = it == null ? NA : safeText(ItemCatalog.canonical(it.name));
        f[i++] = it == null || it.level.isEmpty() ? NA : it.level.substring(1);
        f[i++] = it == null ? NA : (it.level.isEmpty() ? "notApplicable" : "known");
        // M4-2 稀有度：固定目录优先，其次面板像素；没有稀有度条的物品留空
        String[] rarity = it == null ? new String[]{"", ""} : rarityOf(it);
        f[i++] = rarity[0];
        f[i++] = rarity[1];
        f[i++] = it == null ? NA : String.valueOf(quantityOf(it));
        // M4-3 红字倍率：没读到留空（空白 = 未知，绝不是 false）
        f[i++] = it == null || it.multiplied == null ? NA
                : (it.multiplied ? "true" : "false");
            f[i++] = safeText(r.hackState);                // hack_state（M3-1）
            f[i++] = r.hackGlyphCount > 0 ? String.valueOf(r.hackGlyphCount) : NA;
            f[i++] = r.hackingBonus >= 0 ? String.valueOf(r.hackingBonus) : NA;
            f[i++] = r.speedBonus >= 0 ? String.valueOf(r.speedBonus) : NA;
            f[i++] = r.hackingBonusFinal >= 0 ? String.valueOf(r.hackingBonusFinal) : NA;
            f[i++] = r.speedBonusFinal >= 0 ? String.valueOf(r.speedBonusFinal) : NA;
        f[i++] = r.sqlCommandMode();
        f[i++] = safeText(r.speedCommand);            // speed_command（M3-3）
        f[i++] = safeText(r.keyCommand);              // key_command
        f[i++] = safeText(r.speedCommandStatus);      // speed_command_status
        f[i++] = safeText(r.keyCommandStatus);        // key_command_status
            f[i++] = r.portalLevelLow > 0 ? String.valueOf(r.portalLevelLow) : NA;
            f[i++] = r.portalLevelHigh > 0 ? String.valueOf(r.portalLevelHigh) : NA;
            f[i++] = safeText(r.portalLevelConfidence);
            f[i++] = r.portalLevelConflict ? "true" : NA;
        f[i++] = NA;                                   // capture_mode
        f[i++] = "zh-Hans";                            // game_language：我们只跑中文模型
        f[i++] = NA;                                   // game_language_source
        f[i++] = AppInfo.VERSION;
        f[i++] = String.valueOf(AppInfo.BUILD);
        f[i++] = AppInfo.VERSION;
        f[i++] = String.valueOf(AppInfo.BUILD);
        f[i++] = NA;                                   // portal_faction
        f[i++] = NA;                                   // player_faction
        f[i] = NA;                                     // portal_alignment
        return f;
    }

    private static int quantityOf(PanelParser.Item it) {
        if (it.count == null || it.count.length() < 2) {
            return 0;
        }
        try {
            return Integer.parseInt(it.count.substring(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 稀有度两列（M4-2）。
     *
     * <p>优先用记录里**已经解析过**的值（从库里读回来的记录就是这种）；
     * 否则按「固定目录 → 面板读色」重新解析一遍——这样老记录也能导出正确的固定稀有度。</p>
     */
    private static String[] rarityOf(PanelParser.Item it) {
        String canonical = ItemCatalog.canonical(it.name);
        String read = it.rarity != null && !it.rarity.isEmpty() ? it.rarity : it.readRarity;
        return RarityCatalog.resolve(canonical, read);
    }

    /** RFC 4180 + CRLF。 */
    private static void appendRow(StringBuilder sb, String[] fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escape(fields[i]));
        }
        sb.append("\r\n");
    }

    /** RFC 4180 字段转义（含逗号/引号/换行时加引号并翻倍引号）。公开供离线校验使用。 */
    public static String escape(String v) {
        if (v == null) {
            return "";
        }
        boolean needQuote = v.indexOf(',') >= 0 || v.indexOf('"') >= 0
                || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0;
        String s = needQuote ? v.replace("\"", "\"\"") : v;
        return needQuote ? "\"" + s + "\"" : s;
    }

    /** 表格安全：文本/ID 以危险字符开头时加单引号（规范「Spreadsheet safety」）。 */
    /** 表格安全：文本/ID 以危险字符开头时加单引号（规范「Spreadsheet safety」）。公开供离线校验使用。 */
    public static String safeText(String v) {
        if (v == null || v.isEmpty()) {
            return "";
        }
        char c = v.charAt(0);
        if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r') {
            return "'" + v;
        }
        return v;
    }

    private static String emptyIfBlank(String v) {
        return v == null ? "" : v;
    }

    /** 以 {@code offsetMin} 为本地时区，取该时刻所在整点的起点（epoch ms）。 */
    static long hourBucketStart(long epochMs, int offsetMin) {
        long local = epochMs + offsetMin * 60_000L;
        long hourStartLocal = Math.floorDiv(local, 3_600_000L) * 3_600_000L;
        return hourStartLocal - offsetMin * 60_000L;
    }

    private static String isoSecond(long epochMs) {
        return Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US));
    }

    private static String localDate(long epochMs, int offsetMin) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneOf(offsetMin))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US));
    }

    private static String localHour(long epochMs, int offsetMin) {
        return String.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zoneOf(offsetMin)).getHour());
    }

    /** 固定偏移的时区（用 {@code +08:00} 这类值构造，避免夏令时干扰）。 */
    private static java.time.ZoneId zoneOf(int offsetMin) {
        int total = offsetMin;
        if (total == 0) {
            return ZoneOffset.UTC;
        }
        return ZoneOffset.ofTotalSeconds(total * 60);
    }

    private static int offsetMinutes(long epochMs) {
        return TimeZone.getDefault().getOffset(epochMs) / 60_000;
    }
}
