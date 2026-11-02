package io.loottracker.ingress;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 屏幕笔画提取（M2）：从画符界面的整屏截图里，把玩家画的线还原成「节点对集合」。
 *
 * <h3>为什么不用骨架化</h3>
 * 符阵的位置已知（{@link GlyphDetector.Layout}），所以不需要通用的一笔画骨架提取：
 * <ol>
 *   <li>**哪些节点被经过**：落笔后路径上的节点会被填成实心白点，未经过的仍是空心环。
 *       只需检测节点中心是否够亮即可区分（空心环中心是暗的）。</li>
 *   <li>**它们怎么连**：对每一对「被经过」的节点，沿两点连线采样亮度——
 *       画过的边整条都是亮的，没画的边是背景（暗）。因此直接得到边集合。</li>
 * </ol>
 *
 * <p>这一步不需要知道笔画方向，也不需要知道先后顺序：识别用的是**无向边集**
 * （{@link GlyphTable#match}），参考数据集里 142 个画符的边集互不相同（实测 0 冲突）。</p>
 *
 * <h3>长直线的处理</h3>
 * 如果玩家画的是 a→b→c 且三点共线，采样会同时点亮 a-b、b-c 和 a-c 三条。
 * 这没关系：{@link GlyphGrid#normalize} 会把 a-c 拆回 a-b + b-c，键不变。
 */
public final class GlyphStrokeReader {

    /** 判定「节点被经过」的中心亮度阈值。 */
    private static final int FILLED_LUM = 150;
    /** 判定「边上有点亮」的亮度阈值。 */
    private static final int EDGE_LUM = 130;
    /** 一条边被算作「画过」所需的最低点亮比例。 */
    private static final double EDGE_COVERAGE = 0.75;

    /** 提取结果。 */
    public static final class Result {
        /** 被经过的节点（按编号）。 */
        public final Set<Integer> visited = new LinkedHashSet<>();
        /** 提取到的无向边（"a-b"，已排序）。 */
        public final Set<String> edges = new LinkedHashSet<>();
        /** 查表得到的画符名；识别不出为 null。 */
        public String name;
        /** 有多少条边达到了覆盖阈值（用于诊断）。 */
        public int edgeCandidates;
        public String detail = "";

        @Override
        public String toString() {
            return "visited=" + visited.size() + " edges=" + edges.size()
                    + " name=" + (name == null ? "?" : name) + (detail.isEmpty() ? "" : " " + detail);
        }
    }

    private GlyphStrokeReader() {
    }

    /**
     * 从一帧里提取笔画并识别。
     *
     * @param argb   整屏 ARGB 像素
     * @param width  源宽
     * @param height 源高
     * @param layout 该局的符阵几何（{@link GlyphDetector} 给出的采样坐标几何）
     * @param table  题库（可为 null，则只提取不识别）
     */
    public static Result read(int[] argb, int width, int height,
                              GlyphDetector.Layout layout, GlyphTable table) {
        return read(argb, width, height, layout, table, FILLED_LUM, EDGE_LUM, EDGE_COVERAGE);
    }

    /**
     * 带阈值的重载（用于阈值扫描调参）。
     *
     * @param filledLum 判定节点被填实的中心亮度
     * @param edgeLum   判定边上有点亮的亮度
     * @param coverage  一条边算画过所需的最低覆盖比例
     */
    public static Result read(int[] argb, int width, int height,
                              GlyphDetector.Layout layout, GlyphTable table,
                              int filledLum, int edgeLum, double coverage) {
        Result r = new Result();
        if (argb == null || layout == null || width <= 0 || height <= 0) {
            r.detail = "缺参数";
            return r;
        }
        // layout 的坐标是在「检测采样图」里的（宽 = layout.w）；按比例映射回源图
        final double sx = width / (double) layout.w;
        final double sy = height / (double) layout.h;
        final int radius = Math.max(2, (int) Math.round(2 * sx));

        // 1) 哪些节点被经过：中心够亮即为实心
        for (int node = 0; node < GlyphGrid.NODE_COUNT; node++) {
            double ex = layout.cx + (GlyphGrid.POS[node][0] - 0.5) * layout.sizeX;
            double ey = layout.cy + GlyphGrid.POS[node][1] * layout.sizeY;
            if (maxLumNear(argb, width, height, ex * sx, ey * sy, radius) >= filledLum) {
                r.visited.add(node);
            }
        }
        if (r.visited.size() < 2) {
            r.detail = "被经过的节点不足 2 个（可能还没落笔）";
            return r;
        }

        // 2) 哪些边被画过：沿两节点连线采样亮度
        java.util.Map<String, Double> covByPair = new java.util.LinkedHashMap<>();
        Integer[] nodes = r.visited.toArray(new Integer[0]);
        for (int i = 0; i < nodes.length; i++) {
            for (int j = i + 1; j < nodes.length; j++) {
                int a = nodes[i];
                int b = nodes[j];
                double ax = (layout.cx + (GlyphGrid.POS[a][0] - 0.5) * layout.sizeX) * sx;
                double ay = (layout.cy + GlyphGrid.POS[a][1] * layout.sizeY) * sy;
                double bx = (layout.cx + (GlyphGrid.POS[b][0] - 0.5) * layout.sizeX) * sx;
                double by = (layout.cy + GlyphGrid.POS[b][1] * layout.sizeY) * sy;
                double cov = coverage(argb, width, height, ax, ay, bx, by, radius, edgeLum);
                String key = Math.min(a, b) + "-" + Math.max(a, b);
                covByPair.put(key, cov);
                if (cov >= coverage) {
                    r.edges.add(key);
                    r.edgeCandidates++;
                }
            }
        }
        if (r.edges.isEmpty()) {
            r.detail = "没提取到边";
            return r;
        }
        if (table != null) {
            // 先按「无向边集完全一致」查表（最严格）
            r.name = table.match(r.edges);
            if (r.name == null) {
                // 退回「用题库做先验」的容错匹配（允许节点集合有 ±1~2 的误差）
                r.name = matchTolerant(table, r.visited, covByPair);
                if (r.name != null) {
                    r.detail = "按覆盖度容错匹配";
                }
            }
        }
        return r;
    }

    /**
     * 用题库做先验的**容错**匹配。
     *
     * <p>实测笔画提取的误差就两类：**漏一条边**（辉光局部变暗）、**多出节点/边**
     * （笔画从别的节点旁边掠过，那段连线也亮）。此时「边集完全一致」必然对不上，
     * 所以这里给每个候选打分：它要求的边平均有多亮，再按多出/缺少的节点数扣分。</p>
     *
     * <p>阈值 0.8 是有意偏严的：画到一半的笔画对真画符的覆盖率只有 0.4~0.6，
     * 会被挡掉，避免把中间帧误认成「更短的另一个画符」。</p>
     */
    private static String matchTolerant(GlyphTable table, Set<Integer> visited,
                                        java.util.Map<String, Double> covByPair) {
        String best = null;
        double bestScore = -1;
        for (String name : table.names()) {
            Set<String> want = GlyphGrid.normalize(table.edgesOf(name));
            if (want.isEmpty()) {
                continue;
            }
            Set<Integer> nodeSet = new java.util.LinkedHashSet<>();
            for (String e : want) {
                String[] parts = e.split("-");
                if (parts.length != 2) {
                    continue;
                }
                try {
                    nodeSet.add(Integer.parseInt(parts[0]));
                    nodeSet.add(Integer.parseInt(parts[1]));
                } catch (NumberFormatException ignored) {
                    // 跳过异常边
                }
            }
            double sum = 0;
            for (String e : want) {
                Double c = covByPair.get(e);
                sum += c == null ? 0.0 : c;
            }
            double meanCov = sum / want.size();
            if (meanCov < 0.5) {
                continue;
            }
            int extra = 0;
            for (Integer v : visited) {
                if (!nodeSet.contains(v)) {
                    extra++;
                }
            }
            int missing = 0;
            for (Integer v : nodeSet) {
                if (!visited.contains(v)) {
                    missing++;
                }
            }
            double score = meanCov - 0.12 * extra - 0.12 * missing;
            if (score > bestScore) {
                bestScore = score;
                best = name;
            }
        }
        return bestScore >= 0.8 ? best : null;
    }

    /**
     * 检测顶部「序列槽位」里被高亮的那一格。
     *
     * <p>画符过程中游戏把**当前进行到的那一格**点亮成金色，其余是白色描边。
     * 用它切分笔画比按时间或按节点集合可靠，而且直接给出顺序。</p>
     *
     * <p>扫描带取 y ∈ [0.115, 0.175]：再往上会扫到「正在接收符文序列…」这行白字，
     * 把白色包围盒撑大、槽位算偏（实测白字使 bbox 从 248–1016 扩到 146–1116）。</p>
     *
     * @return 0..3 的槽位；没检测到金色返回 -1
     */
    public static int detectSlot(int[] argb, int width, int height) {
        if (argb == null || width <= 0 || height <= 0) {
            return -1;
        }
        int y0 = (int) (height * 0.115);
        int y1 = (int) (height * 0.175);
        long goldSumX = 0;
        int goldCount = 0;
        int whiteMinX = Integer.MAX_VALUE;
        int whiteMaxX = -1;
        int goldMinX = Integer.MAX_VALUE;
        int goldMaxX = -1;
        for (int y = y0; y < y1; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int p = argb[row + x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                int lum = (r * 299 + g * 587 + b * 114) / 1000;
                if (lum < 90) {
                    continue;
                }
                if (Math.abs(r - g) < 40 && Math.abs(g - b) < 40 && lum >= 150) {
                    whiteMinX = Math.min(whiteMinX, x);
                    whiteMaxX = Math.max(whiteMaxX, x);
                }
                if (r > 150 && g > 100 && b < 120 && r - b > 60) {
                    goldSumX += x;
                    goldCount++;
                    goldMinX = Math.min(goldMinX, x);
                    goldMaxX = Math.max(goldMaxX, x);
                }
            }
        }
        if (goldCount < 40 || goldMaxX < 0) {
            return -1;
        }
        // 关键：高亮那一格会从白色变成金色，白色包围盒因此缩水 ——
        // 必须用「白 ∪ 金」的联合包围盒来定位四个格子的整体范围
        // （实测 103333_604：白只剩 247–814、金在 849–1019，单用白会把 slot 算成 4）。
        int minX = Math.min(whiteMaxX < 0 ? goldMinX : whiteMinX, goldMinX);
        int maxX = Math.max(whiteMaxX < 0 ? goldMaxX : whiteMaxX, goldMaxX);
        double span = maxX - minX;
        if (span <= 0) {
            return -1;
        }
        double cx = (double) goldSumX / goldCount;
        int slot = (int) Math.floor(4 * (cx - minX) / span);
        return Math.max(0, Math.min(3, slot));
    }

    /** 沿线段（去掉两端节点圈内的部分）统计「亮点」比例。 */
    private static double coverage(int[] argb, int width, int height,
                                   double x1, double y1, double x2, double y2, int radius, int edgeLum) {
        int samples = 24;
        int lit = 0;
        int total = 0;
        for (int i = 1; i < samples; i++) {
            double t = 0.15 + (0.70 * i) / (samples - 1.0); // 两端各留 15%
            double x = x1 + (x2 - x1) * t;
            double y = y1 + (y2 - y1) * t;
            total++;
            if (maxLumNear(argb, width, height, x, y, radius) >= edgeLum) {
                lit++;
            }
        }
        return total == 0 ? 0 : (double) lit / total;
    }

    /** 在源图坐标 (cx,cy) 附近取最大亮度。 */
    private static int maxLumNear(int[] argb, int width, int height,
                                  double cx, double cy, int radius) {
        int x0 = (int) Math.round(cx);
        int y0 = (int) Math.round(cy);
        int best = 0;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int x = x0 + dx;
                int y = y0 + dy;
                if (x < 0 || y < 0 || x >= width || y >= height) {
                    continue;
                }
                int p = argb[y * width + x];
                int r8 = (p >> 16) & 0xFF;
                int g8 = (p >> 8) & 0xFF;
                int b8 = p & 0xFF;
                int lum = (r8 * 299 + g8 * 587 + b8 * 114) / 1000;
                if (lum > best) {
                    best = lum;
                }
            }
        }
        return best;
    }
}
