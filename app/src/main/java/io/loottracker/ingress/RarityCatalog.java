package io.loottracker.ingress;

/**
 * 物品稀有度目录（M4-1）：把「物品种类 → 稀有度」的固定关系成表。
 *
 * <h3>为什么稀有度可以「入库后统计」</h3>
 * Ingress 的稀有度是**物品类型的固有属性**，不是每次掉落的随机量。因此绝大多数物品
 * 根本不需要读像素——认出了物品名，稀有度就定了。这正好实现所有者 2026-11-08 的要求
 * （「物品稀有度可入库后统计」）：{@code rarity_source=fixed}，**历史记录也能回填**。
 *
 * <h3>词表出处（照示范工程，不自己发明）</h3>
 * {@code _ref/Dynamic-Glyph/Docs/GEAR_DROP_ITEMS.md} 的「Rarity meters」一节：
 * <ul>
 *   <li><b>固定 Very Rare</b>：Aegis Shield、Hypercube、ADA Refactor、JARVIS Virus、
 *       SoftBank Ultra Link、ITO EN Transmuter (+)、ITO EN Transmuter (-)；</li>
 *   <li><b>固定 Rare</b>：Turret、Force Amp；</li>
 *   <li><b>同一种物品存在多个稀有度</b>（必须读面板上的三段斜条才能定）：
 *       Portal Shield、Heat Sink、Multi-Hack、Link Amp、Kinetic Capsule，
 *       另外 Capsule 的稀有度「未确立」，也走读色；</li>
 *   <li><b>没有稀有度条</b>：Portal Key、Media，以及所有带等级的物品
 *       （Resonator、XMP Burster、Ultra Strike、Power Cube）。</li>
 * </ul>
 *
 * <h3>对导出的影响（GEAR_EXPORT_FORMAT.md 的列定义）</h3>
 * <ul>
 *   <li>{@code rarity}：{@code common}/{@code rare}/{@code veryRare}/{@code unreadable}，
 *       **没有稀有度条或旧记录留空**；</li>
 *   <li>{@code rarity_source}：{@code fixed}（来自本目录）或 {@code read}（来自面板像素）。</li>
 * </ul>
 *
 * <p>本类**只依赖 JDK**，{@code tools/RarityCheck.java} 可在 PC 上离线校验。</p>
 */
public final class RarityCatalog {

    /** 稀有度取值（与 CSV 的 {@code rarity} 列一致）。 */
    public static final String COMMON = "common";
    public static final String RARE = "rare";
    public static final String VERY_RARE = "veryRare";
    /** 有稀有度条但读不出来。 */
    public static final String UNREADABLE = "unreadable";

    /** 稀有度来源（与 CSV 的 {@code rarity_source} 列一致）。 */
    public static final String SOURCE_FIXED = "fixed";
    public static final String SOURCE_READ = "read";

    /** 固定稀有度：规范英文名 → rarity。 */
    private static final String[][] FIXED = {
            {"Aegis Shield", VERY_RARE},
            {"Hypercube", VERY_RARE},
            {"ADA Refactor", VERY_RARE},
            {"JARVIS Virus", VERY_RARE},
            {"SoftBank Ultra Link", VERY_RARE},
            {"ITO EN Transmuter (+)", VERY_RARE},
            {"ITO EN Transmuter (-)", VERY_RARE},
            {"Turret", RARE},
            {"Force Amp", RARE},
    };

    /**
     * 同一种物品有多种稀有度 → 名字**不能**决定稀有度，必须读面板上的三段斜条。
     *
     * <p>顺序无所谓，这里只是查找表。</p>
     */
    private static final String[] MULTI_RARITY = {
            "Portal Shield",
            "Heat Sink",
            "Multi-Hack",
            "Link Amp",
            "Kinetic Capsule",
            "Capsule",
    };

