import io.loottracker.ingress.ItemCatalog;
import io.loottracker.ingress.RarityCatalog;

/**
 * M4 离线校验：物品稀有度目录（{@link RarityCatalog}）。
 *
 * <p>验的是三条判定链：</p>
 * <ol>
 *   <li><b>固定稀有度</b>：Aegis Shield / Hypercube / ADA / JARVIS / SoftBank /
 *       ITO EN (±) 是 veryRare，Turret / Force Amp 是 rare → {@code rarity_source=fixed}；</li>
 *   <li><b>多稀有度物品</b>（Portal Shield / Heat Sink / Multi-Hack / Link Amp /
 *       Kinetic Capsule / Capsule）：必须靠面板像素读，读不到时写 {@code unreadable}、
 *       来源仍是 {@code read}；</li>
 *   <li><b>没有稀有度条</b>（带等级物品 + Portal Key + Media）：两列都留空。</li>
 * </ol>
 *
 * <p>另外扫一遍 {@link ItemCatalog} 的全词表，把「稀有度归属未定」的物品列出来 ——
 * 这样将来词表加了新物品，这里会立刻看出来。</p>
 *
 * <p>退出码 0 = 全部通过。</p>
 */
public final class RarityCheck {

    private static int failures;

    public static void main(String[] args) {
        fixed();
        multi();
        noMeter();
        unknown();
        coverage();
        if (failures > 0) {
            System.out.println("失败 " + failures + " 项");
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    private static void fixed() {
        System.out.println("== 固定稀有度（名字即可定，不需要像素） ==");
        expect("Aegis Shield", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("Hypercube", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("ADA Refactor", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("JARVIS Virus", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("SoftBank Ultra Link", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("ITO EN Transmuter (+)", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("ITO EN Transmuter (-)", RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_FIXED);
        expect("Turret", RarityCatalog.RARE, RarityCatalog.SOURCE_FIXED);
        expect("Force Amp", RarityCatalog.RARE, RarityCatalog.SOURCE_FIXED);
        // 固定稀有度物品即使像素读出了别的，也以目录为准（规范：fixed 由物品身份决定）
        check("Turret 忽略读色结果", "rare|fixed", join(
                RarityCatalog.resolve("Turret", RarityCatalog.COMMON)));
    }

    private static void multi() {
        System.out.println("== 多稀有度物品（必须读面板斜条） ==");
        String[] items = {"Portal Shield", "Heat Sink", "Multi-Hack", "Link Amp",
                "Kinetic Capsule", "Capsule"};
        for (String item : items) {
            check(item + " 需要阅读色", Boolean.TRUE, RarityCatalog.needsPixelRead(item));
            expect(item, RarityCatalog.COMMON, RarityCatalog.SOURCE_READ, RarityCatalog.COMMON);
            expect(item, RarityCatalog.RARE, RarityCatalog.SOURCE_READ, RarityCatalog.RARE);
            expect(item, RarityCatalog.VERY_RARE, RarityCatalog.SOURCE_READ,
                    RarityCatalog.VERY_RARE);
            // 没读到 → unreadable（"有读数尝试但没读出来"），来源仍是 read
            expect(item, RarityCatalog.UNREADABLE, RarityCatalog.SOURCE_READ, null);
        }
    }

    private static void noMeter() {
        System.out.println("== 没有稀有度条（rarity 留空） ==");
        String[] items = {"Resonator", "XMP Burster", "Ultra Strike", "Power Cube",
                "Portal Key", "Media"};
        for (String item : items) {
            check(item + " 无稀有度条", Boolean.TRUE, RarityCatalog.hasNoMeter(item));
            expect(item, "", "");
        }
    }

    private static void unknown() {
        System.out.println("== 认不出的物品名（两列都留空，不猜） ==");
        expect("", "", "");
        expect("完全没见过的东西", "", "");
        // 词表外但有名字：不能凭"像某个物品"就写稀有度
        check("未知名不写 rarity", "|", join(RarityCatalog.resolve("Zzz Unknown", null)));
    }

    private static void coverage() {
        System.out.println("== 词表覆盖（把稀有度归属未定的物品列出来） ==");
        StringBuilder unclassified = new StringBuilder();
        int fixedN = 0;
        int multiN = 0;
        int noMeterN = 0;
        for (String name : ItemCatalog.allCanonical()) {
            if (!RarityCatalog.fixedRarity(name).isEmpty()) {
                fixedN++;
            } else if (RarityCatalog.needsMeter(name)) {
                multiN++;
            } else if (RarityCatalog.hasNoMeter(name)) {
                noMeterN++;
            } else {
                unclassified.append("    · ").append(name).append('\n');
            }
        }
        System.out.println("  固定 " + fixedN + " / 需读色 " + multiN + " / 无条 " + noMeterN);
        if (unclassified.length() > 0) {
            System.out.println("  稀有度未定（这些物品的行会留空）：");
            System.out.print(unclassified);
        }
        // 参考工程列出的四类必须全覆盖，一个都不能漏
        check("固定稀有度条数 = 9", 9, RarityCatalog.fixedCount());
    }

    // ------------------------------------------------------------------

    private static void expect(String item, String rarity, String source) {
        expect(item, rarity, source, null);
    }

    private static void expect(String item, String rarity, String source, String readRarity) {
        String[] got = RarityCatalog.resolve(item, readRarity);
        String want = rarity + "|" + source;
        check(item + (readRarity == null ? "(无读色)" : "(读色=" + readRarity + ")"),
                want, join(got));
    }

    private static String join(String[] pair) {
        return pair[0] + "|" + pair[1];
    }

    private static void check(String name, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) {
            System.out.println("  PASS  " + name + (want instanceof String && ((String) want).isEmpty()
                    ? " -> 留空" : " -> " + got));
        } else {
            failures++;
            System.out.println("  FAIL  " + name + " 期望 " + want + " 实际 " + got);
        }
    }
}
