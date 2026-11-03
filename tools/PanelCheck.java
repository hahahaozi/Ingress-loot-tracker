import io.loottracker.ingress.PanelParser;

/**
 * 面板判据回归（真机样本）。
 *
 * <p>样本全部来自 `adb pull` 回来的真机 OCR 文本，不是编的：</p>
 * <ul>
 *   <li><b>浮动条</b>（2026-11-03 08:33 那次漏采）：只有 {...@code 能量塔护盾}/{...@code 共振器}
 *       加 HUD 噪声，**不是面板**；</li>
 *   <li><b>奖励物品面板</b>（11-02 22:08:44）：标题 {@code 奖励物品:} + 两列物品，是面板；</li>
 *   <li><b>原始掉落面板</b>（11-02 22:08:41）：标题是门名 {@code 薔薇长廊} + 两列物品，是面板；</li>
 *   <li><b>失败</b>（{@code 能量塔过热故障}）：按设计**不**靠本函数判面板，
 *       由采集服务的 failish 分支负责，这里锁住「不要误判成面板」。</li>
 * </ul>
 *
 * <p>关键约束（2026-11-03 用户纠正）：物品行**不需要 {@code L4 x4} 前缀**，
 * 所以判据是「有标题」或「至少一件物品」，不是「有完整等级数量」。</p>
 */
public final class PanelCheck {

    /** 2026-11-03 08:33 浮动条：roi2 只有噪声，roi4 抓到最后一个物品名 + HUD。 */
    private static final String FLOATING_A =
            "[roi1] \n"
            + "[roi2] 2\n+10\n"
            + "[roi3] AP\nAD\n9d 17h\n"
            + "[roi4] 能量塔护盾\nO)2,389 凹100\n2,489 / 2,500\nV 11/2\n动能儲存胶囊就绪";

    /** 同一段浮动条的另一帧（只多出 {...@code 共振器}）。 */
    private static final String FLOATING_B =
            "[roi1] \n"
            + "[roi2] \n"
            + "[roi3] 9d 17h\n"
            + "[roi4] 共振器\nO)2,389 凹100\n2,489 /2,500\nV 11/2\n动能储存胶囊就绪";

    /** 11-02 22:08:44 奖励物品面板（BONUS）。
     *  注意第一行 `{@code L4 x4 XMP能量炮}` 是写在一起的，靠 stripIconNoise 抠出来。 */
    private static final String BONUS_PANEL =
            "[roi1] 奖励物品:\n"
            + "[roi2] 《// x1 能量塔护盾\n色L4x4 XMP能量炮\nL4x2共振器\n"
            + "[roi3] L4 x1 Power Cube\nL3 X1 XMP能量炮\n"
            + "[roi4] Oか2,405凹98\n2,503 / 2,500\nV 21:00\n动能儲存胶囊就绪";

    /** 11-02 22:08:41 原始掉落面板（BASE，标题是门名）。 */
    private static final String BASE_PANEL =
            "[roi1] 薔薇长廊\n"
            + "[roi2] L4 x1 Power Cube\nAL4x2XMP\n能量炮\n"
            + "[roi3] AL5x1 XMP 能量炮\nL4x1共振器\n"
            + "[roi4] O2,405 98\n2,503 / 2,500\nV 21:00\n动能储存胶囊就绪";

    /** 失败面板（只有故障文案，没有物品）。 */
    private static final String FAILED =
            "[roi1] 能量塔过热故障\n"
            + "[roi2] \n"
            + "[roi3] \n"
            + "[roi4] 2,500 / 2,500";

    public static void main(String[] args) {
        int bad = 0;

        // 1) 浮动条不能算面板（否则会提前收工）
        bad += expect("浮动条 A 不算面板", PanelParser.looksLikePanel(FLOATING_A,
                PanelParser.parse(FLOATING_A)), false);
        bad += expect("浮动条 B 不算面板", PanelParser.looksLikePanel(FLOATING_B,
                PanelParser.parse(FLOATING_B)), false);
        bad += expect("浮动条没有奖励标题", PanelParser.isPanelTitle(FLOATING_A), false);

        // 2) 奖励物品面板必须算面板
        PanelParser.Result bonus = PanelParser.parse(BONUS_PANEL);
        bad += expect("奖励物品面板算面板", PanelParser.looksLikePanel(BONUS_PANEL, bonus), true);
        bad += expect("奖励物品标题", PanelParser.isPanelTitle(bonus.header), true);
        bad += expect("奖励物品面板类型=BONUS", bonus.type == PanelParser.PanelType.BONUS, true);
        bad += expect("奖励物品面板解析出 ≥3 件", bonus.items.size() >= 3, true);
        boolean hasXmp = false;
        boolean hasShield = false;
        for (PanelParser.Item it : bonus.items) {
            if (it.name.contains("XMP")) {
                hasXmp = true;
            }
            if (it.name.contains("护盾")) {
                hasShield = true;
            }
        }
        bad += expect("奖励物品面板含 XMP", hasXmp, true);
        bad += expect("奖励物品面板含 能量塔护盾（x1，无等级）", hasShield, true);

        // 3) 原始掉落面板（标题是门名）靠物品行认出来
        PanelParser.Result base = PanelParser.parse(BASE_PANEL);
        bad += expect("原始掉落面板算面板", PanelParser.looksLikePanel(BASE_PANEL, base), true);
        bad += expect("原始掉落面板解析出 ≥3 件", base.items.size() >= 3, true);
        bad += expect("原始掉落面板类型=BASE", base.type == PanelParser.PanelType.BASE, true);

        // 4) 失败帧：不靠本判据（由 failish 分支负责），但不能因为标题像门名而误判
        PanelParser.Result failed = PanelParser.parse(FAILED);
        bad += expect("失败帧不算面板（交给 failish）", PanelParser.looksLikePanel(FAILED, failed), false);

        // 5) 等级/数量缺失也不该丢物品：只有 xN 的行必须能进
        String countOnly = "[roi1] 奖励物品:\n[roi2] x1 能量塔护盾\n[roi3] x2 共振器";
        PanelParser.Result co = PanelParser.parse(countOnly);
        bad += expect("只有 xN 也能解析物品", co.items.size() >= 2, true);

        System.out.println(bad == 0 ? "PanelCheck: PASS" : "PanelCheck: FAIL " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    private static int expect(String name, boolean actual, boolean want) {
        if (actual == want) {
            System.out.println("  ok   " + name);
            return 0;
        }
        System.out.println("  FAIL " + name + "（期望 " + want + "，实际 " + actual + "）");
        return 1;
    }
}
