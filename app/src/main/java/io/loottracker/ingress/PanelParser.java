package io.loottracker.ingress;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 ML Kit 的原始 OCR 文本解析成结构化的掉落物品。
 *
 * <p><b>为什么需要这一层</b>：裸 OCR 的字段级准确率只有 83.5%（8 面板 27 物品实测），
 * 错误高度集中在三类文本问题上，全部可以在这一层修掉：</p>
 * <ol>
 *   <li><b>图标噪声</b>：物品图标常被识别成乱码，混在行首（{@code AL5x1}、{@code 中L4x1}、
 *       {@code 色L4x3}、{@code |令L4x1}、{@code *」L6x1}）。规则：截掉第一个 {@code L<数字>}
 *       （或 {@code x<数字>}）之前的所有字符。</li>
 *   <li><b>行被拆开</b>：{@code AL5x1} 与 {@code XMP 能量炮} 分属两行。规则：某行有等级+数量
 *       但没有名称时，把紧邻的纯文本行接上来（行锚点合并）。</li>
 *   <li><b>生僻字/艺术字识别错</b>：{@code 共报器 → 共振器}、{@code 量炮 → 能量炮}。
 *       规则：与官方物品词表做编辑距离就近匹配。</li>
 * </ol>
 *
 * <p>词表来自参考工程的 {@code Docs/GAME_TEXT_TRANSLATIONS_ALL.csv}（官方中英对照）。</p>
 */
public final class PanelParser {

    private static final String TAG = "M0_PROBE";

    /** hack 模式（与面板类型正交，见 ADR-013）。 */
    public enum HackMode {
        /** 现场 hack。 */
        ONSITE,
        /** 无人机入侵（drone）。 */
        DRONE,
        /** 无法判定。 */
        UNKNOWN
    }

    /** 面板类型（决定统计口径，见 ADR-010/ADR-011）。 */
    public enum PanelType {
        /** 原本掉落面板：标题是传送门名。 */
        BASE,
        /** 画符奖励面板：标题是「奖励物品:」/「获得物品:」/「Gained:」。 */
        BONUS,
        /** 小目标（Bounty Claimed）等非 hack 面板。 */
        BOUNTY,
        /** 无法判定。 */
        UNKNOWN
    }

    /** 一件掉落物品。 */
    public static final class Item {
        public final String level;    // "L4" 或 ""（无等级物品）
        public final String count;    // "x1"
        public final String name;     // 规范化后的名称
        public final String rawName;  // 纠错前的原始名称
        public final boolean corrected;
        /**
         * 稀有度（M4-2）：{@code common}/{@code rare}/{@code veryRare}/{@code unreadable}，
         * 没有稀有度条时为 {@code null}（导出留空）。
         */
        public String rarity;
        /** 稀有度来源：{@code fixed}（物品目录）/ {@code read}（面板像素）；无稀有度时为 null。 */
        public String raritySource;
        /**
         * 红字倍率（M4-3）：{@code TRUE} 数量是红字、{@code FALSE} 白字、
         * {@code null} 没读到（导出留空，**不是 false**）。
         */
        public Boolean multiplied;

        /**
         * 面板像素读出的稀有度（M4-2）：{@code common}/{@code rare}/{@code veryRare}；
         * {@code null} = 没读（这时由 {@link RarityCatalog#resolve} 决定写 {@code unreadable}）。
         */
        public String readRarity;
        /**
         * 物品在面板上的位置（M4，规范定义 {@code 行×2+列}）：由数量文本框的包围盒推出；
         * {@code null} = 没算出来（导出时退化成「面板内行序」）。
         */
        public Integer slot;

        Item(String level, String count, String name, String rawName, boolean corrected) {
            this.level = level;
            this.count = count;
            this.name = name;
            this.rawName = rawName;
            this.corrected = corrected;
        }

        /**
         * 公开构造入口（给包外的离线校验/工具用）。
         *
         * <p>包内代码可以直接用构造器；{@code tools/*Check.java} 在默认包里，需要这个工厂。</p>
         */
        public static Item of(String level, String count, String name) {
            return new Item(level, count, name, name, false);
        }