    /**
     * 没有稀有度条 → {@code rarity} 留空（规范：空白 = 未知/不适用）。
     *
     * <p>带等级的物品（Resonator / XMP / Ultra Strike / Power Cube）稀有度不适用；
     * Portal Key 与 Media 在游戏里也不显示稀有度条。</p>
     */
    private static final String[] NO_METER = {
            "Resonator",
            "XMP Burster",
            "Ultra Strike",
            "Power Cube",
            "Portal Key",
            "Media",
    };

    private RarityCatalog() {
    }

    /** 固定稀有度；不是固定稀有度物品时返回 {@code ""}。 */
    public static String fixedRarity(String canonicalName) {
        if (canonicalName == null || canonicalName.isEmpty()) {
            return "";
        }
        for (String[] p : FIXED) {
            if (p[0].equals(canonicalName)) {
                return p[1];
            }
        }
        return "";
    }

    /** 该物品是否「需要读面板上的稀有度条」（多种稀有度共存的物品）。 */
    public static boolean needsMeter(String canonicalName) {
        if (canonicalName == null || canonicalName.isEmpty()) {
            return false;
        }
        for (String s : MULTI_RARITY) {
            if (s.equals(canonicalName)) {
                return true;
            }
        }
        return false;
    }

    /** 该物品是否**没有**稀有度（{@code rarity} 应留空）。 */
    public static boolean hasNoMeter(String canonicalName) {
        if (canonicalName == null || canonicalName.isEmpty()) {
            return false;
        }
        for (String s : NO_METER) {
            if (s.equals(canonicalName)) {
                return true;
            }
        }
        return false;
    }

    /** 该物品的稀有度是否**只能**靠像素读出来。 */
    public static boolean needsPixelRead(String canonicalName) {
        return needsMeter(canonicalName) && fixedRarity(canonicalName).isEmpty();
    }

    /**
     * 这条物品行的最终稀有度与来源。
     *
     * @param canonicalName 规范英文名（{@link ItemCatalog#canonical}）；认不出时传 {@code ""}
     * @param readRarity    面板像素读出来的稀有度（{@link #COMMON}/{@link #RARE}/
     *                      {@link #VERY_RARE}/{@link #UNREADABLE}），没读时传 {@code null}
     * @return {@code {rarity, raritySource}}；两者都为 {@code ""} 表示该留空
     */
    public static String[] resolve(String canonicalName, String readRarity) {
        // ① 名字认不出来 → 什么都不写（空白 = 未知，比猜一个稀有度诚实）
        if (canonicalName == null || canonicalName.isEmpty()) {
            return new String[]{"", ""};
        }
        // ② 固定稀有度：名字就够了，不需要像素（历史记录也能回填）
        String fixed = fixedRarity(canonicalName);
        if (!fixed.isEmpty()) {
            return new String[]{fixed, SOURCE_FIXED};
        }
        // ③ 有稀有度条才能定：像素读到什么写什么，读不到记 unreadable（这是「有读数尝试」的证据）
        if (needsMeter(canonicalName)) {
            String value = readRarity == null || readRarity.isEmpty() ? UNREADABLE : readRarity;
            return new String[]{value, SOURCE_READ};
        }
        // ④ 没有稀有度条（带等级物品、Portal Key、Media、以及词表外的东西）→ 留空
        return new String[]{"", ""};
    }

    /** 稀有度的展示名（统计视图用）。 */
    public static String label(String rarity) {
        if (COMMON.equals(rarity)) {
            return "普通";
        }
        if (RARE.equals(rarity)) {
            return "稀有";
        }
        if (VERY_RARE.equals(rarity)) {
            return "极稀有";
        }
        if (UNREADABLE.equals(rarity)) {
            return "读不出";
        }
        return "（未记录）";
    }

    /** 固定稀有度物品的条数（离线校验用：改动词表时能看出漏了什么）。 */
    public static int fixedCount() {
        return FIXED.length;
    }
}
