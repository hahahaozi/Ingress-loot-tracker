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
    /** 画符奖励件数。 */
    public int bonusCount() {
        return bonusItems.size();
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