        /** 该物品行的身份键（跨帧合并、挂载像素读数时用）。 */
        public String identity() {
            return (level == null ? "" : level) + "|" + (count == null ? "" : count)
                    + "|" + (name == null ? "" : name);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(level.isEmpty() ? "" : level).append(' ').append(count).append(' ').append(name);
            if (rarity != null && !rarity.isEmpty()) {
                sb.append(" [").append(rarity);
                if (raritySource != null && !raritySource.isEmpty()) {
                    sb.append('/').append(raritySource);
                }
                sb.append(']');
            }
            if (Boolean.TRUE.equals(multiplied)) {
                sb.append(" [红字]");
            }
            return sb.toString();
        }
    }

    /** 一个面板的解析结果。 */
    public static final class Result {
        public final PanelType type;
        /** 与面板类型正交：现场 / 无人机。 */
        public final HackMode mode;
        public final String header;
        public final List<Item> items;

        Result(PanelType type, HackMode mode, String header, List<Item> items) {
            this.type = type;
            this.mode = mode;
            this.header = header;
            this.items = items;
        }
    }

    /**
     * 官方物品词表（英 + 简中）。
     *
     * <p>注意：部分 mod 在中文客户端里保持英文（Power Cube / Turret / Heat Sink / Link Amp /
     * Portal Key / Hypercube / Force Amp / ITO EN / ADA Refactor / Jarvis Virus），
     * 所以中英两套都要收，不能只收中文。</p>
     */
    private static final String[] VOCAB = {
            "Resonator", "共振器",
            "XMP Burster", "XMP 能量炮",
            "Ultra Strike", "破甲弹",
            "Power Cube",
            "Portal Shield", "能量塔护盾",
            "Aegis Shield", "埃癸斯盾",
            "Turret",
            "Force Amp",
            "Heat Sink",
            "Multi-Hack", "多次入侵模组",
            "Link Amp",
            "SoftBank Ultra Link", "SoftBank 超连结",
            "ITO EN Transmuter (+)", "ITO EN Transmuter (-)",
            "Portal Key",
            "Hypercube",
            "ADA Refactor",
            "JARVIS Virus", "Jarvis Virus",
            "Capsule", "储存胶囊",
            "Kinetic Capsule", "动能储存胶囊",
            "Media", "媒体",
            "Battle Beacon", "战斗信号灯",
            "Apex",
    };

    /** 规范化后的词表（归一化串 → 展示名）。 */
    private static final List<String[]> VOCAB_NORM = buildVocab();

    private static List<String[]> buildVocab() {
        List<String[]> out = new ArrayList<>();
        for (String v : VOCAB) {
            String n = normalize(v);
            if (!n.isEmpty()) {
                out.add(new String[]{n, v});
            }
        }
        return out;
    }

    private static final Pattern P_LEVEL = Pattern.compile("(?i)L\\s*\\d");
    private static final Pattern P_COUNT = Pattern.compile("(?i)x\\s*\\d");
    private static final Pattern P_ITEM_LEVEL =
            Pattern.compile("(?i)^L(\\d)[x×](\\d+)(.*)$");
    private static final Pattern P_ITEM_COUNT =
            Pattern.compile("(?i)^[x×](\\d+)(.*)$");

    private PanelParser() {
    }

