package io.loottracker.ingress;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 画符题库（M2-E）：{@code name,shape} 两列的 CSV，运行时由使用者提供。
 *
 * <h3>为什么题库不随 App 分发</h3>
 * 「哪个名字对应哪条线」是第三方整理的公开数据集，**参考工程自己都没有把它编进源码**
 * （{@code GlyphTable.swift} 开头的注释：{@code The table is supplied at run time rather than
 * compiled in: the reference data set carries no licence, so it is treated as an input, not as
 * source.}）。所以 Android 端同样只提供**解析/绘制/识别机制**，题库放
 * {@code Android/data/<pkg>/files/glyph-table.csv}，由使用者自行准备。
 *
 * <h3>编码格式</h3>
 * <pre>
 * name,shape
 * DESTINY,038
 * ...
 * </pre>
 * {@code shape} 是节点编号的**有向行走顺序**，节点用十六进制字符 {@code 0}–{@code 9}、{@code a}
 * 表示（共 11 个节点，几何见 {@link GlyphGrid}）。表头可有可无，但只能在第一行。
 *
 * <h3>解析策略：严格</h3>
 * 与参考工程一致——列数不对、名字为空、形状字符非法、名字重复，**一律报错**而不是跳过。
 * 理由：被悄悄丢掉的画符会变成「识别失败」，看起来像视觉 bug，实际是数据问题。
 */
public final class GlyphTable {

    /** 解析失败。 */
    public static final class ParseException extends Exception {
        public ParseException(String message) {
            super(message);
        }
    }

    private final Map<String, Set<String>> edgesByName;
    private final Map<String, String> nameByKey;
    private final Map<String, String> shapeByName;

    private GlyphTable(Map<String, Set<String>> edgesByName, Map<String, String> shapeByName) {
        this.edgesByName = edgesByName;
        this.shapeByName = shapeByName;
        this.nameByKey = new LinkedHashMap<>();
        // 不同名字可能共享同一组边（镜像/别名）；保留字典序最小的，保证查找稳定
        List<String> names = new ArrayList<>(edgesByName.keySet());
        Collections.sort(names);
        for (String n : names) {
            String key = GlyphGrid.keyOf(edgesByName.get(n));
            nameByKey.putIfAbsent(key, n);
        }
    }

    /** 空表（还没有题库文件时用，所有查询返回 null / 空）。 */
    public static GlyphTable empty() {
        return new GlyphTable(new LinkedHashMap<>(), new LinkedHashMap<>());
    }

    /**
     * 解析 CSV。
     *
     * @throws ParseException 格式不合法（错误信息里带行号）
     */
    public static GlyphTable parse(String csv) throws ParseException {
        Map<String, Set<String>> edges = new LinkedHashMap<>();
        Map<String, String> shapes = new LinkedHashMap<>();
        if (csv == null) {
            throw new ParseException("文件为空");
        }
        String[] lines = csv.split("\\r?\\n", -1);
        int lineNo = 0;
        for (String raw : lines) {
            lineNo++;
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] fields = line.split(",", -1);
            if (lineNo == 1 && fields.length >= 2 && fields[1].trim().startsWith("shape")) {
                continue; // 只允许第一行是表头
            }
            if (fields.length != 2) {
                throw new ParseException("第 " + lineNo + " 行：应为 2 列，实际 " + fields.length + " 列");
            }
            String name = fields[0].trim();
            String shape = fields[1].trim();
            if (name.isEmpty()) {
                throw new ParseException("第 " + lineNo + " 行：名字为空");
            }
            int[] nodes = GlyphGrid.parseShape(shape);
            if (nodes == null) {
                throw new ParseException("第 " + lineNo + " 行：形状 \"" + shape + "\" 含非法节点字符");
            }
            if (edges.containsKey(name)) {
                throw new ParseException("第 " + lineNo + " 行：名字重复 " + name);
            }
            edges.put(name, GlyphGrid.normalize(GlyphGrid.undirectedEdges(nodes)));
            shapes.put(name, shape);
        }
        if (edges.isEmpty()) {
            throw new ParseException("没有任何条目");
        }
        return new GlyphTable(edges, shapes);
    }

    /** 条目数。 */
    public int size() {
        return edgesByName.size();
    }

    /** 全部名字（字典序）。 */
    public List<String> names() {
        List<String> out = new ArrayList<>(edgesByName.keySet());
        Collections.sort(out);
        return out;
    }

    /** 原始编码（用于展示「怎么画的」）。 */
    public String shapeOf(String name) {
        return shapeByName.get(name);
    }

    /** 归一化后的无向边集合。 */
    public Set<String> edgesOf(String name) {
        Set<String> e = edgesByName.get(name);
        return e == null ? Collections.emptySet() : e;
    }

    /**
     * 用笔画识别画符（**方向无关**）。
     *
     * @param drawnEdges 用户画出来的无向边（会先做一次归一化）
     * @return 匹配到的名字；没匹配返回 null
     */
    public String match(Set<String> drawnEdges) {
        if (drawnEdges == null || drawnEdges.isEmpty()) {
            return null;
        }
        return nameByKey.get(GlyphGrid.keyOf(GlyphGrid.normalize(drawnEdges)));
    }

    /** 这个键是否存在（用于诊断「画得对不对」而不是「像不像」）。 */
    public boolean hasKey(Set<String> edges) {
        return nameByKey.containsKey(GlyphGrid.keyOf(GlyphGrid.normalize(edges)));
    }
}
