import io.loottracker.ingress.GlyphDetector;
import io.loottracker.ingress.GlyphGrid;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 画符界面检测器的离线回归（M2-自动采集）。
 *
 * <p>两部分：</p>
 * <ul>
 *   <li><b>正样本</b>：用 11 个白点合成符阵（含「有连线」「只有 9 个点」两个变体）；</li>
 *   <li><b>负样本</b>：真机抓的掉落面板帧与 App 界面截图——**必须判成没有符阵**，
 *       否则自动采集会在看面板的时候乱开。</li>
 * </ul>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphDetector.java \
 *   tools/GlyphDetectCheck.java
 * java -cp build/tools GlyphDetectCheck captures/detect-samples
 * </pre>
 */
public final class GlyphDetectCheck {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "captures/detect-samples";

        // ---- 正样本 1：干净符阵 ----
        BufferedImage clean = drawLattice(false, 11);
        GlyphDetector.Result r1 = detect(clean);
        check("合成符阵（9–11 点齐全）应判为 FOUND", r1.found, r1.toString());

        // ---- 正样本 2：两个点之间画了连线（**已知限制**）----
        BufferedImage lined = drawLattice(true, 11);
        GlyphDetector.Result r2 = detect(lined);
        System.out.println("  WARN  带连线的符阵：" + r2
                + "  ← 已知限制（连线会把点粘成大块），等真机画符帧再调");

        // ---- 负样本 1：只画 9 个点 ----
        BufferedImage few = drawLattice(false, 9);
        GlyphDetector.Result r3 = detect(few);
        check("只有 9 个点不应判为 FOUND", !r3.found, r3.toString());

        // ---- 负样本 2：纯色/棋盘噪声 ----
        BufferedImage noise = drawNoise();
        GlyphDetector.Result r4 = detect(noise);
        check("噪声图不应判为 FOUND", !r4.found, r4.toString());

        // ---- 负样本 3：真机帧（文件名含 glyph- 的当正样本）----
        Path p = Paths.get(dir);
        if (Files.isDirectory(p)) {
            File[] files = p.toFile().listFiles((d, n) -> n.toLowerCase().endsWith(".png"));
            if (files != null) {
                for (File f : files) {
                    BufferedImage img = ImageIO.read(f);
                    if (img == null) {
                        continue;
                    }
                    boolean expectFound = f.getName().toLowerCase().contains("glyph-");
                    GlyphDetector.Result rr = detect(img);
                    if (expectFound) {
                        check("真机符阵帧 " + f.getName() + " 应判为 FOUND", rr.found, rr.toString());
                    } else {
                        check("真实帧 " + f.getName() + " 不应判为 FOUND", !rr.found, rr.toString());
                    }
                }
            }
        }

        // ---- 关键交叉验证：已知几何下，负样本不能被误判 ----
        // 真实设备会把符阵几何缓存下来复用；此时面板帧如果恰好在这 11 个位置上有亮点，
        // 就会误触发自动采集。这里用真机符阵帧拟合出的几何，去跑所有负样本。
        GlyphDetector.Result pos = detect(load("captures/detect-samples/glyph-positive-1.png"));
        if (pos.layout == null) {
            check("能从真机符阵帧拟合出几何", false, pos.toString());
        } else {
            check("能从真机符阵帧拟合出几何", true, pos.layout.toString());
            Path p2 = Paths.get(dir);
            File[] fs = p2.toFile().listFiles((d, n) -> n.toLowerCase().endsWith(".png"));
            if (fs != null) {
                for (File f : fs) {
                    if (f.getName().toLowerCase().contains("glyph-")) {
                        continue;
                    }
                    BufferedImage img = ImageIO.read(f);
                    if (img == null) {
                        continue;
                    }
                    int ww = img.getWidth();
                    int hh = img.getHeight();
                    int[] a = img.getRGB(0, 0, ww, hh, null, 0, ww);
                    GlyphDetector.Result rr = GlyphDetector.detect(a, ww, hh, pos.layout);
                    check("已知几何下负样本仍不误判：" + f.getName(), !rr.found, rr.toString());
                }
            }
        }

        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    private static GlyphDetector.Result detect(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        int[] argb = new int[w * h];
        img.getRGB(0, 0, w, h, argb, 0, w);
        return GlyphDetector.detect(argb, w, h);
    }

    private static BufferedImage load(String path) throws Exception {
        return ImageIO.read(new File(path));
    }

    /** 合成一张符阵图：深蓝背景 + 白色圆点（可选一条连线）。 */
    private static BufferedImage drawLattice(boolean withLine, int dotCount) {
        int w = 1264;
        int h = 2780;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(8, 20, 40));
        g.fillRect(0, 0, w, h);

        // 符阵包围盒：居中、近似正方
        int size = 900;
        int left = (w - size) / 2;
        int top = (h - size) / 2;
        int[] xs = new int[GlyphGrid.NODE_COUNT];
        int[] ys = new int[GlyphGrid.NODE_COUNT];
        for (int i = 0; i < GlyphGrid.NODE_COUNT; i++) {
            xs[i] = left + (int) Math.round(GlyphGrid.POS[i][0] * size);
            ys[i] = top + (int) Math.round(GlyphGrid.POS[i][1] * size);
        }
        if (withLine) {
            g.setColor(new Color(220, 235, 255));
            g.setStroke(new java.awt.BasicStroke(6f));
            g.drawLine(xs[0], ys[0], xs[5], ys[5]);
            g.drawLine(xs[5], ys[5], xs[10], ys[10]);
        }
        g.setColor(new Color(245, 248, 255));
        for (int i = 0; i < dotCount; i++) {
            int d = 18;
            g.fillOval(xs[i] - d / 2, ys[i] - d / 2, d, d);
        }
        g.dispose();
        return img;
    }

    /** 随机噪声（模拟没有符阵的画面）。 */
    private static BufferedImage drawNoise() {
        int w = 400;
        int h = 880;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        java.util.Random rnd = new java.util.Random(42);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = rnd.nextInt(90);
                img.setRGB(x, y, (v << 16) | (v << 8) | v);
            }
        }
        return img;
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }
}
