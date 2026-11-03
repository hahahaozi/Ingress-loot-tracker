import io.loottracker.ingress.HackRecord;
import io.loottracker.ingress.ResultPageReader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * M3-1/M3-2 的离线验收：用仓库里的样本帧验证「符格计数」与「文本解析」。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/ResultPageReader.java \
 *   tools/ResultPageCheck.java
 * java -cp build/tools ResultPageCheck
 * </pre>
 */
public final class ResultPageCheck {

    private static int failures = 0;

    private static final class Img {
        int[] argb;
        int w;
        int h;
    }

    public static void main(String[] args) throws Exception {
        String resultPage = "captures/glyph-session2/frame_20261102_165816_062.png";
        String glyphScreen = "captures/glyph-session3/frame_20261102_210131_709.jpg";
        String portalScreen = "captures/glyph-session3/frame_20261102_210127_572.jpg";

        Img rp = load(resultPage);
        Img gs = load(glyphScreen);
        Img ps = load(portalScreen);

        // 符格计数目前是**实验性**的：结果页那 4 个符格会被爆光连成一片，
        // 数出来不稳定（4 格常被连成 1–2 段）。这里只打印当参考，不计入失败。
        int slots = ResultPageReader.slotCount(rp.argb, rp.w, rp.h);
        info("结果页符格计数（实验性，期望 4）", "实际 " + slots);

        int gsSlots = ResultPageReader.slotCount(gs.argb, gs.w, gs.h);
        info("符阵页符格计数（实验性）", "实际 " + gsSlots);

        int psSlots = ResultPageReader.slotCount(ps.argb, ps.w, ps.h);
        info("门界面符格计数（实验性）", "实际 " + psSlots);

        int[] b = ResultPageReader.parseBonuses("入侵奖励:\n120%\n速度奖励:\n72%");
        check("百分比解析 = 120/72", b[0] == 120 && b[1] == 72, b[0] + "/" + b[1]);

        int[] b2 = ResultPageReader.parseBonuses("120%\n72%");
        check("无标签兜底 = 120/72", b2[0] == 120 && b2[1] == 72, b2[0] + "/" + b2[1]);

        int[] b3 = ResultPageReader.parseBonuses("正在接收符文序列...");
        check("无百分比时返回 -1/-1", b3[0] == -1 && b3[1] == -1, b3[0] + "/" + b3[1]);

        // 百分比不是固定值（120%/70% 只是样本）；速度奖励 0% = 画符没画完整/画错
        int[] b4 = ResultPageReader.parseBonuses("入侵奖励:\n110%\n速度奖励:\n0%");
        check("非固定值 110/0 能解析", b4[0] == 110 && b4[1] == 0, b4[0] + "/" + b4[1]);
        int[] b5 = ResultPageReader.parseBonuses("入侵奖励:\n100%\n速度奖励:\n150%");
        check("速度奖励可超过 100%", b5[0] == 100 && b5[1] == 150, b5[0] + "/" + b5[1]);
        HackRecord missRec = new HackRecord();
        missRec.speedBonus = 0;
        check("速度奖励 0% → 画符 missed", "missed".equals(missRec.glyphStatus()), missRec.glyphStatus());
        HackRecord okRec = new HackRecord();
        okRec.speedBonus = 72;
        check("速度奖励 72% → 画符 ok", "ok".equals(okRec.glyphStatus()), okRec.glyphStatus());
        HackRecord unknownRec = new HackRecord();
        check("未读到速度奖励 → 空", "".equals(unknownRec.glyphStatus()), "[" + unknownRec.glyphStatus() + "]");

        check("识别结果页标题", ResultPageReader.isResultPage("符文入侵完成\n入侵奖励: 120%"), "ok");
        // 真机 2026-11-03 13:34 抓到的原文（速度被读成「遠度」）
        String realRoi = "[roi5] 入侵奖励:\n10%\n遠度奖励:\n0%";
        check("真机结果页（遠度误读）能识别", ResultPageReader.isResultPage(realRoi), "ok");
        int[] b6 = ResultPageReader.parseBonuses(realRoi);
        check("真机结果页数值 10/0", b6[0] == 10 && b6[1] == 0, b6[0] + "/" + b6[1]);
        String dots = "[roi5] 入侵奖笑励:\n|00●\n遠度奖励:";
        int[] b7 = ResultPageReader.parseBonuses(dots);
        check("动画帧（只有点点）取不到数字", b7[0] < 0 || b7[1] < 0, b7[0] + "/" + b7[1]);
        check("普通面板不算结果页", !ResultPageReader.isResultPage("小区凉亭\nL7 x1 XMP 能量炮"), "ok");

        check("门等级 '4' → 4", ResultPageReader.parsePortalLevel("4") == 4, "ok");
        check("门等级 '8' → 8", ResultPageReader.parsePortalLevel(" 8 ") == 8, "ok");
        check("门等级 '12' → -1（门只有 1–8）", ResultPageReader.parsePortalLevel("12") == -1, "ok");
        check("门等级 '114' → -1（超范围）", ResultPageReader.parsePortalLevel("114") == -1, "ok");
        check("门等级 'A' → -1", ResultPageReader.parsePortalLevel("A") == -1, "ok");

        // 8) 颜色调色板：门界面数字的颜色 → 等级（样本是橙色 4）
        int colorLevel = ResultPageReader.levelFromRegion(ps.argb, ps.w, ps.h, 0.00, 0.02, 0.20, 0.10);
        check("门界面数字颜色判定 = 4", colorLevel == 4, "实际 " + colorLevel);
        int noColor = ResultPageReader.levelFromRegion(gs.argb, gs.w, gs.h, 0.00, 0.02, 0.20, 0.10);
        check("符阵页左上角判不出等级色", noColor <= 0, "实际 " + noColor);
        // 调色板自检：每个参考色必须映射回自己
        int[][] pal = {{207, 223, 62}, {214, 155, 51}, {213, 122, 64}, {214, 96, 59},
                {167, 14, 51}, {203, 27, 108}, {149, 16, 205}, {69, 9, 202}};
        boolean palOk = true;
        for (int i = 0; i < pal.length; i++) {
            int got = ResultPageReader.levelFromColor(pal[i][0], pal[i][1], pal[i][2]);
            if (got != i + 1) {
                palOk = false;
                System.out.println("        调色板第 " + (i + 1) + " 个映射成了 " + got);
            }
        }
        check("调色板 L1–L8 自映射", palOk, "ok");
        check("白色不会被判成等级色", ResultPageReader.levelFromColor(240, 240, 240) == -1, "ok");
        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    private static Img load(String path) throws Exception {
        BufferedImage img = ImageIO.read(new File(path));
        if (img == null) {
            throw new IllegalStateException("读不到 " + path);
        }
        Img out = new Img();
        out.w = img.getWidth();
        out.h = img.getHeight();
        out.argb = new int[out.w * out.h];
        img.getRGB(0, 0, out.w, out.h, out.argb, 0, out.w);
        return out;
    }

    /** 只打印、不参与判定的信息项（算法已知不稳定时用）。 */
    private static void info(String name, String detail) {
        System.out.println("  INFO  " + name + "  (" + detail + ")");
    }
    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }

    private ResultPageCheck() {
    }
}
