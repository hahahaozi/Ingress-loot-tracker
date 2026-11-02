package io.loottracker.ingress;

import java.util.ArrayList;
import java.util.List;

/**
 * 画符界面检测（M2）：判断一帧画面里有没有 Ingress 的 **11 节点符阵**。
 *
 * <p>用途：进游戏后**自动开始采集**——玩家不用再手点「开始连续采集」。检测到符阵就开录，
 * 符阵消失一段时间就停。</p>
 *
 * <h3>为什么用 11 个点而不是 OCR 文字</h3>
 * 画符界面的文字（`INCOMING GLYPH SEQUENCE` / `命令频道正在打开…`）只在**开局**出现，
 * 真正画符时屏幕上没有文字；而 11 个节点是整个过程都在的**几何特征**。
 * 另外这里只做像素统计，不做 OCR，单帧只要几毫秒，可以每帧都跑。
 *
 * <h3>算法</h3>
 * <ol>
 *   <li>按步长降采样到 ≤200 px 宽（够用且快）；</li>
 *   <li>亮度阈值二值化（符阵的点是亮色，背景是深色）；</li>
 *   <li>连通域取块，按面积与长宽比过滤掉文字行/图标（细长块一律丢掉）；</li>
 *   <li>按 y 聚成「行」，要求刚好出现 {@code 1,2,2,1,2,2,1} 这 7 行（共 11 点）；</li>
 *   <li>用行的位置拟合出符阵的包围盒，再把 {@link GlyphGrid#POS} 的 11 个位置映射上去逐点核对；
 *       命中 ≥10 点且包围盒接近正方 → 判定为画符界面。</li>
 * </ol>
 *
 * <p>本类是**纯 Java**（不依赖 Android），所以能拿真实截图在 PC 上跑回归
 * （见 {@code tools/GlyphDetectCheck.java}）。</p>
 */
public final class GlyphDetector {

    /** 检测结果。 */
    public static final class Result {
        public boolean found;
        /** 过滤后剩下的候选块数量。 */
        public int blobs;
        /** 与格点匹配上的圆点数量（满分 11）。 */
        public int matched;
        /** 命中率 0..1。 */
        public double score;
        public String detail = "";
        /** 本次成功拟合出的符阵几何（供后续帧复用）。 */
        public Layout layout;

        @Override
        public String toString() {
            return (found ? "FOUND" : "no") + " blobs=" + blobs + " matched=" + matched
                    + " score=" + String.format(java.util.Locale.US, "%.2f", score)
                    + (detail.isEmpty() ? "" : " (" + detail + ")");
        }
    }

    /**
     * 符阵在画面上的几何（归一化到检测采样图的像素）。
     *
     * <p><b>为什么要记住它</b>：画符时笔画连的是**节点中心**，路径上的圆环会被线填满、
     * 与线粘成一块，靠连通域找点必然崩。但符阵的位置在一次 hack 内是固定的，
     * 所以在「未落笔」的干净帧上量一次几何，之后每帧只在 11 个已知位置查亮点即可——
     * 笔画填不填中心都不影响判定。</p>
     */
    public static final class Layout {
        public final double cx;
        public final double cy;
        public final double sizeX;
        public final double sizeY;
        /** 该几何所属的采样图尺寸（不同尺寸不能复用）。 */
        public final int w;
        public final int h;

