import io.loottracker.ingress.PanelFacts;
import io.loottracker.ingress.PanelParser;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * M4 离线校验：面板像素读数的落盘 / 读回 / 挂载（{@link PanelFacts}）。
 *
 * <p>这一层是「采集期读像素」与「事后从文本重跑入库」之间的**唯一接口**，
 * 它错了整条 M4 链路就断了，所以单独验：</p>
 * <ol>
 *   <li>文件名对应：{@code frame_x_e3_base.roi.ocr.txt} ↔ {@code frame_x_e3.facts.txt}；</li>
 *   <li>写 → 读回来字段不丢（稀有度 / 红字 / slot）；</li>
 *   <li>按「面板 + 等级 + 数量 + 名字」认人，挂到 {@link PanelParser.Item} 上；</li>
 *   <li>坏行（缺字段、空名）不炸、直接跳过；</li>
 *   <li>没读数时留空（不能写 false）。</li>
 * </ol>
 *
 * <p>退出码 0 = 全部通过。</p>
 */
public final class PanelFactsCheck {

    private static int failures;

    public static void main(String[] args) throws Exception {
        names();
        roundTrip();
        apply();
        badLines();
        if (failures > 0) {
            System.out.println("失败 " + failures + " 项");
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    private static void names() {
        System.out.println("== 文件名对应 ==");
        check("base 面板文本 → episode facts",
                "frame_20261108_132424_060_e3.facts.txt",
                PanelFacts.factsNameOf("frame_20261108_132424_060_e3_base.roi.ocr.txt"));
        check("bonus 面板文本 → 同一个 episode facts",
                "frame_20261108_132424_060_e3.facts.txt",
                PanelFacts.factsNameOf("frame_20261108_132424_060_e3_bonus.roi.ocr.txt"));
        check("非 episode 帧（调试 OCR）→ 自己的 facts",
                "frame_20261108_133058_004.facts.txt",
                PanelFacts.factsNameOf("frame_20261108_133058_004.roi.ocr.txt"));
        check("不是 OCR 文本 → null", null,
                PanelFacts.factsNameOf("frame_20261108_133058_004.jpg"));
        // 奖励面板文本故意 +1 s（归组排序用），facts 文件按 episode 原时刻存 → 必须能找到邻居
        java.util.List<String> cand = PanelFacts.factsCandidates(
                "frame_20261108_165054_477_e1_bonus.roi.ocr.txt");
        check("奖励面板能回溯到 -1 s 的 facts 候选", Boolean.TRUE,
                cand.contains("frame_20261108_165053_477_e1.facts.txt"));
        check("候选第一个仍是原样", "frame_20261108_165054_477_e1.facts.txt", cand.get(0));
    }

    private static void roundTrip() throws Exception {
        System.out.println("== 写 → 读 往返 ==");
        List<PanelFacts.Row> rows = new ArrayList<>();
        rows.add(row(PanelFacts.PANEL_PORTAL, "L4", "x1", "Power Cube", Boolean.FALSE, null, 0));
        rows.add(row(PanelFacts.PANEL_PORTAL, "", "x1", "Portal Shield", null, "rare", 1));
        rows.add(row(PanelFacts.PANEL_BONUS, "", "x2", "多次入侵模组", Boolean.TRUE, "common", 2));

        File tmp = File.createTempFile("facts", ".txt");
        tmp.deleteOnExit();
        PanelFacts.save(tmp, 1794000000000L, 3, rows);

        String text = new String(Files.readAllBytes(tmp.toPath()), StandardCharsets.UTF_8);
        check("文件有版本头", Boolean.TRUE, text.startsWith("# loot-tracker panel facts v1"));
        check("记录了 episode 序号", Boolean.TRUE, text.contains("episodeIndex=3"));

        Map<String, PanelFacts.Row> back = PanelFacts.load(tmp);
        check("读回 3 行", 3, back.size());

        PanelFacts.Row ps = back.get(PanelFacts.PANEL_PORTAL + "||x1|Portal Shield");
        check("Portal Shield 稀有度 = rare", "rare", ps == null ? null : ps.readRarity);
        check("Portal Shield 没写 multiplied（留空）", null,
                ps == null ? Boolean.TRUE : ps.multiplied);
        check("Portal Shield slot = 1", Integer.valueOf(1), ps == null ? null : ps.slot);

        PanelFacts.Row pc = back.get(PanelFacts.PANEL_PORTAL + "|L4|x1|Power Cube");
        check("Power Cube 白字 = false", Boolean.FALSE, pc == null ? null : pc.multiplied);

        PanelFacts.Row mh = back.get(PanelFacts.PANEL_BONUS + "||x2|多次入侵模组");
        check("Multi-Hack 红字 = true", Boolean.TRUE, mh == null ? null : mh.multiplied);
        check("Multi-Hack 稀有度 = common", "common", mh == null ? null : mh.readRarity);
    }

    private static void apply() {
        System.out.println("== 挂到物品行上 ==");
        List<PanelFacts.Row> rows = new ArrayList<>();
        rows.add(row(PanelFacts.PANEL_PORTAL, "L4", "x1", "Power Cube", Boolean.FALSE, null, 4));
        rows.add(row(PanelFacts.PANEL_PORTAL, "", "x1", "Portal Shield", null, "veryRare", 5));
        Map<String, PanelFacts.Row> facts = PanelFacts.index(PanelFacts.parse(toLines(rows)));

        List<PanelParser.Item> items = new ArrayList<>();
        items.add(PanelParser.Item.of("L4", "x1", "Power Cube"));
        items.add(PanelParser.Item.of("", "x1", "Portal Shield"));
        items.add(PanelParser.Item.of("", "x1", "Turret"));      // 没有读数
        int applied = PanelFacts.applyTo(items, PanelFacts.PANEL_PORTAL, facts);
        check("挂上 2 行", 2, applied);
        check("Power Cube multiplied=false", Boolean.FALSE, items.get(0).multiplied);
        check("Power Cube slot=4", Integer.valueOf(4), items.get(0).slot);
        check("Portal Shield readRarity=veryRare", "veryRare", items.get(1).readRarity);
        check("没读数的那行保持 null（不是 false）", null, items.get(2).multiplied);
        check("没读数的那行 slot 保持 null", null, items.get(2).slot);

        // 面板类型记错时（存到 bonus 桶、按 portal 找）也要能认回来
        List<PanelFacts.Row> swapped = new ArrayList<>();
        swapped.add(row(PanelFacts.PANEL_BONUS, "", "x1", "Turret", Boolean.TRUE, null, 0));
        Map<String, PanelFacts.Row> f2 = PanelFacts.index(PanelFacts.parse(toLines(swapped)));
        List<PanelParser.Item> it2 = new ArrayList<>();
        it2.add(PanelParser.Item.of("", "x1", "Turret"));
        check("面板桶不一致也能认回来", 1,
                PanelFacts.applyTo(it2, PanelFacts.PANEL_PORTAL, f2));
        check("认回来的倍率是 true", Boolean.TRUE, it2.get(0).multiplied);
    }

    private static void badLines() {
        System.out.println("== 坏行容错 ==");
        List<PanelFacts.Row> rows = PanelFacts.parse(Arrays.asList(
                "# 注释行",
                "episode=123",
                "",
                "portal\tL4",                       // 字段不足
                "portal\tL4\tx1\t",                 // 名字为空
                "portal\tL4\tx1\tResonator\tmul=1\tR=rare\tS=2\t多余列=x",  // 多余列忽略
                "portal\tL4\tx1\tResonator\tS=不是数字"));   // 坏 slot
        check("坏行被跳过，只留 2 行", 2, rows.size());
        check("多余列不影响", Boolean.TRUE, rows.get(0).multiplied);
        check("坏 slot 当没算出来", null, rows.get(1).slot);

        check("不存在的文件 → 空表", 0, PanelFacts.load(new File("no-such.facts.txt")).size());
    }

    // ------------------------------------------------------------------

    private static PanelFacts.Row row(String panel, String level, String count, String name,
                                      Boolean multiplied, String readRarity, Integer slot) {
        PanelFacts.Row r = new PanelFacts.Row();
        r.panel = panel;
        r.level = level;
        r.count = count;
        r.name = name;
        r.multiplied = multiplied;
        r.readRarity = readRarity;
        r.slot = slot;
        return r;
    }

    private static List<String> toLines(List<PanelFacts.Row> rows) {
        List<String> out = new ArrayList<>();
        for (PanelFacts.Row r : rows) {
            out.add(PanelFacts.lineOf(r).trim());
        }
        return out;
    }

    private static String firstLine(String text) {
        int i = text.indexOf('\n');
        return i < 0 ? text : text.substring(0, i);
    }

    private static void check(String name, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) {
            System.out.println("  PASS  " + name + " -> " + got);
        } else {
            failures++;
            System.out.println("  FAIL  " + name + " 期望 " + want + " 实际 " + got);
        }
    }
}
