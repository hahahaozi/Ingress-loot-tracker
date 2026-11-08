import io.loottracker.ingress.GearColorReader;
import io.loottracker.ingress.RarityCatalog;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * M4 离线校验：稀有度三段斜条 + 数量红字的读色（{@link GearColorReader}）。
 *
 * <p>两类证据：</p>
 * <ol>
 *   <li><b>合成图</b>：三种稀有度图案 × 多个分辨率 + 矛盾/遮挡/大色块负样本。
 *       合成覆盖能保证「判据没写反」，但不能证明真机准确率。</li>
 *   <li><b>真机帧</b>：{@code captures/m4/frame_20261108_133101_167.jpg}（1264×2780，
 *       2026-11-08 13:31 的「已申领小目标」面板）。这张图上两件物品的稀有度条肉眼可辨：
 *       {@code Turret} 两根紫 + 一根灰 = rare，{@code 多次入侵模组} 一根绿 + 两根灰 = common；
 *       两行的数量都是白字（= 未倍率）。</li>
 * </ol>
 *
 * <p>退出码 0 = 全部通过。</p>
 */
public final class GearColorCheck {

    private static int failures;

    public static void main(String[] args) {
        System.out.println("== 稀有度三段斜条（合成） ==");
        synthetic();
        System.out.println("== 数量红字（合成） ==");
        quantitySynthetic();
        System.out.println("== 真机帧（1264×2780） ==");
        realFrame();
        if (failures > 0) {
            System.out.println("失败 " + failures + " 项");
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    // ------------------------------------------------------------------
    // 合成
    // ------------------------------------------------------------------

    private static void synthetic() {
        String[][] patterns = {
                {RarityCatalog.COMMON, "COMMON", "INACTIVE", "INACTIVE"},
                {RarityCatalog.RARE, "RARE", "RARE", "INACTIVE"},
                {RarityCatalog.VERY_RARE, "VRARE", "VRARE", "VRARE"},
        };
        int[][] sizes = {{94, 72}, {148, 112}, {60, 46}, {200, 160}};
        for (String[] p : patterns) {
            for (int[] sz : sizes) {
                int[] img = meter(sz[0], sz[1], p[1], p[2], p[3]);
                String got = GearColorReader.readRarity(img, sz[0], sz[1]);
                check("稀有度 " + p[0] + " @" + sz[0] + "x" + sz[1], p[0], got);
            }
        }
        // 矛盾图案（紫 + 绿 + 灰）→ 读不出
        check("矛盾图案（紫绿灰）", null,
                GearColorReader.readRarity(meter(94, 72, "RARE", "COMMON", "INACTIVE"), 94, 72));
        // 只亮两根（少一根）→ 读不出
        check("缺第三根", null,
                GearColorReader.readRarity(meter(94, 72, "RARE", "RARE", "BG"), 94, 72));
        // 三根全灰 → 读不出
        check("三根全灰", null,
                GearColorReader.readRarity(meter(94, 72, "INACTIVE", "INACTIVE", "INACTIVE"), 94, 72));
        // 一大块连续红色（不是斜条）→ 读不出
        int[] blob = new int[94 * 72];
        java.util.Arrays.fill(blob, argb(230, 60, 60));
        check("整块红色（光效/图标）", null, GearColorReader.readRarity(blob, 94, 72));
        // 太小的裁剪 → 读不出
        check("裁剪过小", null, GearColorReader.readRarity(new int[8 * 6], 8, 6));
    }

    private static void quantitySynthetic() {
        check("红字 x2", Boolean.TRUE, GearColorReader.readQuantityColor(qty(220, 40, 40), 40, 20));
        check("白字 x2", Boolean.FALSE, GearColorReader.readQuantityColor(qty(235, 235, 235), 40, 20));
        // 文字太暗（整块墨量不足 20 px）
        check("太暗", null, GearColorReader.readQuantityColor(qty(80, 80, 80), 40, 20));
        // 红白各半 → 读不出（框里混进了等级色/光斑）
        int[] half = qty(220, 40, 40);
        for (int y = 0; y < 20; y++) {
            for (int x = 20; x < 30; x++) {
                half[y * 40 + x] = argb(235, 235, 235);
            }
        }
        check("红白混杂", null, GearColorReader.readQuantityColor(half, 40, 20));
    }

    // ------------------------------------------------------------------
    // 真机帧
    // ------------------------------------------------------------------

    private static void realFrame() {
        File f = new File("captures/m4/frame_20261108_133101_167.jpg");
        if (!f.isFile()) {
            System.out.println("  SKIP  缺 " + f.getPath() + "（真机帧不在本机）");
            return;
        }
        BufferedImage im;
        try {
            im = ImageIO.read(f);
        } catch (Exception e) {
            System.out.println("  SKIP  解不开 " + f.getPath() + ": " + e);
            return;
        }
        int w = im.getWidth();
        int h = im.getHeight();
        System.out.println("  帧 " + w + "x" + h);
        int[] frame = new int[w * h];
        im.getRGB(0, 0, w, h, frame, 0, w);

        // 两件物品：{名称, 数量文本框左边, 行中心 Y, 期望稀有度}
        Object[][] rows = {
                {"Turret", 252, 1008, RarityCatalog.RARE},
                {"多次入侵模组(Multi-Hack)", 835, 1008, RarityCatalog.COMMON},
        };
        for (Object[] row : rows) {
            String name = (String) row[0];
            int qtyLeft = (Integer) row[1];
            int centerY = (Integer) row[2];
            String want = (String) row[3];
            int[] rect = GearColorReader.rarityMeterRect(w, h, qtyLeft, centerY);
            if (rect == null) {
                check(name + " 稀有度条矩形", "非空", "null");
                continue;
            }
            int[] crop = GearColorReader.crop(frame, w, h, rect[0], rect[1], rect[2], rect[3]);
            check(name + " 稀有度", want, GearColorReader.readRarity(crop, rect[2], rect[3]));

            // 数量文本框：从锚点向右 44 px、上下各 20 px（实测 xN 就在这个范围里）
            int[] qb = GearColorReader.crop(frame, w, h, qtyLeft, centerY - 20, 44, 40);
            check(name + " 数量为白字（未倍率）", Boolean.FALSE,
                    GearColorReader.readQuantityColor(qb, 44, 40));
        }

        // 兜底定位：数量文字被 OCR 粘成一段时拿不到锚点，改用**列几何**（M4 真机回归 16:11 暴露）
        System.out.println("  --- 列几何兜底（不用数量文本框）---");
        Object[][] byColumn = {
                {"左列 Turret", 0, 1008, RarityCatalog.RARE},
                {"右列 Multi-Hack", 1, 1008, RarityCatalog.COMMON},
        };
        for (Object[] c : byColumn) {
            String name = (String) c[0];
            int column = (Integer) c[1];
            int centerY = (Integer) c[2];
            String want = (String) c[3];
            int[] rect = GearColorReader.rarityMeterRectByColumn(w, h, column, centerY);
            if (rect == null) {
                check(name + " 列几何矩形", "非空", "null");
                continue;
            }
            int[] crop = GearColorReader.crop(frame, w, h, rect[0], rect[1], rect[2], rect[3]);
            check(name + " 稀有度（列几何）", want, GearColorReader.readRarity(crop, rect[2], rect[3]));
        }
    }

    // ------------------------------------------------------------------
    // 合成图工具
    // ------------------------------------------------------------------

    private static int[] meter(int w, int h, String a, String b, String c) {
        int[] img = new int[w * h];
        java.util.Arrays.fill(img, argb(18, 20, 35));
        String[] bars = {a, b, c};
        double barW = w * 0.15;
        double barH = h * 0.55;
        for (int i = 0; i < 3; i++) {
            double cx = w * (0.18 + i * 0.23);
            int color = colorOf(bars[i]);
            for (int y = 0; y < h; y++) {
                double dy = y - h / 2.0;
                if (Math.abs(dy) > barH / 2) {
                    continue;
                }
                double shift = dy * 0.28;                 // 斜条：越往下越往左
                int x0 = (int) Math.round(cx + shift - barW / 2);
                int x1 = (int) Math.round(cx + shift + barW / 2);
                for (int x = Math.max(0, x0); x <= Math.min(w - 1, x1); x++) {
                    img[y * w + x] = color;
                }
            }
        }
        return img;
    }

    private static int colorOf(String kind) {
        switch (kind) {
            case "COMMON":
                return argb(0, 200, 120);
            case "RARE":
                return argb(160, 110, 230);
            case "VRARE":
                return argb(240, 120, 200);
            case "INACTIVE":
                return argb(110, 110, 110);
            default:
                return argb(18, 20, 35);
        }
    }

    private static int[] qty(int r, int g, int b) {
        int[] img = new int[40 * 20];
        java.util.Arrays.fill(img, argb(20, 22, 38));
        int color = argb(r, g, b);
        // 画一个粗略的 "x2"：两笔
        for (int y = 3; y < 17; y++) {
            int x1 = y + 4;
            int x2 = 20 - y;
            if (x1 < 18) {
                img[y * 40 + x1] = color;
                img[y * 40 + (x1 + 1)] = color;
            }
            if (x2 > 4 && x2 < 18) {
                img[y * 40 + x2] = color;
                img[y * 40 + (x2 + 1)] = color;
            }
        }
        for (int y = 5; y < 15; y++) {
            for (int x = 24; x < 34; x++) {
                if (y == 5 || y == 14 || x == 24 || x == 33) {
                    img[y * 40 + x] = color;
                }
            }
        }
        return img;
    }

    private static int argb(int r, int g, int b) {
        return 0xFF000000 | (r << 16) | (g << 8) | b;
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
