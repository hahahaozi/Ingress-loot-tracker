import io.loottracker.ingress.GlyphDetector;
import io.loottracker.ingress.GlyphStrokeReader;
import io.loottracker.ingress.GlyphTable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 阈值扫描：找出「节点填充阈值 / 边上亮度阈值 / 覆盖比例」的最佳组合。
 *
 * <p>性能要点：**每帧只解码一次并降到采样分辨率**（316 宽），之后所有组合都在采样图上跑。
 * 早前每组合重解码 112 帧 PNG，16 组合要十几分钟；现在总共几十秒。</p>
 *
 * <p>{@link GlyphDetector.Layout} 的坐标本来就是采样空间的，所以把采样图当作"源图"传入
 * {@link GlyphStrokeReader#read} 正好对齐（映射比例为 1）。</p>
 */
public final class EdgeSweep {

    public static void main(String[] args) throws Exception {
        String framesDir = args.length > 0 ? args[0] : "captures/glyph-session";
        String tableFile = args.length > 1 ? args[1] : "captures/glyph-data/glyph_line.csv";
        GlyphTable table = GlyphTable.parse(new String(
                Files.readAllBytes(new File(tableFile).toPath()), StandardCharsets.UTF_8));

        File[] files = new File(framesDir).listFiles((d, n) -> n.toLowerCase().endsWith(".png") || n.toLowerCase().endsWith(".jpg"));
        if (files == null) {
            System.out.println("没有帧");
            return;
        }
        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));

        // 1) 一次性解码 + 降采样
        List<Sample> samples = new ArrayList<>();
        for (File f : files) {
            BufferedImage img = ImageIO.read(f);
            if (img == null) {
                continue;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            int stride = Math.max(1, Math.round(w / (float) GlyphDetector.targetWidth()));
            int w2 = w / stride;
            int h2 = h / stride;
            int[] full = img.getRGB(0, 0, w, h, null, 0, w);
            int[] sampled = new int[w2 * h2];
            for (int y = 0; y < h2; y++) {
                int srcRow = Math.min(h - 1, y * stride) * w;
                for (int x = 0; x < w2; x++) {
                    sampled[y * w2 + x] = full[srcRow + Math.min(w - 1, x * stride)];
                }
            }
            Sample s = new Sample();
            s.name = f.getName();
            s.w = w2;
            s.h = h2;
            s.px = sampled;
            samples.add(s);
        }

        // 2) 学一次几何（第一个符阵帧），同时记下每帧是否符阵（避免把面板帧算进分母）
        GlyphDetector.Layout layout = null;
        int glyphFrames = 0;
        for (Sample s : samples) {
            GlyphDetector.Result det = GlyphDetector.detect(s.px, s.w, s.h);
            s.found = det.found;
            if (det.found) {
                glyphFrames++;
                if (layout == null) {
                    layout = det.layout;
                }
            }
        }
        if (layout == null) {
            System.out.println("没找到符阵帧");
            return;
        }
        System.out.println("帧 " + samples.size() + "，符阵帧 " + glyphFrames + "，几何 " + layout);

        // 3) 用学到的几何**重新**判定每帧（落笔帧只有靠已知几何才能判出来）
        int found2 = 0;
        for (Sample s : samples) {
            s.found = GlyphDetector.detect(s.px, s.w, s.h, layout).found;
            if (s.found) {
                found2++;
            }
        }
        System.out.println("按已知几何重判后符阵帧：" + found2);
        System.out.printf("%n  filled  edge  cover | 落笔帧  识别成功  识别率%n");

        int[] filled = {120, 150, 180};
        int[] edge = {70, 90, 110, 130, 150};
        double[] cover = {0.6, 0.75, 0.9};
        int bestCount = -1;
        String bestCombo = "";
        for (int fl : filled) {
            for (int el : edge) {
                for (double cv : cover) {
                    int drawing = 0;
                    int ok = 0;
                    for (Sample s : samples) {
                        if (!s.found) {
                            continue;
                        }
                        GlyphStrokeReader.Result r = GlyphStrokeReader.read(
                                s.px, s.w, s.h, layout, table, fl, el, cv);
                        if (r.visited.size() < 2) {
                            continue;
                        }
                        drawing++;
                        if (r.name != null) {
                            ok++;
                        }
                    }
                    double rate = drawing == 0 ? 0 : 100.0 * ok / drawing;
                    boolean best = ok > bestCount;
                    System.out.printf("  %5d  %5d  %4.2f | %5d  %7d  %5.1f%%%s%n",
                            fl, el, cv, drawing, ok, rate, best ? "   ←" : "");
                    if (best) {
                        bestCount = ok;
                        bestCombo = "filled=" + fl + " edge=" + el + " cover=" + cv;
                    }
                }
            }
        }
        System.out.println();
        System.out.println("最佳：" + bestCombo + "（识别成功 " + bestCount + " 帧）");
    }

    private static final class Sample {
        String name;
        int w;
        int h;
        int[] px;
        boolean found;
    }
}
