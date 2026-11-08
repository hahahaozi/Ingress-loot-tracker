package io.loottracker.ingress;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 采集期间顺带读到的「元数据」：门等级（M3-2）与结果页成绩（M3-1）。
 *
 * <p><b>为什么单独存</b>：这两类信息不是掉落面板的一部分，但发生在同一次 hack 前后
 * （门界面 → 符阵 → 结果页 → 掉落面板）。采集服务在识别到它们时按时间戳记下来，
 * 入库时再按时间就近匹配到对应记录，避免把它们塞进 OCR 文本里污染面板解析。</p>
 *
 * <p>持久化到 {@code probe/hack-context.json}（追加语义：超过 {@link #MAX_ENTRIES} 条丢最旧）。</p>
 */
public final class HackContext {

    /** 最多保留多少条（防止文件无限增长）。 */
    public static final int MAX_ENTRIES = 200;
    /**
     * 门等级最多回看多久（毫秒）。
     *
     * <p>所有者 2026-11-07 口径：**取最后一次识别到的门**。
     * 不是"最近 3 分钟内"，而是"这次 hack 之前最近读到的那一个"——
     * 因为玩家可能先在别的塔前停留、再走过来 hack，路上读数会刷掉多次；
     * 只要它出现在 hack 之前，就用最后那一次。这里留 20 分钟上限只为挡住隔夜数据。</p>
     */
    public static final long PORTAL_LEVEL_MAX_AGE_MS = 20L * 60L * 1000L;
    /** 结果页允许比记录结束晚多久（毫秒）。 */
    public static final long RESULT_MAX_LAG_MS = 120_000L;

    /** 门界面读到的等级。 */
    public static final class PortalLevel {
        public long tsMs;
        public int level;
        /** 颜色判据与 OCR 数字都读到、但不一致（ADR-046）。 */
        public boolean conflict;

        public PortalLevel() {
        }

        public PortalLevel(long tsMs, int level) {
            this.tsMs = tsMs;
            this.level = level;
        }
    }

    /** 结果页读到的成绩。 */
    public static final class ResultPage {
        public long tsMs;
        /** success | failed */
        public String state = "";
        /** 顶部符格数（-1 = 没数出来）。 */
        public int glyphCount = -1;
        public int hackingBonus = -1;
        public int speedBonus = -1;
    }

    /** 提示屏上的符格数（「开始！⬡⬡⬡⬡」那一排六边形）。 */
    public static final class GlyphSlots {
        public long tsMs;
        public int count;

        public GlyphSlots() {
        }

        public GlyphSlots(long tsMs, int count) {
            this.tsMs = tsMs;
            this.count = count;
        }
    }

    public final List<PortalLevel> portalLevels = new ArrayList<>();
    public final List<ResultPage> results = new ArrayList<>();
    /** hack_glyph_count 的来源：提示屏符格数（ADR-045）。 */
    public final List<GlyphSlots> glyphSlots = new ArrayList<>();

    public void addGlyphSlots(long tsMs, int count) {
        if (count <= 0) {
            return;
        }
        glyphSlots.add(new GlyphSlots(tsMs, count));
        trim(glyphSlots);
    }

    /** 取「这次 hack 的门等级」对应的冲突标记；没有读数返回 false。 */
    public boolean portalLevelConflictFor(long hackStartMs) {
        PortalLevel best = null;
        for (PortalLevel p : portalLevels) {
            if (p.tsMs <= hackStartMs && hackStartMs - p.tsMs <= PORTAL_LEVEL_MAX_AGE_MS) {
                if (best == null || p.tsMs > best.tsMs) {
                    best = p;
                }
            }
        }
        return best != null && best.conflict;
    }

    /** 取 hack 开始前最近一次的提示屏符格数；没有返回 -1。 */
    public int glyphSlotsFor(long hackStartMs) {
        int best = -1;
        long bestTs = Long.MIN_VALUE;
        for (GlyphSlots s : glyphSlots) {
            if (s.tsMs <= hackStartMs && s.tsMs > bestTs && hackStartMs - s.tsMs <= 180_000L) {
                best = s.count;
                bestTs = s.tsMs;
            }
        }
        return best;
    }

    public void addPortalLevel(long tsMs, int level) {
        addPortalLevel(tsMs, level, false);
    }

    public void addPortalLevel(long tsMs, int level, boolean conflict) {
        if (level <= 0) {
            return;
        }
        PortalLevel p = new PortalLevel(tsMs, level);
        p.conflict = conflict;
        portalLevels.add(p);
        trim(portalLevels);
    }

    public void addResult(ResultPage r) {
        if (r == null) {
            return;
        }
        results.add(r);
        trim(results);
    }

    private static void trim(List<?> list) {
        while (list.size() > MAX_ENTRIES) {
            list.remove(0);
        }
    }

    /**
     * 取「这次 hack 的门等级」：时间上不晚于 hack 开始、且不超过
     * {@link #PORTAL_LEVEL_MAX_AGE_MS} 的**最后一条**。
     *
     * @return 找不到返回 -1
     */
    public int portalLevelFor(long hackStartMs) {
        int best = -1;
        long bestTs = Long.MIN_VALUE;
        for (PortalLevel p : portalLevels) {
            // 「最后一次识别到的门」：hack 之前、且在 20 分钟内，取时间最大的一条
            if (p.tsMs <= hackStartMs && p.tsMs > bestTs
                    && hackStartMs - p.tsMs <= PORTAL_LEVEL_MAX_AGE_MS) {
                best = p.level;
                bestTs = p.tsMs;
            }
        }
        return best;
    }

    /**
     * 取「这次 hack 的结果页」：落在 [hack 开始, 记录结束 + {@link #RESULT_MAX_LAG_MS}] 内、
     * 且离 hack 开始最近的**第一条**（结果页在符阵结束后立刻出现）。
     *
     * @return 没有返回 null
     */
    public ResultPage resultFor(long hackStartMs, long hackClosedMs) {
        return resultFor(hackStartMs, hackClosedMs, 2_000L);
    }

    /**
     * 同上，但可以指定「往前看多久」。
     *
     * <p>为什么需要：{@code DROP} 记录（录制从中间开始、没抓到原始面板）的 startedAtMs 是**面板出现时刻**，
     * 而结果页在它之前 5~10 s 就出现了。实测 13:34 那次：结果页 13:34:33、面板命中 13:34:41，
     * 用默认的 2 s 前视窗永远匹配不到。DROP 记录改用 60 s 前视窗。</p>
     */
    public ResultPage resultFor(long hackStartMs, long hackClosedMs, long lookBackMs) {
        long from = hackStartMs - Math.max(2_000L, lookBackMs);
        long to = (hackClosedMs > 0 ? hackClosedMs : hackStartMs) + RESULT_MAX_LAG_MS;
        // 取窗口内**最晚**的那一条：结果页的百分比是**数字滚动动画**
        // （实测同一张卡 12:39:41 三颗点 → 12:39:43 才 86%，13:34 是先 10% 再 30%），
        // 早的帧读到的是中间值。取最晚 = 最终值。
        ResultPage best = null;
        for (ResultPage r : results) {
            if (r.tsMs >= from && r.tsMs <= to) {
                if (best == null || r.tsMs > best.tsMs) {
                    best = r;
                }
            }
        }
        return best;
    }

    // ------------------------------------------------------------------
    // 持久化（无第三方库，格式由本类自己控制）
    // ------------------------------------------------------------------

    public String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"portalLevels\":[");
        for (int i = 0; i < portalLevels.size(); i++) {
            PortalLevel p = portalLevels.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"ts\":").append(p.tsMs).append(",\"level\":").append(p.level).append(",\"conflict\":").append(p.conflict).append('}');
        }
        sb.append("],\"results\":[");
        for (int i = 0; i < results.size(); i++) {
            ResultPage r = results.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"ts\":").append(r.tsMs)
                    .append(",\"state\":\"").append(escape(r.state)).append('"')
                    .append(",\"glyphCount\":").append(r.glyphCount)
                    .append(",\"hackingBonus\":").append(r.hackingBonus)
                    .append(",\"speedBonus\":").append(r.speedBonus)
                    .append('}');
        }
        sb.append("],\"glyphSlots\":[");
        for (int i = 0; i < glyphSlots.size(); i++) {
            GlyphSlots s = glyphSlots.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"ts\":").append(s.tsMs).append(",\"count\":").append(s.count).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * 正则**必须**把收尾的 {@code \}} 也转义。
     *
     * <p>坑（2026-11-03 实机崩在启动）：Android 12+ 的 {@code java.util.regex} 由 ICU 实现，
     * 反斜杠转义后的 {@code \{} 是字面量左括号，但**未转义的 {@code }} 会被 ICU 判成
     * “Unmatched }”直接抛 {@link java.util.regex.PatternSyntaxException}**；桌面 JVM 却容忍它。
     * 于是本地跑得好好的，装到手机上 {@code HackContext} 静态初始化就炸，
     * 连带 {@code CaptureService} 构造失败——App 完全起不来。见 ADR-031。</p>
     */
    private static final Pattern PORTAL_ENTRY =
            compileOrNull("\\{\"ts\":(\\d+),\"level\":(\\d+)(?:,\"conflict\":(true|false))?\\}");
    private static final Pattern SLOT_ENTRY =
            compileOrNull("\\{\"ts\":(\\d+),\"count\":(\\d+)\\}");
    private static final Pattern RESULT_ENTRY = compileOrNull(
            "\\{\"ts\":(\\d+),\"state\":\"([^\"]*)\",\"glyphCount\":(-?\\d+),"
                    + "\"hackingBonus\":(-?\\d+),\"speedBonus\":(-?\\d+)\\}");

    /**
     * 编译失败时返回 {@code null} 而不是抛异常。
     *
     * <p>这些 Pattern 是 {@code static final}，一旦 在 {@code <clinit>} 里抛出，
     * 整个类的初始化就永久失败（{@code NoClassDefFoundError}），采集服务跟着陪葬。
     * 元数据是**锦上添花**，绝不能反过来拖垮掉落数据采集。</p>
     */
    private static Pattern compileOrNull(String regex) {
        try {
            return Pattern.compile(regex);
        } catch (Throwable t) {
            return null;
        }
    }

    public static HackContext parse(String json) {
        HackContext ctx = new HackContext();
        if (json == null) {
            return ctx;
        }
        Matcher p = PORTAL_ENTRY == null ? null : PORTAL_ENTRY.matcher(json);
        while (p != null && p.find()) {
            try {
                PortalLevel pl = new PortalLevel(Long.parseLong(p.group(1)),
                        Integer.parseInt(p.group(2)));
                pl.conflict = "true".equals(p.group(3));
                ctx.portalLevels.add(pl);
            } catch (NumberFormatException ignored) {
                // 跳过坏条目
            }
        }
        Matcher s = SLOT_ENTRY == null ? null : SLOT_ENTRY.matcher(json);
        while (s != null && s.find()) {
            try {
                ctx.addGlyphSlots(Long.parseLong(s.group(1)), Integer.parseInt(s.group(2)));
            } catch (NumberFormatException ignored) {
                // 跳过坏条目
            }
        }
        Matcher r = RESULT_ENTRY == null ? null : RESULT_ENTRY.matcher(json);
        while (r != null && r.find()) {
            try {
                ResultPage rp = new ResultPage();
                rp.tsMs = Long.parseLong(r.group(1));
                rp.state = r.group(2);
                rp.glyphCount = Integer.parseInt(r.group(3));
                rp.hackingBonus = Integer.parseInt(r.group(4));
                rp.speedBonus = Integer.parseInt(r.group(5));
                ctx.results.add(rp);
            } catch (NumberFormatException ignored) {
                // 跳过坏条目
            }
        }
        return ctx;
    }

    /** 从文件读；不存在或损坏时返回空上下文（不抛异常，采集流程不该被它拖垮）。 */
    public static HackContext load(File file) {
        if (file == null || !file.isFile()) {
            return new HackContext();
        }
        try {
            return parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new HackContext();
        }
    }

    /** 写回文件（原子性不要求：坏了也只是丢一次元数据）。 */
    public void save(File file) {
        if (file == null) {
            return;
        }
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                return;
            }
            Files.write(file.toPath(), toJson().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // 忽略：元数据丢失不影响掉落数据
        }
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