    /**
     * 界面固定文案（永远不是传送门名）。
     *
     * <p>为什么需要黑名单：门名没有固定形态，任何 2 个字以上的文本都可能被当成门名。
     * 实测把无人机控制条的「召回」当成了门名，凭空多出一次 hack。这里只拦**整串完全等于**
     * 这些文案的情况——门名里含有这些词（如「移动迷宫」）仍然允许。</p>
     */
    /**
     * 界面文案（不是门名）。**按子串匹配**：OCR 常把同一句读错一个字。
     *
     * <p>实测（2026-11-03 10:08）：无人机控制条 {@code 召回 / 遥控机画面 / 移动} 被读成
     * {@code 召回 / 遥挖机画面 / 59:41 / 移动}——「控」读成「挖」，集合精确匹配漏掉，
     * 于是控制条被当成门名，凭空造出一条 {@code portal=遥挖机画面 base=1} 的假记录。</p>
     */
    private static boolean isChrome(String normalized) {
        // ① 与原来一致：整串精确命中（避免「移动」「攻击」之类词出现在门名里被误杀）
        if (CHROME_WORDS.contains(normalized)) {
            return true;
        }
        // ② 无人机控制条只做**短名单子串**匹配：实测「遥控机画面」会被读成「遥挖机画面」，
        //    精确匹配漏掉后它就成了门名，凭空造出一条假记录。
        return normalized.contains("遥控") || normalized.contains("遥挖")
                || normalized.contains("摇控") || normalized.contains("选择目标");
    }

