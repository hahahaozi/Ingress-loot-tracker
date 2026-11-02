package io.loottracker.ingress;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 画符用的 **11 节点格点几何**（M2-E）。
 *
 * <p>数据来源：参考工程 {@code NodeArray.swift} 里**实测**出的坐标——它是对一张真实
 * 603×1311 的「Incoming glyph sequence」截图做阈值分割、取每个节点环的质心、再在
 * 阵列包围盒内归一化得到的，不是凭记忆画的。格点恰好落在
 * {@code x ∈ {0, ¼, ½, ¾, 1}}、{@code y ∈ {0, 0.25, 0.375, 0.5, 0.625, 0.75, 1}} 上。</p>
 *
 * <p><b>这是几何事实，不是题库</b>：坐标来自游戏 UI 的实测，可以随代码分发；
 * 而「哪个名字对应哪条线」属于第三方数据，参考工程自己都以「运行时输入」处理
 * （见 {@code GlyphTable.swift} 开头注释），我们也一样——题库由使用者提供的 CSV 载入。</p>
 *
 * <p>节点编号按「从上到下、从左到右」的阅读顺序，用十六进制字符 {@code 0}–{@code 9}、
 * {@code a} 表示（与公开数据集的编码一致）。</p>
 */
public final class GlyphGrid {

    /** 节点数量。 */
    public static final int NODE_COUNT = 11;

    /** 归一化坐标（原点在阵列包围盒左上，y 向下），下标即节点编号。 */
    public static final double[][] POS = {
            {0.50, 0.000},   // 0 顶点
            {0.00, 0.250},   // 1 左上外
            {1.00, 0.250},   // 2 右上外
            {0.25, 0.375},   // 3 左上内
            {0.75, 0.375},   // 4 右上内
            {0.50, 0.500},   // 5 中心
            {0.25, 0.625},   // 6 左下内
            {0.75, 0.625},   // 7 右下内
            {0.00, 0.750},   // 8 左下外
            {1.00, 0.750},   // 9 右下外
            {0.50, 1.000},   // a 底点
    };

    /** 判定「点落在线上」的容差（归一化单位）。 */
    private static final double ON_SEGMENT_EPS = 0.02;

    private GlyphGrid() {
    }

    /** 节点编号 → 十六进制字符。 */
    public static char charOf(int node) {
        return Character.forDigit(node, 16);
    }

    /** 字符 → 节点编号；非法返回 -1。 */
    public static int nodeOf(char c) {
        int v = Character.digit(c, 16);
        return (v >= 0 && v < NODE_COUNT) ? v : -1;
    }

    /** 把 {@code "038"} 这类编码解析成节点序列；任一字符非法返回 null。 */
    public static int[] parseShape(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return null;
        }
        int[] out = new int[encoded.length()];
        for (int i = 0; i < encoded.length(); i++) {
            int n = nodeOf(encoded.charAt(i));
            if (n < 0) {
                return null;
            }
            out[i] = n;
        }
        return out;
    }

    /** 节点序列 → 编码串。 */
    public static String encode(int[] nodes) {
        StringBuilder sb = new StringBuilder(nodes.length);
        for (int n : nodes) {
            sb.append(charOf(n));
        }
        return sb.toString();
    }

    /**
     * 有向相邻对（"a-b" 顺序敏感）——只用于展示「怎么画的」。
     */
    public static List<String> directedEdges(int[] nodes) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i + 1 < nodes.length; i++) {
            out.add(nodes[i] + "-" + nodes[i + 1]);
        }
        return out;
    }

    /**
     * 无向边集合（识别用的键）。
     *
     * <p>为什么用无向：笔画方向是提取里最不可靠的部分；参考工程指出
     * **词表里没有两个画符共享同一无向边集**，所以边集本身就是完整键。</p>
     */
    public static Set<String> undirectedEdges(int[] nodes) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i + 1 < nodes.length; i++) {
            out.add(edge(nodes[i], nodes[i + 1]));
        }
        return out;
    }

    private static String edge(int a, int b) {
        int lo = Math.min(a, b);
        int hi = Math.max(a, b);
        return lo + "-" + hi;
    }

    /**
     * 把「跨过中间节点的长边」拆成相邻边。
     *
     * <p>为什么必须拆：画一条从节点 0 到 9 的长线，和「0→2→9」两段在像素上可以完全一样；
     * 不拆的话同一个图形会产生两种键，识别就会漏。</p>
     */
    public static Set<String> normalize(Set<String> edges) {
        Set<String> out = new LinkedHashSet<>();
        for (String e : edges) {
            String[] parts = e.split("-");
            if (parts.length != 2) {
                continue;
            }
            int a;
            int b;
            try {
                a = Integer.parseInt(parts[0]);
                b = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ex) {
                continue;
            }
            if (a == b) {
                continue;
            }
            List<Integer> chain = chainThrough(a, b);
            for (int i = 0; i + 1 < chain.size(); i++) {
                out.add(edge(chain.get(i), chain.get(i + 1)));
            }
        }
        return out;
    }

    /** 从 a 到 b 之间经过的节点（含两端），按参数排序。 */
    private static List<Integer> chainThrough(int a, int b) {
        final double[] pa = POS[a];
        final double[] pb = POS[b];
        List<int[]> withT = new ArrayList<>(); // {node, t*1000}
        for (int n = 0; n < NODE_COUNT; n++) {
            if (n != a && n != b) {
                double t = paramOnSegment(pa, pb, POS[n]);
                if (t <= 0.001 || t >= 0.999) {
                    continue;
                }
                if (distanceToSegment(pa, pb, POS[n]) > ON_SEGMENT_EPS) {
                    continue;
                }
                withT.add(new int[]{n, (int) Math.round(t * 1000)});
            }
        }
        withT.sort((x, y) -> Integer.compare(x[1], y[1]));
        List<Integer> chain = new ArrayList<>();
        chain.add(a);
        for (int[] x : withT) {
            chain.add(x[0]);
        }
        chain.add(b);
        return chain;
    }

    private static double paramOnSegment(double[] pa, double[] pb, double[] p) {
        double dx = pb[0] - pa[0];
        double dy = pb[1] - pa[1];
        double len2 = dx * dx + dy * dy;
        if (len2 <= 1e-12) {
            return -1;
        }
        return ((p[0] - pa[0]) * dx + (p[1] - pa[1]) * dy) / len2;
    }

    private static double distanceToSegment(double[] pa, double[] pb, double[] p) {
        double t = paramOnSegment(pa, pb, p);
        t = Math.max(0, Math.min(1, t));
        double x = pa[0] + t * (pb[0] - pa[0]);
        double y = pa[1] + t * (pb[1] - pa[1]);
        return Math.hypot(p[0] - x, p[1] - y);
    }

    /** 边集合 → 稳定可比较的字符串键（排序后用 {@code ;} 连接）。 */
    public static String keyOf(Set<String> edges) {
        List<String> sorted = new ArrayList<>(edges);
        Collections.sort(sorted);
        return String.join(";", sorted);
    }

    /**
     * 找到离归一化坐标最近、且在 {@code maxDist} 以内的节点。
     *
     * @return 节点编号；太远返回 -1
     */
    public static int nearestNode(double x, double y, double maxDist) {
        int best = -1;
        double bestD = Double.MAX_VALUE;
        for (int n = 0; n < NODE_COUNT; n++) {
            double d = Math.hypot(POS[n][0] - x, POS[n][1] - y);
            if (d < bestD) {
                bestD = d;
                best = n;
            }
        }
        return bestD <= maxDist ? best : -1;
    }
}
