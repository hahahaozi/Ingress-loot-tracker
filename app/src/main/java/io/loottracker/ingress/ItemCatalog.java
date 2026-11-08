package io.loottracker.ingress;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 物品名目录：把 OCR 读到的**中文名**映射回 iOS 导出规范要求的**规范英文名**。
 *
 * <p>为什么需要：iOS 的 CSV 里 {@code item} 列的定义是「游戏印的英文名，取自固定词表」。
 * 而我们读的是中文客户端，所以库里必须同时存两份——{@code item_raw}（OCR 原文，便于回溯）
 * 与 {@code item}（规范英文名，保证与 iOS 数据互通），见 ADR-016。</p>
 *
 * <p>词表来源：{@code _ref/Dynamic-Glyph/Docs/GAME_TEXT_TRANSLATIONS_ALL.csv}（官方中英对照）。
 * 注意简中与繁中并不总是相同（{@code Portal Key} 简中保持英文、繁中是「能量塔鑰匙」），
 * 而 OCR 可能吐出繁体（实测 {@code 薔薇长廊}），所以繁简两套都要收。</p>
 */
public final class ItemCatalog {

    /** {英文规范名, 简体中文名} —— 顺序与官方词表一致。 */
    private static final String[][] PAIRS = {
            {"Resonator", "共振器"},
            {"XMP Burster", "XMP 能量炮"},
            {"Ultra Strike", "破甲弹"},
            {"Power Cube", "Power Cube"},
            {"Portal Shield", "能量塔护盾"},
            {"Aegis Shield", "埃癸斯盾"},
            {"Turret", "Turret"},
            {"Force Amp", "Force Amp"},
            {"Heat Sink", "Heat Sink"},
            {"Multi-Hack", "多次入侵模组"},
            {"Link Amp", "Link Amp"},
            {"SoftBank Ultra Link", "SoftBank 超连结"},
            {"ITO EN Transmuter (+)", "ITO EN Transmuter (+)"},
            {"ITO EN Transmuter (-)", "ITO EN Transmuter (-)"},
            {"Portal Key", "Portal Key"},
            {"Hypercube", "Hypercube"},
            {"ADA Refactor", "ADA Refactor"},
            {"JARVIS Virus", "Jarvis Virus"},
            {"Capsule", "储存胶囊"},
            {"Kinetic Capsule", "动能储存胶囊"},
            {"Media", "媒体"},
            // 以下两条在 PanelParser 词表里存在，但官方 CSV 未收中文，按游戏内文案补齐
            {"Battle Beacon", "战斗信号灯"},
            {"Apex", "Apex"},
    };

    /** 额外别名：繁体写法、以及历史上实测出现过的 OCR 变体 → 规范英文名。 */
    private static final String[][] ALIASES = {
            {"能量塔鑰匙", "Portal Key"},       // 繁中
            {"儲存膠囊", "Capsule"},            // 繁中
            {"動能儲存膠囊", "Kinetic Capsule"}, // 繁中
            {"多次入侵模組", "Multi-Hack"},      // 繁中
            {"破甲彈", "Ultra Strike"},         // 繁中
            {"SoftBank 超連線", "SoftBank Ultra Link"}, // 繁中
            {"媒体", "Media"},
            {"儲存胶囊", "Capsule"},
    };

    /** 归一化名 → 规范英文名。 */
    private static final Map<String, String> BY_NAME = build();

    private ItemCatalog() {
    }

    private static Map<String, String> build() {
        Map<String, String> m = new LinkedHashMap<>();
        for (String[] p : PAIRS) {
            m.put(PanelParser.normalize(p[1]), p[0]);
            m.put(PanelParser.normalize(p[0]), p[0]);
        }
        for (String[] a : ALIASES) {
            m.put(PanelParser.normalize(a[0]), a[1]);
        }
        return m;
    }

    /**
     * 中文（或英文）显示名 → 规范英文名。
     *
     * @return 规范名；词表里没有时返回 {@code ""}（对齐 iOS「读到了行但名字没认出来 → 留空」的约定）
     */
    public static String canonical(String displayName) {
        if (displayName == null || displayName.isEmpty()) {
            return "";
        }
        String hit = BY_NAME.get(PanelParser.normalize(displayName));
        return hit == null ? "" : hit;
    }

    /** 是否在词表里。 */
    public static boolean isKnown(String displayName) {
        return !canonical(displayName).isEmpty();
    }

    /** 词表里全部规范英文名（离线校验用：保证稀有度目录不漏项）。 */
    public static String[] allCanonical() {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (String[] p : PAIRS) {
            set.add(p[0]);
        }
        return set.toArray(new String[0]);
    }
}