    private static final java.util.Set<String> CHROME_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "召回", "遥控", "遥控机画面", "移动", "倒计时", "返回", "确认", "取消",
            "完成", "重做", "物品栏", "攻击", "状态", "绑定", "充能", "入侵",
            "入侵奖励", "速度奖励", "已申领小目标", "奖励物品"));

    /** 归一化：去空白、统一乘号/大小写、全角转半角。 */
    static String normalize(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || c == '\u3000') {
                continue;
            }
            if (c == '×' || c == 'Ｘ' || c == 'x' || c == 'X') {
                sb.append('x');
            } else if (c == '：') {
                sb.append(':');
            } else if (c >= '０' && c <= '９') {
                sb.append((char) ('0' + (c - '０')));
            } else if (c >= 'Ａ' && c <= 'Ｚ') {
                sb.append(Character.toLowerCase((char) ('A' + (c - 'Ａ'))));
            } else if (c >= 'ａ' && c <= 'ｚ') {
                sb.append((char) ('a' + (c - 'ａ')));
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * 解析一段 OCR 文本（可以包含 [roi1]/[roi2]/[roi3] 分区标记）。
     */
    public static Result parse(String rawText) {
        List<Item> items = new ArrayList<>();
        String header = "";
        PanelType type = PanelType.UNKNOWN;
        if (rawText == null || rawText.trim().isEmpty()) {
            return new Result(type, HackMode.UNKNOWN, header, items);
        }

        String[] rawLines = rawText.split("\\r?\\n");
        Item pending = null;
        for (String raw : rawLines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            // 分区标记行：[roi1] 标题
            String body = line;
            if (body.startsWith("[roi")) {
                int sp = body.indexOf(']');
                if (sp > 0) {
                    body = body.substring(sp + 1).trim();
                }
                if (body.isEmpty()) {
                    continue;
                }
            }

            // 面板标题（第一个未被识别成物品的分区文本）
            if (header.isEmpty() && type == PanelType.UNKNOWN && !hasItemPattern(body)) {
                String h = classifyHeader(body);
                if (h != null) {
                    type = h.equals("BONUS") ? PanelType.BONUS
                            : h.equals("BOUNTY") ? PanelType.BOUNTY : PanelType.BASE;
                    header = body;
                }
            }

            // 1) 图标噪声剥离
            String work = stripIconNoise(body);

            // 2) 结构化抽取
            Matcher mLevel = P_ITEM_LEVEL.matcher(work);
            Matcher mCount = P_ITEM_COUNT.matcher(work);
            if (mLevel.matches()) {
                pending = flush(items, pending);
                pending = new Item(
                        "L" + mLevel.group(1),
                        "x" + mLevel.group(2),
                        fillName(mLevel.group(3)), "", false);
            } else if (mCount.matches()) {
                pending = flush(items, pending);
                pending = new Item(
                        "",
                        "x" + mCount.group(1),
                        fillName(mCount.group(2)), "", false);
            } else if (pending != null && pending.name.isEmpty() && work.length() >= 2) {
                // 3) 行锚点合并：上一行缺名称，本行是纯文本
                pending = new Item(pending.level, pending.count, fillName(work), "", false);
            }
        }
        flush(items, pending);

        // 4) 词表纠错 + 同一帧内去重
        //    去重是必须的：ROI 之间有重叠（例如底部条 roi4 与「掉落浮动列」roi5 在 y≈80% 处相邻），
        //    同一件物品会被两块 ROI 各读一次，不去重就会数量翻倍（ADR-038）。
        java.util.Set<String> seenKeys = new java.util.LinkedHashSet<>();
        List<Item> fixed = new ArrayList<>(items.size());
        for (Item it : items) {
            if (it.name == null || it.name.length() < 2) {
                continue;
            }
            String[] corrected = fixName(it.name);
            String key = (it.level == null ? "" : it.level) + "|"
                    + (it.count == null ? "" : it.count) + "|"
                    + (corrected[0] == null ? "" : corrected[0]);
            if (!seenKeys.add(key)) {
                continue;
            }
            fixed.add(new Item(it.level, it.count, corrected[0], it.name,
                    Boolean.parseBoolean(corrected[1])));
        }
        // 5) 标题被分列切碎时的补救（2026-11-03 10:14 实测）：
        //    卡片标题「奖励物品:」被 ROI 边界切成 roi2 的「奖励三」+ roi3 的「品:」，
        //    于是这张 BONUS 面板被判成 BASE，画符奖励被算进「原始掉落」。
        PanelType finalType = type;
        String finalHeader = header;
        if (finalType != PanelType.BONUS && finalType != PanelType.BOUNTY) {
            String all = normalize(rawText);
            boolean bonusHint = all.contains("奖励物品") || all.contains("获得物品")
                    || (all.contains("奖励") && (all.contains("物品") || all.contains("品:")));
            if (bonusHint && !fixed.isEmpty()) {
                finalType = PanelType.BONUS;
                if (finalHeader.isEmpty() || isChrome(normalize(finalHeader))) {
                    finalHeader = "奖励物品:";
                }
            }
        }
        return new Result(finalType, detectMode(rawText), finalHeader, fixed);
    }

    /**
     * 判定现场 / 无人机：**无人机模式下，屏幕顶部左侧会出现一行无人机资源**
     * （实测形如 {@code 17,549 XM} + {@code 6,457,711 / 7,000,000 AP}），现场 hack 帧没有这一行。
     *
     * <p>因此 OCR 需要在面板分区之外，额外把**顶部横条**也识别进来（作为最后一个 ROI），
     * 这里用「同时出现 XM 数值与 AP 数值」作为判据。</p>
     */
    static HackMode detectMode(String rawText) {
        // 判据来源：所有者描述的无人机控制界面——
        //   底部左侧「召回」、右侧「倒计时/移动」、中间一个「✕」、最下面一行「遥控机画面」。
        // 其中只有文字部分能靠 OCR 稳定拿到，所以匹配「召回」「遥控」两个关键词。
        //
        // ⚠️ 已知限制（2026-11-02 实测 20 帧）：
        //   掉落面板出现的那些帧里**看不到**无人机控制条（底部与现场帧完全相同），
        //   它只在**操控无人机的时候**显示。因此：
        //   1) 单帧判定会漏 → 必须做**整段会话聚合**（任一会儿出现即判 drone）；
        //   2) 该判据**尚未在真实无人机帧上验证过**（现有数据里没有含「召回/遥控机画面」的帧）。
        //
        // 早前「顶部 XM/AP 数值行」的假设已被证伪（现场帧同样有），不要再启用。
        if (rawText == null) {
            return HackMode.UNKNOWN;
        }
        if (rawText.contains("召回") || rawText.contains("遥控")) {
            return HackMode.DRONE;
        }
        return HackMode.UNKNOWN;
    }

    private static Item flush(List<Item> out, Item pending) {
        if (pending != null) {
            out.add(pending);
        }
        return null;
    }

    /**
     * 把一个名称挂到当前条目上。若条目已经处理完（pending 为空）就返回空串，
     * 由调用方决定丢弃。这里只是把文本原样去掉分隔符返回。
     */
    private static String fillName(String s) {
        if (s == null) {
            return "";
        }
        return s.trim();
    }

    private static boolean hasItemPattern(String s) {
        String w = s.replaceAll("\\s+", "");
        return P_ITEM_LEVEL.matcher(w).matches() || P_ITEM_COUNT.matcher(w).matches();
    }

    /** 截掉第一个 L<数字>（或 x<数字>）之前的内容。 */
    private static String stripIconNoise(String s) {
        Matcher mL = P_LEVEL.matcher(s);
        if (mL.find()) {
            return s.substring(mL.start()).replaceAll("\\s+", "");
        }
        Matcher mC = P_COUNT.matcher(s);
        if (mC.find()) {
            return s.substring(mC.start()).replaceAll("\\s+", "");
        }
        return s.replaceAll("\\s+", "");
    }

    /**
     * 这段文本看起来是不是**真面板的标题**（而不是掉落浮动条 / HUD 噪声）。
     *
     * <p><b>为什么按标题判定，而不是按「有没有物品行」</b>（2026-11-03 实测纠正）：
     * 画符后游戏先在左侧飘出一列**掉落浮动条**（{@code L3 x2} / {@code XMP 能量炮}、
     * {@code x2} / {@code Portal Key}），那不是面板；真正的面板是居中卡片，
     * 标题只有两种实测形态：<b>{@code 入侵:}</b>（原始掉落）与 <b>{@code 奖励物品:}</b>（画符奖励）。
     * 结论：**「{@code L4 x4 名称}」不是判定面板的必要条件**——物品行可以只有名称或只有 {@code xN}。</p>
     */
    public static boolean isPanelTitle(String text) {
        if (text == null) {
            return false;
        }
        String n = normalize(text);
        if (n.isEmpty()) {
            return false;
        }
        return n.contains("奖励物品")
                || n.contains("获得物品")
                || n.contains("获取物品")
                || n.contains("bonus")
                || n.contains("gained");
    }

    /**
     * 这一帧像不像**真的掉落面板**（供采集服务的面板监视判断「该不该算命中」）。
     *
     * <p>只有两条证据：</p>
     * <ol>
     *   <li><b>标题</b>：{@code 奖励物品:} / {@code 获得物品:}（见 {@link #isPanelTitle}）；
     *       卡片面板即使物品行没被 OCR 读全，也能靠标题认出来；</li>
     *   <li><b>至少一件物品</b>：物品行**不要求 {@code L4 x4} 前缀**——有 {@code xN} 即可、
     *       甚至等级/数量都缺也能靠名称进词表（{@link #parse} 的行锚点合并负责）。</li>
     * </ol>
     *
     * <p><b>刻意不做的事</b>：不拿「标题像门名」当判据。{@code 入侵:}、{@code 遥挖机画面}
     * 这类 2–5 个汉字的界面文案会被判成门名，一旦算命中就会在没有物品的帧上连中 3 次、
     * 提前收工——这正是 2026-11-03 那次漏采的原因。</p>
     *
     * <p>真机数据校核（788 帧）：本判据命中 76 帧（全部是含物品的真实面板帧）+ 少量
     * 「奖励物品:」标题帧；当天那次失败采集的 86 帧浮动条**全部判为不是面板**。</p>
     */
    public static boolean looksLikePanel(String rawText, Result parsed) {
        if (parsed == null) {
            return false;
        }
        if (isPanelTitle(rawText) || isPanelTitle(parsed.header)) {
            return true;
        }
        return !parsed.items.isEmpty();
    }

    /** 判定标题类型；返回 "BONUS"/"BOUNTY"/"BASE"，不像标题则返回 null。 */
    private static String classifyHeader(String header) {
        String n = normalize(header);
        if (n.isEmpty()) {
            return null;
        }
        // 注意顺序：标题判定必须在「界面文案排除」之前，
        // 否则 CHROME_WORDS 里的「奖励物品」会先被子串匹配排除掉，BONUS 永远判不出来。
        if (n.contains("奖励物品") || n.contains("获得物品") || n.contains("bonus")
                || n.contains("gained")) {
            return "BONUS";
        }
        if (n.contains("已申领") || n.contains("bountyclaimed") || n.contains("小目标")) {
            return "BOUNTY";
        }
        // 界面文案（不是门名）。无人机控制条上的「召回 / 遥控 / 移动」曾整条被当成门名，
        // 凭空造出一次 hack（实测：calibrate 后的 ROI 把底栏文字切进标题区导致）。
        if (isChrome(n)) {
            return null;
        }
        // 物品名被误读成标题（实测「三量塔护盾」被当成门名，凭空造出一次 hack）。
        // 词表里有的名字一律不当门名。
        if (!ItemCatalog.canonical(header).isEmpty()) {
            return null;
        }
        if (n.contains("奖励物品") || n.contains("获得物品") || n.contains("bonus")
                || n.contains("gained")) {
            return "BONUS";
        }
        if (n.contains("已申领") || n.contains("bountyclaimed") || n.contains("小目标")) {
            return "BOUNTY";
        }
        // 顶部横条（无人机资源行）等 HUD 文本不能被当成门名
        if (n.contains("xm") || n.contains("ap") || n.contains("ap")) {
            if (n.matches(".*\\d.*")) {
                return null;
            }
        }
        // 纯数字/距离类文本（如「16.6公里」「11d 17h」「3F」）不是门名
        if (n.matches(".*\\d.*(公里|km|m|h|min|秒).*")) {
            return null;
        }
        if (header.matches("^[\\d\\s\\.:#,/-]+.*")) {
            return null;
        }
        // 短噪声（实测「LX 8」「EX 1」「L3 A」）这里**不拦**：
        // 一旦在标题解析阶段返回 null，标题就会顺延到下一行（实测顺延成「ADA/-」），
        // 反而造出一条假 hack。统一交给 HackFrame 的门名健全性检查处理（见 P_BAD_HEADER_NOISE）。
        // 传送门名：至少 2 个字符且不含时间串
        if (header.length() >= 2 && !header.matches(".*\\d{2}:\\d{2}.*")) {
            return "BASE";
        }
        return null;
    }

    /** 词表就近匹配，返回 {纠正后名称, "true"/"false"}。 */
    private static String[] fixName(String name) {
        String n = normalize(name);
        for (String[] pair : VOCAB_NORM) {
            if (pair[0].equals(n)) {
                return new String[]{pair[1], "false"};
            }
        }
        // 名称被截断（实测 `L3x4 XMP` 应为 `XMP 能量炮`）→ 用「最短补全」还原：
        // 找以当前名开头、且多出来的字符最少的词表项，且补全长度不超过 4 个字符。
        String prefixBest = null;
        int prefixExtra = Integer.MAX_VALUE;
        for (String[] pair : VOCAB_NORM) {
            if (pair[0].length() > n.length() && pair[0].startsWith(n)) {
                int extra = pair[0].length() - n.length();
                if (extra < prefixExtra) {
                    prefixExtra = extra;
                    prefixBest = pair[1];
                }
            }
        }
        if (prefixBest != null && prefixExtra <= 4) {
            return new String[]{prefixBest, "true"};
        }

        String best = null;
        int bestD = Integer.MAX_VALUE;
        for (String[] pair : VOCAB_NORM) {
            int d = levenshtein(n, pair[0]);
            if (d < bestD) {
                bestD = d;
                best = pair[1];
            }
        }
        int threshold = Math.max(1, n.length() / 4);
        if (best != null && bestD <= threshold && bestD > 0) {
            return new String[]{best, "true"};
        }
        return new String[]{name, "false"};
    }

    private static int levenshtein(String a, String b) {
        int n = a.length();
        int m = b.length();
        if (n == 0) {
            return m;
        }
        if (m == 0) {
            return n;
        }
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return prev[m];
    }
}