        public Layout(double cx, double cy, double sizeX, double sizeY, int w, int h) {
            this.cx = cx;
            this.cy = cy;
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.w = w;
            this.h = h;
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.US,
                    "layout(cx=%.1f cy=%.1f sizeX=%.1f sizeY=%.1f %dx%d)",
                    cx, cy, sizeX, sizeY, w, h);
        }
    }

    /**
     * 降采样目标宽度。
     *
     * <p>**必须固定**：符阵的圆点外径约 40 px（1264 宽屏），降到 1/4（≈316 宽）时点是 10 px、
     * 环宽 2–3 px，连通域还能稳定分出来；再降一档到 1/6 就碎成噪声。
     * 早前用「最大宽度 200 + 整除步长」，设备路径（先 1/4 采样）与离线路径（直接原图）
     * 得到的总倍率不同（4× vs 6×），同一帧一个判 FOUND 一个判 no —— 现在统一成 316。</p>
     */
    private static final int TARGET_WIDTH = 316;

    /** 符阵区域允许的平均亮度上限：符阵界面是纯黑底（实测 <20），App 白底远高于此。 */
    private static final double DARK_SCREEN_MEAN = 60.0;

    /** 检测采样图的宽度（{@link GlyphStrokeReader} 需要按同一口径换算坐标）。 */
    public static int targetWidth() {
        return TARGET_WIDTH;
    }
    /** 亮点阈值（0..255）。 */
    private static final int BRIGHT = 170;
    /** 行内点的最小/最大像素面积（降采样后）。 */
    private static final int MIN_AREA = 4;
    private static final int MAX_AREA = 400;
    /** 长宽比上限：超过就是文字行/条形，不是圆点。 */
    private static final double MAX_ASPECT = 2.2;
    /** 期望的 7 行点数分布（从上到下）。 */
    private static final int[] LEVEL_COUNTS = {1, 2, 2, 1, 2, 2, 1};

    private GlyphDetector() {
    }

    /** 检测一帧。{@code argb} 为 ARGB_8888 像素。 */
    public static Result detect(int[] argb, int width, int height) {
        return detect(argb, width, height, null);
    }

    /**
     * 检测一帧；若已知这局的符阵几何（{@link Layout}），优先用「按位置查亮点」的快速路径。
     *
     * <p>落笔状态下笔画会把节点中心填满、与线粘成大块，连通域法必然漏判；
     * 但只要位置固定，直接查 11 个点是稳的。位置对不上时自动落回完整检测。</p>
     */
    public static Result detect(int[] argb, int width, int height, Layout known) {
        Result r = new Result();
        if (argb == null || width < 40 || height < 40 || argb.length < width * height) {
            r.detail = "输入不合法";
            return r;
        }
        // 步长用四舍五入而不是整除：1264/316≈4，整除会得到 3，倍率对不上
        int stride = Math.max(1, Math.round(width / (float) TARGET_WIDTH));
        int w = width / stride;
        int h = height / stride;
        if (w < 40 || h < 40) {
            r.detail = "图太小";
            return r;
        }

        // 快速路径：已知这局的符阵几何 → 只查 11 个位置（落笔状态也能判）
        if (known != null && known.w == w && known.h == h) {
            Result fast = verifyAtLayout(argb, width, height, stride, w, h, known);
            if (fast.found) {
                return fast;
            }
            // 位置对不上（换了界面/缩放变了）→ 落回完整检测
        }

        // 1) 降采样 + 二值化
        boolean[] mask = new boolean[w * h];
        int brightCount = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = argb[(y * stride) * width + (x * stride)];
                int r8 = (p >> 16) & 0xFF;
                int g8 = (p >> 8) & 0xFF;
                int b8 = p & 0xFF;
                int lum = (r8 * 299 + g8 * 587 + b8 * 114) / 1000;
                if (lum >= BRIGHT) {
                    mask[y * w + x] = true;
                    brightCount++;
                }
            }
        }
        // 亮像素占比过高（整屏白）或过低（全黑）都不是符阵
        double ratio = (double) brightCount / (w * h);
        if (ratio < 0.0002 || ratio > 0.35) {
            r.detail = String.format(java.util.Locale.US, "亮像素占比异常 %.3f", ratio);
            return r;
        }

        // 说明：曾试过用形态学开运算去掉「画符连线」，但降采样后圆点只有 3 px，
        // 3×3 腐蚀会把点一起吃掉（实测干净符阵从 11 块掉到 9 块）。所以不用开运算，
        // 代价是「正在画的那一笔把点粘住」时可能漏判 —— 记为已知限制，等真机画符帧再调。

        // 2) 连通域
        List<double[]> dots = new ArrayList<>(); // {cx, cy}
        boolean[] seen = new boolean[w * h];
        int[] stack = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            if (!mask[i] || seen[i]) {
                continue;
            }
            int sp = 0;
            stack[sp++] = i;
            seen[i] = true;
            int area = 0;
            int minX = w;
            int maxX = -1;
            int minY = h;
            int maxY = -1;
            long sumX = 0;
            long sumY = 0;
            while (sp > 0) {
                int idx = stack[--sp];
                int cx = idx % w;
                int cy = idx / w;
                area++;
                sumX += cx;
                sumY += cy;
                minX = Math.min(minX, cx);
                maxX = Math.max(maxX, cx);
                minY = Math.min(minY, cy);
                maxY = Math.max(maxY, cy);
                int[][] nb = {{cx - 1, cy}, {cx + 1, cy}, {cx, cy - 1}, {cx, cy + 1}};
                for (int[] n : nb) {
                    if (n[0] < 0 || n[0] >= w || n[1] < 0 || n[1] >= h) {
                        continue;
                    }
                    int ni = n[1] * w + n[0];
                    if (mask[ni] && !seen[ni]) {
                        seen[ni] = true;
                        stack[sp++] = ni;
                    }
                }
            }
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (area < MIN_AREA || area > MAX_AREA) {
                continue;
            }
            double aspect = (double) Math.max(bw, bh) / Math.max(1, Math.min(bw, bh));
            if (aspect > MAX_ASPECT) {
                continue;
            }
            dots.add(new double[]{(double) sumX / area, (double) sumY / area});
        }
        r.blobs = dots.size();
        if (dots.size() < 8) {
            r.detail = "候选圆点不足";
            return r;
        }

        // 3) 按 y 聚行
        dots.sort((a, b) -> Double.compare(a[1], b[1]));
        List<List<double[]>> rows = new ArrayList<>();
        List<double[]> cur = new ArrayList<>();
        double lastY = -1;
        double gap = Math.max(2.0, h * 0.02);
        for (double[] d : dots) {
            if (lastY >= 0 && d[1] - lastY > gap) {
                rows.add(cur);
                cur = new ArrayList<>();
            }
            cur.add(d);
            lastY = d[1];
        }
        rows.add(cur);

        // 4) 找出连续的 7 行，点数分布符合 1,2,2,1,2,2,1
        for (int start = 0; start + LEVEL_COUNTS.length <= rows.size(); start++) {
            boolean ok = true;
            for (int k = 0; k < LEVEL_COUNTS.length; k++) {
                if (rows.get(start + k).size() != LEVEL_COUNTS[k]) {
                    ok = false;
                    break;
                }
            }
            if (!ok) {
                continue;
            }
            Result fit = fitLattice(rows, start, r, w, h);
            if (fit != null && fit.found && fit.layout != null) {
                // 同样要求背景够暗：亮底界面即使行分布巧合对上，也不是画符界面
                double fitMean = meanLumInBox(argb, width, stride, w, h,
                        fit.layout.cx - fit.layout.sizeX * 0.6,
                        fit.layout.cy - fit.layout.sizeY * 0.12,
                        fit.layout.cx + fit.layout.sizeX * 0.6,
                        fit.layout.cy + fit.layout.sizeY * 1.06);
                if (fitMean > DARK_SCREEN_MEAN) {
                    fit.found = false;
                    fit.detail = fit.detail + String.format(java.util.Locale.US,
                            " 背景不够暗(%.0f)", fitMean);
                }
            }
            if (fit != null) {
                return fit;
            }
        }
        r.detail = "7 行分布不匹配（行数 " + rows.size() + "）";
        return r;
    }

    /** 3×3（4 邻域）腐蚀：去掉细线，保留粗点。 */
    private static boolean[] erode(boolean[] mask, int w, int h) {
        boolean[] out = new boolean[mask.length];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                out[i] = mask[i] && mask[i - 1] && mask[i + 1]
                        && mask[i - w] && mask[i + w];
            }
        }
        return out;
    }

    /** 3×3 膨胀：把腐蚀后的点恢复回原大小。 */
    private static boolean[] dilate(boolean[] mask, int w, int h) {
        boolean[] out = new boolean[mask.length];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                if (mask[i] || mask[i - 1] || mask[i + 1] || mask[i - w] || mask[i + w]) {
                    out[i] = true;
                }
            }
        }
        return out;
    }


    /** 采样区域（采样图坐标）的平均亮度。 */
    private static double meanLumInBox(int[] argb, int width, int stride, int w, int h,
                                       double x1, double y1, double x2, double y2) {
        int xa = Math.max(0, (int) Math.floor(x1));
        int xb = Math.min(w - 1, (int) Math.ceil(x2));
        int ya = Math.max(0, (int) Math.floor(y1));
        int yb = Math.min(h - 1, (int) Math.ceil(y2));
        long sum = 0;
        int n = 0;
        for (int y = ya; y <= yb; y += 2) {
            for (int x = xa; x <= xb; x += 2) {
                int p = argb[(y * stride) * width + (x * stride)];
                int r8 = (p >> 16) & 0xFF;
                int g8 = (p >> 8) & 0xFF;
                int b8 = p & 0xFF;
                sum += (r8 * 299 + g8 * 587 + b8 * 114) / 1000;
                n++;
            }
        }
        return n == 0 ? 255 : (double) sum / n;
    }
    /** 已知几何时：逐点在窗口内找亮点（笔画填满中心也没关系，亮了就算）。 */    private static Result verifyAtLayout(int[] argb, int width, int height, int stride,
                                         int w, int h, Layout known) {
        Result r = new Result();
        r.layout = known;
        // 先看背景：符阵界面是**纯黑**的。App 自己的白色界面在 11 个位置上都有亮点，
        // 只查亮点会把「正在看 App」误判成「正在画符」（实测真机 auto-record 被误触发）。
        double mean = meanLumInBox(argb, width, stride, w, h,
                known.cx - known.sizeX * 0.6, known.cy - known.sizeY * 0.12,
                known.cx + known.sizeX * 0.6, known.cy + known.sizeY * 1.06);
        if (mean > DARK_SCREEN_MEAN) {
            r.detail = String.format(java.util.Locale.US,
                    "背景不够暗（平均亮度 %.0f），不是画符界面", mean);
            return r;
        }
        int matched = 0;
        // 窗口必须**很紧**：实测落笔帧里路径节点被填成实心白点、未经过的是空心环，
        // 两者在 ±4 px 内都有亮像素；放宽到 ±11 px 就变成「附近有亮就算」，
        // 面板/文字帧会被误判（实测 4 张负样本全中）。
        double radius = Math.max(3.0, Math.max(known.sizeX, known.sizeY) * 0.015);
        for (int node = 0; node < GlyphGrid.NODE_COUNT; node++) {
            double ex = known.cx + (GlyphGrid.POS[node][0] - 0.5) * known.sizeX;
            double ey = known.cy + GlyphGrid.POS[node][1] * known.sizeY;
            if (brightNear(argb, width, stride, w, h, ex, ey, radius)) {
                matched++;
            }
        }
        r.matched = matched;
        r.score = matched / (double) GlyphGrid.NODE_COUNT;
        r.found = matched >= 10;
        r.detail = "已知几何核对 matched=" + matched;
        return r;
    }

    private static boolean brightNear(int[] argb, int width, int stride, int w, int h,                                      double sx, double sy, double radius) {
        int x0 = (int) Math.round(sx);
        int y0 = (int) Math.round(sy);
        int rr = (int) Math.ceil(radius);
        for (int dy = -rr; dy <= rr; dy++) {
            for (int dx = -rr; dx <= rr; dx++) {
                int x = x0 + dx;
                int y = y0 + dy;
                if (x < 0 || y < 0 || x >= w || y >= h) {
                    continue;
                }
                int p = argb[(y * stride) * width + (x * stride)];
                int r8 = (p >> 16) & 0xFF;
                int g8 = (p >> 8) & 0xFF;
                int b8 = p & 0xFF;
                int lum = (r8 * 299 + g8 * 587 + b8 * 114) / 1000;
                if (lum >= 150) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 用这 7 行拟合包围盒，再逐点核对 11 个格点。 */
    private static Result fitLattice(List<List<double[]>> rows, int start, Result base, int w, int h) {
        double[] rowY = new double[7];
        for (int k = 0; k < 7; k++) {
            double sum = 0;
            for (double[] d : rows.get(start + k)) {
                sum += d[1];
            }
            rowY[k] = sum / rows.get(start + k).size();
        }
        // 顶点与底点确定纵向比例
        double top = rowY[0];
        double bottom = rowY[6];
        double sizeY = bottom - top;
        if (sizeY <= 4) {
            return null;
        }
        // **横向必须单独量**：真实符阵不是正方形。实测 1264×2780 上
        // 竖直 284 px、水平只有 237 px（宽高比 0.834）。早前把横向也按 284 算，
        // 上下两排 4 个外圈点各偏 23 px，只命中 7/11 —— 这就是漏判的真因。
        double minX = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        for (int k = 0; k < 7; k++) {
            for (double[] d : rows.get(start + k)) {
                minX = Math.min(minX, d[0]);
                maxX = Math.max(maxX, d[0]);
            }
        }
        double sizeX = maxX - minX;
        if (sizeX <= 4) {
            return null;
        }
        double centerX = (minX + maxX) / 2.0;

        Result r = new Result();
        r.blobs = base.blobs;
        int matched = 0;
        double tol = Math.max(2.5, Math.max(sizeX, sizeY) * 0.08);
        for (int node = 0; node < GlyphGrid.NODE_COUNT; node++) {
            double px = GlyphGrid.POS[node][0];
            double py = GlyphGrid.POS[node][1];
            double ex = centerX + (px - 0.5) * sizeX;
            double ey = top + py * sizeY;
            if (hasDotNear(rows, start, ex, ey, tol)) {
                matched++;
            }
        }
        r.matched = matched;
        r.score = matched / (double) GlyphGrid.NODE_COUNT;
        r.found = matched >= 10;
        r.detail = String.format(java.util.Locale.US,
                "拟合 sizeX=%.1f sizeY=%.1f tol=%.1f", sizeX, sizeY, tol);
        if (r.found) {
            // 记住几何：后续落笔帧走「按位置查亮点」的快速路径
            r.layout = new Layout(centerX, top, sizeX, sizeY, w, h);
        }
        return r;
    }

    private static boolean hasDotNear(List<List<double[]>> rows, int start, double x, double y, double tol) {
        for (int k = 0; k < 7; k++) {
            for (double[] d : rows.get(start + k)) {
                if (Math.abs(d[0] - x) <= tol && Math.abs(d[1] - y) <= tol) {
                    return true;
                }
            }
        }
        return false;
    }
}
