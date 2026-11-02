import io.loottracker.ingress.GlyphDetector;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 对一段真实录制做时间线分析（M2 验证用）：逐帧跑 {@link GlyphDetector}，
 * 输出「哪几帧是画符界面」，并给出连续的画符区间。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphDetector.java \
 *   tools/SessionAnalyze.java
 * java -cp build/tools SessionAnalyze captures/glyph-session
 * </pre>
 */
public final class SessionAnalyze {

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "captures/glyph-session";
        File[] files = new File(dir).listFiles((d, n) -> n.toLowerCase().endsWith(".png"));
        if (files == null || files.length == 0) {
            System.out.println("没有 PNG：" + dir);
            return;
        }
        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));

        List<Row> rows = new ArrayList<>();
        // 模拟设备行为：一旦拟合出符阵几何就复用到后续帧（落笔状态靠它判定）
        GlyphDetector.Layout layout = null;
        for (File f : files) {
            BufferedImage img = ImageIO.read(f);
            if (img == null) {
                continue;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            int step = 4;
            int w2 = Math.max(1, w / step);
            int h2 = Math.max(1, h / step);
            int[] full = img.getRGB(0, 0, w, h, null, 0, w);
            int[] argb = new int[w2 * h2];
            for (int y = 0; y < h2; y++) {
                int srcRow = Math.min(h - 1, y * step) * w;
                for (int x = 0; x < w2; x++) {
                    argb[y * w2 + x] = full[srcRow + Math.min(w - 1, x * step)];
                }
            }
            GlyphDetector.Result r = GlyphDetector.detect(argb, w2, h2, layout);
            if (r.layout != null) {
                layout = r.layout;
            }
            Row row = new Row();
            row.name = f.getName();
            row.time = row.name.replaceAll(".*frame_(\\d{8}_\\d{6}_\\d{3}).*", "$1");
            row.found = r.found;
            row.blobs = r.blobs;
            row.matched = r.matched;
            row.detail = r.detail;
            row.meanLuma = meanLuma(argb);
            rows.add(row);
        }

        System.out.println("共 " + rows.size() + " 帧");
        System.out.println();
        System.out.println("  序号  时间          found  blobs matched  亮度   说明");
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            System.out.printf("  %3d  %s  %-5s  %4d  %4d  %6.1f  %s%n",
                    i + 1, r.time, r.found ? "YES" : "-", r.blobs, r.matched, r.meanLuma, r.detail);
        }

        // 连续画符区间
        System.out.println();
        int hits = 0;
        for (Row r : rows) {
            if (r.found) {
                hits++;
            }
        }
        System.out.println("判为画符界面：" + hits + " 帧 / " + rows.size());
        List<int[]> runs = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if (!rows.get(i).found) {
                continue;
            }
            int j = i;
            while (j + 1 < rows.size() && rows.get(j + 1).found) {
                j++;
            }
            runs.add(new int[]{i + 1, j + 1});
            i = j;
        }
        System.out.println("连续区间：" + (runs.isEmpty() ? "无" : ""));
        for (int[] run : runs) {
            System.out.println("  第 " + run[0] + "–" + run[1] + " 帧（" + rows.get(run[0] - 1).time
                    + " → " + rows.get(run[1] - 1).time + "）");
        }

        // 亮度分布：帮助判断哪些帧是游戏画面
        double max = -1;
        double min = 999;
        for (Row r : rows) {
            max = Math.max(max, r.meanLuma);
            min = Math.min(min, r.meanLuma);
        }
        System.out.printf("%n亮度范围：%.1f – %.1f%n", min, max);
    }

    private static double meanLuma(int[] argb) {
        double sum = 0;
        int n = 0;
        for (int p : argb) {
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;
            sum += 0.299 * r + 0.587 * g + 0.114 * b;
            n++;
        }
        return n == 0 ? 0 : sum / n;
    }

    private static final class Row {
        String name;
        String time;
        boolean found;
        int blobs;
        int matched;
        String detail = "";
        double meanLuma;
    }
}
