package io.loottracker.ingress;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 命令频道的 4 个指令词（M3-3）。
 *
 * <p>数据来源：所有者 2026-11-03 给出的「画符助手点位」——命令频道里要画的 4 条短符：</p>
 * <pre>
 *   more    = 6→5→7    提高出 key 的概率   → key_command = requestKey
 *   less    = 3→5→4    肯定没有 key        → key_command = noKey
 *   simple  = 6→7      减慢 glyph 消失速度 → speed_command = simple
 *   complex = 4→3→5→6  加快 glyph 消失速度 → speed_command = complex
 * </pre>
 *
 * <p>节点编号见 {@link GlyphGrid#POS}（0 顶点、3/4 上内、5 中心、6/7 下内、a 底点）。
 * 匹配用「经过的节点集合 + 画过的边集合」，不看笔画方向——玩家可能反着画。</p>
 *
 * <p>注意 {@code less = {3,4,5}} 是 {@code complex = {3,4,5,6}} 的子集，
 * 所以只比节点集合不够，必须比边集合。</p>
 */
public final class CommandVocab {

    /** 4 个指令词 + 未知。 */
    public enum Kind {
        MORE, LESS, SIMPLE, COMPLEX, UNKNOWN
    }

    /** 期望的节点序列（按绘制顺序，仅用于文档与展示）。 */
    private static final int[][] SEQ = {
            {6, 5, 7},     // MORE
            {3, 5, 4},     // LESS
            {6, 7},        // SIMPLE
            {4, 3, 5, 6},  // COMPLEX
    };

    private CommandVocab() {
    }

    /** 词 → 节点序列字符串（如 {@code "657"}），便于日志/调试。 */
    public static String nodesOf(Kind k) {
        int idx = k.ordinal();
        if (idx < 0 || idx >= SEQ.length) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int n : SEQ[idx]) {
            sb.append(GlyphGrid.charOf(n));
        }
        return sb.toString();
    }

    private static Set<Integer> nodeSet(Kind k) {
        Set<Integer> s = new LinkedHashSet<>();
        for (int n : SEQ[k.ordinal()]) {
            s.add(n);
        }
        return s;
    }

    /** 期望的边集合，命名与 {@link GlyphStrokeReader.Result#edges} 一致：{@code 小-大}。 */
    private static Set<String> edgeSet(Kind k) {
        Set<String> s = new LinkedHashSet<>();
        int[] seq = SEQ[k.ordinal()];
        for (int i = 0; i + 1 < seq.length; i++) {
            s.add(edgeName(seq[i], seq[i + 1]));
        }
        return s;
    }

    static String edgeName(int a, int b) {
        return Math.min(a, b) + "-" + Math.max(a, b);
    }

    /**
     * 把「画出来的笔迹」归类到 4 个指令词之一。
     *
     * @param visited 被经过的节点
     * @param edges   被画过的边（{@code a-b}，a&lt;b）
     * @return 匹配度最高且达到阈值的词；否则 {@link Kind#UNKNOWN}
     */
    public static Kind classify(Set<Integer> visited, Set<String> edges) {
        if (visited == null || edges == null || visited.size() < 2) {
            return Kind.UNKNOWN;
        }
        Kind best = Kind.UNKNOWN;
        int bestScore = 0;
        for (Kind k : Kind.values()) {
            if (k == Kind.UNKNOWN) {
                continue;
            }
            Set<Integer> wantNodes = nodeSet(k);
            Set<String> wantEdges = edgeSet(k);
            // 节点必须全被经过（少一个就明显不是这条符）
            if (!visited.containsAll(wantNodes)) {
                continue;
            }
            int hit = 0;
            for (String e : wantEdges) {
                if (edges.contains(e)) {
                    hit++;
                }
            }
            int missing = wantEdges.size() - hit;
            int extra = 0;
            for (String e : edges) {
                if (!wantEdges.contains(e)) {
                    extra++;
                }
            }
            // 少一条边扣 1、多一条边扣 2（宁可判不出，也不要张冠李戴）
            int score = hit - missing - extra * 2;
            // 单边词（simple = 6-7）必须完全命中，否则容易被复杂符的残段骗到
            if (wantEdges.size() == 1 && (hit < 1 || extra > 0)) {
                continue;
            }
            if (score > bestScore) {
                bestScore = score;
                best = k;
            }
        }
        return best;
    }

    /** 钥匙类命令（more / less，互斥）。 */
    public static boolean isKeyClass(Kind k) {
        return k == Kind.MORE || k == Kind.LESS;
    }

    /** 速度类命令（simple / complex，互斥）。 */
    public static boolean isSpeedClass(Kind k) {
        return k == Kind.SIMPLE || k == Kind.COMPLEX;
    }

    /**
     * 这组边是不是「某个已知指令的一部分」（画到一半）。
     *
     * <p>实测 00:18:16 画 COMPLEX 时先出现 {@code [3-4, 3-5]}，再过半秒补上 {@code 5-6}；
     * 中间那一下会被判成 UNKNOWN 并打一条 unresolved 日志。它其实只是还没画完，
     * 不该记成"画了不认识的形状"。</p>
     */
    public static boolean isPartialOfAny(Set<String> edges) {
        if (edges == null || edges.isEmpty()) {
            return false;
        }
        for (Kind k : Kind.values()) {
            if (k == Kind.UNKNOWN) {
                continue;
            }
            Set<String> want = edgeSet(k);
            if (want.containsAll(edges)) {
                return true;
            }
        }
        return false;
    }

    /** 词 → {@code key_command} 列的值（不是钥匙类命令就返回空串）。 */
    public static String keyCommand(Kind k) {
        switch (k) {
            case MORE:
                return "requestKey";
            case LESS:
                return "noKey";
            default:
                return "";
        }
    }

    /** 词 → {@code speed_command} 列的值（不是速度类命令就返回空串）。 */
    public static String speedCommand(Kind k) {
        switch (k) {
            case SIMPLE:
                return "simple";
            case COMPLEX:
                return "complex";
            default:
                return "";
        }
    }

    /** 词的中文说明（日志/HUD 用）。 */
    public static String describe(Kind k) {
        switch (k) {
            case MORE:
                return "more（提高出 key）";
            case LESS:
                return "less（没有 key）";
            case SIMPLE:
                return "simple（glyph 变慢）";
            case COMPLEX:
                return "complex（glyph 变快）";
            default:
                return "未识别";
        }
    }

    /** 供离线校验：拿边的名字列表构造（测试用）。 */
    public static Kind classifyEdges(List<String> edgeNames) {
        Set<String> edges = new LinkedHashSet<>(edgeNames);
        Set<Integer> visited = new LinkedHashSet<>();
        for (String e : edgeNames) {
            int dash = e.indexOf('-');
            if (dash > 0) {
                try {
                    visited.add(Integer.parseInt(e.substring(0, dash)));
                    visited.add(Integer.parseInt(e.substring(dash + 1)));
                } catch (NumberFormatException ignored) {
                    // 忽略坏边
                }
            }
        }
        return classify(visited, edges);
    }
}
