package io.loottracker.ingress;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * 一条归组结果：一次 hack（或一组没有归属的掉落面板）。
 *
 * <p>字段命名**对齐 iOS 导出规范**（{@code _ref/Dynamic-Glyph/Docs/GEAR_EXPORT_FORMAT.md}，
 * 见 ADR-016）：现在不写导出器，但字段名与语义先对齐，将来写 CSV 是「填空」而不是「重写」。</p>
 *
 * <p>ADR-011 的核心约束在这里体现为**两个独立的桶**：{@link #baseItems}（原始掉落）与
 * {@link #bonusItems}（画符奖励）。它们属于同一条记录，但必须能分开统计。</p>
 */
public final class HackRecord {

    /** 记录种类，对应 iOS 的 {@code kind} 列。 */
    public enum Kind {
        /** 一次 hack。 */
        HACK,
        /** 一组没有归属到任何 hack 的面板（如录制从中间开始）。 */
        DROP
    }

    /** {@code kind}。 */
    public Kind kind = Kind.HACK;
    /** 门名原文（保留原文，不翻译）。 */
    public String portalName = "";
    /** 第一次看到本次 hack 的时刻（epoch ms），对应 iOS {@code time_basis=hack_first_seen}。 */
    public long startedAtMs;
    /** 关闭时刻（epoch ms），未知时为 0。 */
    public long closedAtMs;
    /** 现场 / 无人机（ADR-013：当前基本恒为 UNKNOWN；手工标记见 ADR-018）。 */
    public PanelParser.HackMode mode = PanelParser.HackMode.UNKNOWN;
    /**
     * 原始 {@code command_mode} 取值，可为手工标记 {@code DRONE_MANUAL} / {@code ONSITE_MANUAL}
     * （ADR-018）。为空时以 {@link #mode} 为准。
     */
    public String commandModeOverride = "";
    /** 本次 hack 是否失败。 */
    public boolean failed;
    /** 失败原因原文（如「能量塔过热故障」）。 */
    public String failReason = "";

    /** 原始掉落（BASE 面板）。 */
    public List<PanelParser.Item> baseItems = new ArrayList<>();
    /** 画符奖励（BONUS 面板）。 */
    public List<PanelParser.Item> bonusItems = new ArrayList<>();

    /** 以下三个对应 iOS 的 {@code read_status} / {@code read_reason} / {@code association}。 */
    public String readStatus = "read";
    public String readReason = "";
    public String association = "ordered";

    /** 采集会话号（本机有效，跨文件无意义，对齐 iOS 的 {@code session} 语义）。 */
    public int sessionIndex;
    /** 本会话内的序号，从 1 开始（对应 iOS 的 {@code order}）。 */
    public int orderInSession;

    /** 采集时区相对 UTC 的分钟偏移（对应 iOS 的 {@code utc_offset_minutes}）。 */
    public int utcOffsetMinutes;

    /**
     * 结果页（M3-1）：{@code 符文入侵完成} 界面上读到的成绩。
     *
     * <p>未知一律用 -1 / 空串，导出时写空列（ADR-023：缺的列留空）。</p>
     */
    /** success | failed | ""（没读到结果页）。 */
    public String hackState = "";
    /** 本局画符个数（结果页顶部符格数），-1 = 未知。 */
    public int hackGlyphCount = -1;
    /** 入侵奖励百分比，-1 = 未知。 */
    public int hackingBonus = -1;
    /** 速度奖励百分比，-1 = 未知。 */
    public int speedBonus = -1;
    /** 动画结束后的最终值（目前与上面同值；保留对齐 iOS）。 */
    public int hackingBonusFinal = -1;
    public int speedBonusFinal = -1;

    /**
     * 门等级（M3-2，ADR-028）：只从门界面左上角大号数字读，**不估算**。
     *
     * <p>没读到就保持 -1，导出为空列。{@code portalLevelSource} 记录来源（{@code portalScreen}）。</p>
     */
    public int portalLevelLow = -1;
    public int portalLevelHigh = -1;
    public String portalLevelConfidence = "";
    public boolean portalLevelConflict;
    public String portalLevelSource = "";
    /** M3-3 命令频道：速度类命令（simple / complex），空 = 没观测到。 */
    public String speedCommand = "";
    /** M3-3 命令频道：钥匙类命令（requestKey / noKey），空 = 没观测到。 */
    public String keyCommand = "";
    public String speedCommandStatus = "";
    public String keyCommandStatus = "";

    /** 从数据库读回时缓存的 id；新建记录时为空，由 {@link #recordId()} 现算。 */
    String _recordId;

    /** 原始掉落件数（便于列表展示，不入库）。 */
    public int baseCount() {
        return baseItems.size();
    }

    /** 写库用的 {@code command_mode} 取值：手工标记优先。 */
    public String sqlCommandMode() {
        return commandModeOverride == null || commandModeOverride.isEmpty()
                ? mode.name() : commandModeOverride;
    }

    /** 是否被手工标记过（ADR-018）。 */
    public boolean isManuallyTagged() {
        return commandModeOverride != null
                && (commandModeOverride.endsWith("_MANUAL"));
    }

    /**
     * HUD 收起态文本：**只有一行**（ADR-035）。
     *
     * <p>游戏内 HUD 不是报表，多占一行就多挡一块画面（面板窄带 y 30%~47% 很容易被压到）。
     * 收起态只给"这一 hack 是什么 + 数量"：{@code 21:46 长廊 原2/奖2}；
     * 物品明细留在点一下展开的详情里。</p>
     *
     * @param maxItems 兼容旧调用（收起态不再列出物品）
     */
    public String hudText(int maxItems) {
        StringBuilder sb = new StringBuilder(64);
        sb.append(timeHm()).append(' ');
        if (failed) {
            sb.append("hack 失败");
        } else {
            if (portalName != null && !portalName.isEmpty()) {
                sb.append(portalName).append(' ');
            }
            if (mode == PanelParser.HackMode.DRONE) {
                sb.append("无人机 ");
            }
            sb.append("原").append(baseQuantity()).append("/奖").append(bonusQuantity());
            if (speedBonus == 0) {
                // 速度奖励 0% ⇒ 画符没画完整/画错（hack 成功、glyph 失败）
                sb.append(" 符✗");
            }
        }
        return sb.toString();
    }

    /** 转 JSON（adb 对账/调试用，字段名对齐 iOS 规范）。 */
    public String toJson() {
        StringBuilder meta = new StringBuilder();
        meta.append(",\n  \"hack_state\": \"").append(hackState)
            .append("\",\n  \"hack_glyph_count\": ").append(hackGlyphCount)
            .append(",\n  \"hacking_bonus\": ").append(hackingBonus)
            .append(",\n  \"speed_bonus\": ").append(speedBonus)
            .append(",\n  \"glyph_status\": \"").append(glyphStatus()).append('"')
            .append(",\n  \"portal_level_low\": ").append(portalLevelLow)
            .append(",\n  \"portal_level_high\": ").append(portalLevelHigh)
            .append(",\n  \"portal_level_source\": \"").append(portalLevelSource).append('"')
            .append(",\n  \"speed_command\": \"").append(speedCommand).append('"')
            .append(",\n  \"key_command\": \"").append(keyCommand).append('"')
            .append(",\n  \"speed_command_status\": \"").append(speedCommandStatus).append('"')
            .append(",\n  \"key_command_status\": \"").append(keyCommandStatus).append('"');
        return toJsonInner(meta.toString());
    }

    /**
     * 画符质量（派生，不入库）：速度奖励 0% ⇒ {@code missed}。
     *
     * <p>所有者口径（2026-11-03）：结果页百分比不是固定值，120%/70% 只是样本；
     * **速度奖励 0% 说明画符没画完整/画错**。所以不用额外识别符格，
     * 速度奖励本身就是画符的验收信号。</p>
     */
    public String glyphStatus() {
        if (speedBonus < 0) {
            return "";
        }
        return speedBonus == 0 ? "missed" : "ok";
    }

    private String toJsonInner(String extra) {
        return "{\"record_id\": " + q(recordId())
                + ", \"kind\": " + q(kind == Kind.DROP ? "drop" : "hack")
                + ", \"command_mode\": " + q(sqlCommandMode())
                + ", \"portal_name\": " + q(portalName)
                + ", \"started_at_utc\": " + startedAtMs
                + ", \"session\": " + sessionIndex
                + ", \"order\": " + orderInSession
                + ", \"failed\": " + failed
                + ", \"fail_reason\": " + q(failReason)
                + ", \"association\": " + q(association)
                + ", \"base_count\": " + baseCount()
                + ", \"bonus_count\": " + bonusCount()
                + ", \"base\": " + itemsJson(baseItems)
                + ", \"bonus\": " + itemsJson(bonusItems)
                + extra
                + '}';
    }

    private static String itemsJson(List<PanelParser.Item> items) {
        StringBuilder sb = new StringBuilder(128);
        sb.append('[');
        for (int i = 0; i < items.size(); i++) {
            PanelParser.Item it = items.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("{\"level\": ").append(q(it.level))
                    .append(", \"count\": ").append(q(it.count))
                    .append(", \"name\": ").append(q(it.name))
                    .append(", \"item\": ").append(q(ItemCatalog.canonical(it.name)))
                    .append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    private static String q(String s) {
        if (s == null) {
            return "\"\"";
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** 本地时间 HH:mm。 */
    public String timeHm() {        return java.time.LocalDateTime
                .ofInstant(java.time.Instant.ofEpochMilli(startedAtMs), java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
    }

    private static String brief(List<PanelParser.Item> items, int maxItems) {
        StringBuilder sb = new StringBuilder(96);
        int n = Math.min(maxItems, items.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(" · ");
            }
            PanelParser.Item it = items.get(i);
            if (!it.level.isEmpty()) {
                sb.append(it.level).append(it.count).append(' ');
            } else {
                sb.append(it.count).append(' ');
            }
            sb.append(it.name);
        }
        if (items.size() > n) {
            sb.append(" …+").append(items.size() - n);
        }
        return sb.toString();
    }
    /** 画符奖励件数。 */
    public int bonusCount() {
        return bonusItems.size();
    }

    /**
     * 原始掉落的**物品总数量**（{@code L6x3} 记 3）。
     *
     * <p>注意与 {@link #baseCount()} 的区别：那是「几行/几种」，这是「几个」。
     * 界面必须把两者说清楚，否则会出现「记录行说 1 件、统计说 3 件」的自相矛盾。</p>
     */
    public int baseQuantity() {
        return quantity(baseItems);
    }

    /** 画符奖励的物品总数量。 */
    public int bonusQuantity() {
        return quantity(bonusItems);
    }

    private static int quantity(List<PanelParser.Item> items) {
        int n = 0;
        for (PanelParser.Item it : items) {
            if (it.count != null && it.count.length() > 1) {
                try {
                    n += Integer.parseInt(it.count.substring(1));
                } catch (NumberFormatException ignored) {
                    // 数量读成非数字时不计入，不影响其它条目
                }
            }
        }
        return n;
    }

    /**
     * 记录 id，对齐 iOS 格式：{@code h|d} + SHA-256 前 128 位的小写十六进制，共 33 字符。
     *
     * <p>iOS 用「启动时随机数 + 会话 + 序号」做哈希源并把它保存下来；我们没有那个随机数，
     * 改用**确定性的组合键**（会话号 / 序号 / 起始时刻 / 门名）——同样唯一、同样稳定，
     * 同一份数据重复归组得到同一个 id，重复导出也不会变成两条。</p>
     */
    public String recordId() {
        if (_recordId != null) {
            return _recordId;
        }
        String key = sessionIndex + "/" + orderInSession + "/" + startedAtMs + "/" + portalName;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(33);
            sb.append(kind == Kind.DROP ? 'd' : 'h');
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit((h[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(h[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须实现的算法，走不到这里
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @Override
    public String toString() {
        return (failed ? "[失败] " + failReason : portalName)
                + "  原始掉落 " + baseCount() + " 件 / 画符奖励 " + bonusCount() + " 件";
    }
}
