import io.loottracker.ingress.ResultPageReader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * 「开始！⬡⬡⬡⬡」提示屏符格计数（M3-1 的 hack_glyph_count 来源）。
 *
 * <p>所有者 2026-11-08 口径：符格数**以提示屏为准**（结果页那排符格会爆光粘连，数不准）。</p>
 *
 * <p>样本：{@code captures/device-20261103/session-1146/frame_20261103_114638_276.jpg}
 * ——画符开始前那一屏，顶部「开始！」下面并排 4 个六边形 + 倒计时。</p>
 */
public final class GlyphCountCheck {

    private static int bad = 0;

    public static void main(String[] args) throws Exception {
        String prompt = "captures/device-20261103/session-1146/frame_20261103_114638_276.jpg";
        String nonPrompt = "captures/device-20261103/session-1146/frame_20261103_114649_758.jpg";

        File f = new File(prompt);
        if (!f.isFile()) {
            System.out.println("  SKIP  缺样本 " + prompt);
            System.out.println("GlyphCountCheck: PASS（跳过）");
            return;
        }
        int[] argb = load(f);
        int w = W, h = H;

        // 带 & 阈值联合扫描：提示屏从上到下是「开始！」文字 / 4 个六边形 / 倒计时 / 进度条，
        // 带太宽会把文字和倒计时卷进来（实测 0.08~0.20 数成 3 格）
        double[][] bands = {
                {0.115, 0.190}, {0.110, 0.195}, {0.120, 0.185},
                {0.100, 0.200}, {0.080, 0.200},
        };
        int bestBand = -1;
        for (double[] band : bands) {
            for (int lum : new int[]{100, 120, 150, 170}) {
                int c = ResultPageReader.slotCountInBand(argb, w, h, band[0], band[1], lum);
                System.out.println("  band " + band[0] + "~" + band[1] + " 阈值 " + lum + " → " + c);
                if (c == 4 && bestBand < 0) {
                    bestBand = (int) (band[0] * 1000) + (int) band[1];
                }
            }
        }
        int n = ResultPageReader.slotCountInBand(argb, w, h, 0.115, 0.190, 150);
        check("提示屏符格数 = 4（band 0.115~0.190 阈值 150）", n, 4);

        // 结果页那套默认带（y 7.5%~17.5%）在提示屏上给个数只作参考
        int legacy = ResultPageReader.slotCount(argb, w, h);
        System.out.println("  参考：默认带(7.5%~17.5%) 数出来 " + legacy);

        // 非提示屏（掉落帧）不该数出 4
        File g = new File(nonPrompt);
        if (g.isFile()) {
            int[] argb2 = load(g);
            int n2 = ResultPageReader.slotCountInBand(argb2, W, H, 0.08, 0.20);
            check("掉落帧不是 4 格（<=2 或 -1）", n2 <= 2 || n2 == -1, true);
        }

        System.out.println(bad == 0 ? "GlyphCountCheck: PASS" : "GlyphCountCheck: FAIL " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    private static int W;
    private static int H;

    private static int[] load(File f) throws Exception {
        BufferedImage img = ImageIO.read(f);
        W = img.getWidth();
        H = img.getHeight();
        int[] argb = new int[W * H];
        img.getRGB(0, 0, W, H, argb, 0, W);
        return argb;
    }

    private static void check(String name, int actual, int want) {
        if (actual == want) {
            System.out.println("  ok   " + name);
        } else {
            System.out.println("  FAIL " + name + "（期望 " + want + "，实际 " + actual + "）");
            bad++;
        }
    }

    private static void check(String name, boolean actual, boolean want) {
        if (actual == want) {
            System.out.println("  ok   " + name);
        } else {
            System.out.println("  FAIL " + name + "（期望 " + want + "，实际 " + actual + "）");
            bad++;
        }
    }
}
