import io.loottracker.ingress.GlyphDetector;
import io.loottracker.ingress.GlyphGrid;
import io.loottracker.ingress.GlyphStrokeReader;
import io.loottracker.ingress.GlyphTable;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 笔画识别的**合成端到端**验证（不需要真机）。
 *
 * <p>按真机实测的符阵几何渲染一张画符界面（1264×2780 黑底、11 个圆点、画好的笔画），
 * 再走完整链路：{@link GlyphDetector} 定位 → {@link GlyphStrokeReader} 提取 → {@link GlyphTable} 查表，
 * 用官方题库里的**每一个**画符做真值。</p>
 *
 * <p>为什么值得做：真机录制只有几十帧、覆盖不到词表；合成帧能一次性覆盖全部 142 个画符，
 * 把「几何映射 / 边缘采样 / 长边归一 / 查表」这条链路的回归钉死。
 * 它**不能**替代真机（合成帧没有辉光衰减、抗锯齿差异、笔画抖动）。</p>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphDetector.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphTable.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphStrokeReader.java \
 *   tools/StrokeSynthCheck.java
 * java -cp build/tools StrokeSynthCheck captures/glyph-data [输出目录]
 * </pre>
 */
public final class StrokeSynthCheck {

    // 真机实测几何（采样空间 316×695）：cx=157.7 cy=260 sizeX=237.2 sizeY=284.1
    private static final double CX = 157.74186171643797;
    private static final double CY = 260.0;
    private static final double SIZE_X = 237.24643529728274;
    private static final double SIZE_Y = 284.1;
    private static final int SAMPLE_W = 316;
    private static final int SAMPLE_H = 695;

    private static final int FULL_W = 1264;
    private static final int FULL_H = 2780;
    private static final int SCALE = 4;

    public static void main(String[] args) throws Exception {
        String dataDir = args.length > 0 ? args[0] : "captures/glyph-data";
        String outDir = args.length > 1 ? args[1] : "captures/synth-glyph";
        GlyphTable table = GlyphTable.parse(new String(
                Files.readAllBytes(new File(dataDir, "glyph_line.csv").toPath()), StandardCharsets.UTF_8));
        new File(outDir).mkdirs();
        System.out.println("题库 " + table.size() + " 个画符；合成帧输出到 " + outDir);

        GlyphDetector.Layout layout = new GlyphDetector.Layout(
                CX, CY, SIZE_X, SIZE_Y, SAMPLE_W, SAMPLE_H);

        List<String> bad = new ArrayList<>();
        int ok = 0;
        int noName = 0;
        int wrongName = 0;
        for (String name : table.names()) {
            int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
            BufferedImage img = render(nodes);
            // 按检测器的同一口径降采样
            int[] sampled = sample(img);
            GlyphStrokeReader.Result r = GlyphStrokeReader.read(
                    sampled, SAMPLE_W, SAMPLE_H, layout, table);
            if (name.equals(r.name)) {
                ok++;
            } else if (r.name == null) {
                noName++;
                bad.add(name + " → null  (" + r + " / visited=" + r.visited + " edges=" + r.edges + ")");
            } else {
                wrongName++;
                bad.add(name + " → " + r.name);
            }
            // 存一张样本图便于人工抽查
            if ("enlightenment".equals(name) || "advance".equals(name)) {
                ImageIO.write(img, "png", new File(outDir, "synth-" + name + ".png"));
            }
        }

        System.out.println();
        System.out.println("识别正确 " + ok + "/" + table.size()
                + "，无结果 " + noName + "，认错 " + wrongName);
        for (String b : bad.subList(0, Math.min(10, bad.size()))) {
            System.out.println("  ✗ " + b);
        }
        System.out.println();
        if (ok == table.size()) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL");
            System.exit(1);
        }
    }

    /** 渲染一张「已经画好某个画符」的符阵界面。 */
    private static BufferedImage render(int[] nodes) {
        BufferedImage img = new BufferedImage(FULL_W, FULL_H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, FULL_W, FULL_H);

        int[][] px = new int[GlyphGrid.NODE_COUNT][2];
        for (int i = 0; i < GlyphGrid.NODE_COUNT; i++) {
            px[i][0] = (int) Math.round((CX + (GlyphGrid.POS[i][0] - 0.5) * SIZE_X) * SCALE);
            px[i][1] = (int) Math.round((CY + GlyphGrid.POS[i][1] * SIZE_Y) * SCALE);
        }

        // 1) 所有点是空心环（未经过）——真机里环外径约 44 px
        g.setStroke(new BasicStroke(6f));
        g.setColor(new Color(235, 235, 245));
        for (int i = 0; i < GlyphGrid.NODE_COUNT; i++) {
            g.drawOval(px[i][0] - 20, px[i][1] - 20, 40, 40);
        }

        // 2) 画笔画：先连线，再把路径上的点填实（与真机一致）
        g.setStroke(new BasicStroke(8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(new Color(200, 190, 255));
        for (int i = 0; i + 1 < nodes.length; i++) {
            int a = nodes[i];
            int b = nodes[i + 1];
            g.drawLine(px[a][0], px[a][1], px[b][0], px[b][1]);
        }
        g.setColor(Color.WHITE);
        boolean[] onPath = new boolean[GlyphGrid.NODE_COUNT];
        for (int n : nodes) {
            onPath[n] = true;
        }
        for (int i = 0; i < GlyphGrid.NODE_COUNT; i++) {
            if (onPath[i]) {
                g.fillOval(px[i][0] - 16, px[i][1] - 16, 32, 32);
            }
        }
        g.dispose();
        return img;
    }

    /** 与检测器一致：按 round(width/316) 降采样。 */
    private static int[] sample(BufferedImage img) {
        int stride = Math.max(1, Math.round(img.getWidth() / (float) GlyphDetector.targetWidth()));
        int w2 = img.getWidth() / stride;
        int h2 = img.getHeight() / stride;
        int[] out = new int[w2 * h2];
        for (int y = 0; y < h2; y++) {
            for (int x = 0; x < w2; x++) {
                out[y * w2 + x] = img.getRGB(Math.min(img.getWidth() - 1, x * stride),
                        Math.min(img.getHeight() - 1, y * stride));
            }
        }
        return out;
    }
}
