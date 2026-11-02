import io.loottracker.ingress.GlyphDetector;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * 单帧检测调试：打印亮像素占比、候选块数量与按行分布，定位检测器卡在哪一步。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphDetector.java \
 *   tools/DetectorDebug.java
 * java -cp build/tools DetectorDebug captures/glyph-session/frame_xxx.png
 * </pre>
 */
public final class DetectorDebug {

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("用法: DetectorDebug <png> [stride] [bright]");
            return;
        }
        int stride = args.length > 1 ? Integer.parseInt(args[1]) : 4;
        int bright = args.length > 2 ? Integer.parseInt(args[2]) : 170;

        BufferedImage img = ImageIO.read(new File(args[0]));
        int w = img.getWidth();
        int h = img.getHeight();
        int[] full = img.getRGB(0, 0, w, h, null, 0, w);
        int w2 = w / stride;
        int h2 = h / stride;
        int[] argb = new int[w2 * h2];
        for (int y = 0; y < h2; y++) {
            int srcRow = Math.min(h - 1, y * stride) * w;
            for (int x = 0; x < w2; x++) {
                argb[y * w2 + x] = full[srcRow + Math.min(w - 1, x * stride)];
            }
        }
        System.out.println("图像 " + w + "x" + h + " → 采样 " + w2 + "x" + h2
                + "  stride=" + stride + " bright>=" + bright);

        // 与检测器同口径的统计
        boolean[] mask = new boolean[w2 * h2];
        int brightCount = 0;
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;
            int lum = (r * 299 + g * 587 + b * 114) / 1000;
            if (lum >= bright) {
                mask[i] = true;
                brightCount++;
            }
        }
        System.out.printf("亮像素占比 %.4f%n", (double) brightCount / mask.length);

        // 连通域
        boolean[] seen = new boolean[mask.length];
        int[] stack = new int[mask.length];
        int blobs = 0;
        int kept = 0;
        for (int i = 0; i < mask.length; i++) {
            if (!mask[i] || seen[i]) {
                continue;
            }
            int sp = 0;
            stack[sp++] = i;
            seen[i] = true;
            int area = 0, minX = w2, maxX = -1, minY = h2, maxY = -1;
            while (sp > 0) {
                int idx = stack[--sp];
                int cx = idx % w2, cy = idx / w2;
                area++;
                minX = Math.min(minX, cx);
                maxX = Math.max(maxX, cx);
                minY = Math.min(minY, cy);
                maxY = Math.max(maxY, cy);
                int[][] nb = {{cx - 1, cy}, {cx + 1, cy}, {cx, cy - 1}, {cx, cy + 1}};
                for (int[] n : nb) {
                    if (n[0] < 0 || n[0] >= w2 || n[1] < 0 || n[1] >= h2) continue;
                    int ni = n[1] * w2 + n[0];
                    if (mask[ni] && !seen[ni]) {
                        seen[ni] = true;
                        stack[sp++] = ni;
                    }
                }
            }
            blobs++;
            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            double aspect = (double) Math.max(bw, bh) / Math.max(1, Math.min(bw, bh));
            boolean keep = area >= 4 && area <= 400 && aspect <= 2.2;
            if (keep) kept++;
            if (blobs <= 40) {
                System.out.printf("  blob#%2d area=%4d bbox=%dx%d aspect=%.2f center=(%d,%d) %s%n",
                        blobs, area, bw, bh, aspect, (minX + maxX) / 2, (minY + maxY) / 2,
                        keep ? "KEEP" : "drop");
            }
        }
        System.out.println("总块数 " + blobs + "，按检测器过滤后 " + kept);

        // 只看留下的块，打印按行分布（检测器就是卡在这里）
        java.util.List<double[]> dots = new java.util.ArrayList<>();
        seen = new boolean[mask.length];
        for (int i = 0; i < mask.length; i++) {
            if (!mask[i] || seen[i]) {
                continue;
            }
            int sp = 0;
            stack[sp++] = i;
            seen[i] = true;
            int area = 0, minX = w2, maxX = -1, minY = h2, maxY = -1;
            long sx = 0, sy = 0;
            while (sp > 0) {
                int idx = stack[--sp];
                int cx = idx % w2, cy = idx / w2;
                area++;
                sx += cx;
                sy += cy;
                minX = Math.min(minX, cx);
                maxX = Math.max(maxX, cx);
                minY = Math.min(minY, cy);
                maxY = Math.max(maxY, cy);
                int[][] nb = {{cx - 1, cy}, {cx + 1, cy}, {cx, cy - 1}, {cx, cy + 1}};
                for (int[] n : nb) {
                    if (n[0] < 0 || n[0] >= w2 || n[1] < 0 || n[1] >= h2) continue;
                    int ni = n[1] * w2 + n[0];
                    if (mask[ni] && !seen[ni]) {
                        seen[ni] = true;
                        stack[sp++] = ni;
                    }
                }
            }
            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            double aspect = (double) Math.max(bw, bh) / Math.max(1, Math.min(bw, bh));
            if (area >= 4 && area <= 400 && aspect <= 2.2) {
                dots.add(new double[]{(double) sx / area, (double) sy / area});
            }
        }
        dots.sort((a, b) -> Double.compare(a[1], b[1]));
        System.out.println("\n按行聚类（gap = 2% 高度）：");
        double gap = Math.max(2.0, h2 * 0.02);
        int row = 0;
        int count = 0;
        double lastY = -1;
        StringBuilder line = new StringBuilder();
        for (double[] d : dots) {
            if (lastY >= 0 && d[1] - lastY > gap) {
                System.out.printf("  row%2d  y≈%.0f  count=%d  %s%n", row++, lastY, count, line);
                count = 0;
                line.setLength(0);
            }
            count++;
            line.append(String.format("(%.0f,%.0f) ", d[0], d[1]));
            lastY = d[1];
        }
        System.out.printf("  row%2d  y≈%.0f  count=%d  %s%n", row, lastY, count, line);
        System.out.println("\n检测器结果：" + GlyphDetector.detect(argb, w2, h2));
    }
}
