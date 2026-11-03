package io.loottracker.ingress;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 归组的一帧输入：把「一帧的 OCR 原文」变成一个归组器能消费的结构。
 *
 * <p>对应 PC 端 {@code scripts/group-hacks.ps1} 的 {@code Load-Frames}。
 * 移植时只取**生效的那一段**逻辑——原脚本 179–194 行有一份被覆盖掉的死代码
 * （{@code $reasonLine} 先赋值一次、随即被重置再赋一次），这里不复刻。</p>
 *
 * <p>本类的三件事，全部来自 M0 实测、不能想当然：</p>
 * <ol>
 *   <li><b>失败帧</b>：hack 失败时没有掉落面板，只有一句提示（实测「能量塔过热故障」）。
 *       这类帧有 0 件物品但**必须保留**，否则失败尝试会消失。</li>
 *   <li><b>垃圾物品</b>：真实物品名不含数字 / {@code #} / {@code @}（实测噪声如 {@code 6#9ZSR}）。</li>
 *   <li><b>门名健全性</b>：门名含 {@code L<数字>} 或 {@code x<数字>} 说明那是被误认成标题的物品行，
 *       不能当 hack 边界（否则会把一次 hack 切成两次）。</li>
 * </ol>
 */
public final class HackFrame {

    /** 帧在归组里的角色（比 {@link PanelParser.PanelType} 多一个失败态）。 */
    public enum Kind {
        /** 标题是传送门名 → 新一次 hack 开始（ADR-012）。 */
        BASE,
        /** 标题是「奖励物品:」→ 画符奖励（ADR-010）。 */
        BONUS,
        /** 小目标面板，不参与统计。 */
        BOUNTY,
        /** hack 失败提示帧。 */
        FAILED,
        /** 无法判定（含门名是 OCR 噪声的帧）。 */
        UNKNOWN
    }

    /** 帧文件名里的时间戳：{@code frame_20261102_081530_123.png}。 */
    private static final Pattern P_TS =
            Pattern.compile("frame_(\\d{8})_(\\d{6})_(\\d{3})");

    /** hack 失败提示文案（实测「能量塔过热故障」；其余来自参考工程词表）。 */
    private static final Pattern P_FAIL = Pattern.compile(
            "过热|不在行动范围|超负荷|running hot|not in range|overload|cooldown|故障",
            Pattern.CASE_INSENSITIVE);

    /** 真实物品名不含数字 / 井号 / at 号。 */
    private static final Pattern P_GARBAGE_NAME = Pattern.compile("[0-9#@]");

    private static final Pattern P_BAD_HEADER_LEVEL = Pattern.compile("(?i)L\\s*\\d");
    private static final Pattern P_BAD_HEADER_COUNT = Pattern.compile("(?i)x\\s*\\d");
    /**
     * 门名位置的「等级噪声」：一两个字母 + 数字（可选尾字母），如 {@code LX 8} / {@code L3 A} / {@code PL3A}。
     *
     * <p>2026-11-03 10:08 实测：无人机控制条帧的 roi2 只有 {@code LX 8}，被当成门名 →
     * 凭空造出 {@code portal=遥挖机画面 base=1} 的假记录。放在这里而不是
     * {@code PanelParser.classifyHeader}：标题解析阶段一旦拒绝，标题会**顺延到下一行**
     * （实测顺延成 {@code ADA/-}），比不拒绝更糟。</p>
     */
    private static final Pattern P_BAD_HEADER_NOISE =
            Pattern.compile("(?i)^[a-z]{1,3}\\s*\\d{1,3}\\s*[a-z]?$");

    /**
     * 传送门信息卡上的距离行（实测形如 {@code 648.7 公里}）。
     *
     * <p>为什么要单独拦：信息卡左侧的物品清单（{@code L7 x1 XMP 能量炮}…）与掉落面板
     * **排版完全同形**，14:48 那段无人机录像就被它造出一条假记录。判据是：
     * 有距离行、且**没有**「奖励物品:」标题 → 这不是掉落面板。</p>
     */
    private static final Pattern P_DISTANCE = Pattern.compile("\\d+(?:\\.\\d+)?\\s*(?:公里|km)",
            Pattern.CASE_INSENSITIVE);
    /** 明确的奖励面板标题。 */
    private static final Pattern P_BONUS_TITLE = Pattern.compile("奖励物品|获得物品|gained|bonus",
            Pattern.CASE_INSENSITIVE);

    /** {@code [roi2] 文本} → 只取文本部分。 */
    private static final Pattern P_ROI_PREFIX = Pattern.compile("^\\[roi\\d+\\]\\s*");

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS", Locale.ROOT);

    /** 帧文件名。 */
    public final String fileName;
    /** 采集时刻（epoch ms，按本机时区解释文件名里的本地时间）。 */
    public final long tsMs;
    /** 归组角色。 */
    public final Kind kind;
    /** 门名 / 奖励物品标题 / 空串。已做健全性过滤。 */
    public final String header;
    /** 已过滤垃圾名的物品。 */
    public final List<PanelParser.Item> items;
    /** 失败原因原文（仅 {@link Kind#FAILED} 非空）。 */
    public final String failReason;
    /** 现场 / 无人机（当前几乎恒为 UNKNOWN，见 ADR-013）。 */
    public final PanelParser.HackMode mode;

    private HackFrame(String fileName, long tsMs, Kind kind, String header,
                      List<PanelParser.Item> items, String failReason, PanelParser.HackMode mode) {
        this.fileName = fileName;
        this.tsMs = tsMs;
        this.kind = kind;
        this.header = header;
        this.items = items;
        this.failReason = failReason;
        this.mode = mode;
    }

    /**
     * 从一帧的 OCR 原文构造。
     *
     * @param fileName 文件名（必须含 {@code frame_yyyyMMdd_HHmmss_SSS}）
     * @param ocrText  OCR 原文（可含 {@code [roiN]} 分区标记）
     * @return 帧；若文件名无时间戳、或这帧既没物品也不是失败提示，返回 {@code null}（调用方跳过）
     */
    public static HackFrame fromOcr(String fileName, String ocrText) {
        if (fileName == null || ocrText == null) {
            return null;
        }
        long ts = parseTs(fileName);
        if (ts < 0) {
            return null;
        }

        PanelParser.Result parsed = PanelParser.parse(ocrText);

        // 传送门信息卡过滤：有「xxx 公里」距离行、且没有「奖励物品:」标题 → 不是掉落面板。
        // 14:48 的无人机录像里，卡片左侧的 L7 x1 XMP 能量炮 被当成画符奖励，造出一条假记录。
        if (!P_BONUS_TITLE.matcher(ocrText).find() && P_DISTANCE.matcher(ocrText).find()) {
            return null;
        }

        // 1) 垃圾物品过滤
        List<PanelParser.Item> items = new ArrayList<>();
        for (PanelParser.Item it : parsed.items) {
            if (it.name != null && !it.name.isEmpty() && !P_GARBAGE_NAME.matcher(it.name).find()) {
                items.add(it);
            }
        }

        // 2) 失败提示
        Matcher fail = P_FAIL.matcher(ocrText);
        boolean isFailed = fail.find();
        String reason = isFailed ? extractReasonLine(ocrText, fail.group()) : "";

        // 空帧直接丢：既没有可统计的物品，也不是失败提示
        if (items.isEmpty() && !isFailed) {
            return null;
        }

        // 3) 门名健全性
        String header = parsed.header == null ? "" : parsed.header.trim();
        while (header.startsWith("|")) {
            header = header.substring(1).trim();
        }
        if (P_BAD_HEADER_LEVEL.matcher(header).find() || P_BAD_HEADER_COUNT.matcher(header).find()
                || P_BAD_HEADER_NOISE.matcher(header).matches()) {
            header = "";
        }

        // 4) 角色
        Kind kind;
        if (isFailed && items.isEmpty()) {
            kind = Kind.FAILED;
        } else {
            kind = switch (parsed.type) {
                case BASE -> Kind.BASE;
                case BONUS -> Kind.BONUS;
                case BOUNTY -> Kind.BOUNTY;
                case UNKNOWN -> Kind.UNKNOWN;
            };
        }
        // 没有门名、或没有物品的 BASE 不算 hack 起点（否则信息卡之类会被当成一次 hack）。
        // 注意：**门名仍然只当"证据"用，不落库**（2026-11-03 所有者决定：不读 PO 名字，
        // 标题文本只用来判断"是不是奖励面板"）。去掉这个证据会让地图上的杂物帧变成记录。
        if (kind == Kind.BASE && (header.isEmpty() || items.isEmpty())) {
            kind = Kind.UNKNOWN;
        }

        return new HackFrame(fileName, ts, kind, header, items, reason, parsed.mode);
    }

    /** 从文件名解析本地时间；失败返回 -1。 */
    static long parseTs(String fileName) {
        Matcher m = P_TS.matcher(fileName);
        if (!m.find()) {
            return -1L;
        }
        try {
            LocalDateTime ldt = LocalDateTime.parse(m.group(1) + m.group(2) + m.group(3), TS_FMT);
            return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    /** 取第一条命中失败关键字的整行，去掉 {@code [roiN]} 前缀。 */
    private static String extractReasonLine(String text, String fallback) {
        for (String line : text.split("\\r?\\n")) {
            if (P_FAIL.matcher(line).find()) {
                String s = P_ROI_PREFIX.matcher(line).replaceAll("").trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        return fallback;
    }
}
