import io.loottracker.ingress.GlyphGrid;
import io.loottracker.ingress.GlyphTable;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 画符识别准确性校验（M2）：用参考数据集（形状表 + 序列表）检验我们的识别机制。
 *
 * <p>数据来源：{@code chibatching/glyph-predictor-data}（钉住 revision、SHA-256 已核对），
 * 只在本地验证用，**不入库**（见 {@code _ref/.../PROVENANCE.md}）。</p>
 *
 * <p>检查项：</p>
 * <ol>
 *   <li>形状表能否被 {@link GlyphTable} 严格解析；</li>
 *   <li>**自识别**：每个画符的行走 → 无向边集 → 反查名字，必须认回自己；</li>
 *   <li>**反向识别**：笔画反着画也要认回同一个名字（方向无关）；</li>
 *   <li>**长边归一**：把相邻点之间的"跨点直连"喂进去也要认对；</li>
 *   <li>**序列完整性**：序列表里出现的每个画符名都必须在形状表里存在；</li>
 *   <li>**键冲突**：不同画符是否共享同一无向边集（参考工程称没有，这里实测）。</li>
 * </ol>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphTable.java \
 *   tools/GlyphAccuracy.java
 * java -cp build/tools GlyphAccuracy captures/glyph-data
 * </pre>
 */
public final class GlyphAccuracy {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "captures/glyph-data";
        File lineFile = new File(dir, "glyph_line.csv");
        File seqFile = new File(dir, "glyph.csv");
        if (!lineFile.isFile()) {
            System.out.println("缺少形状表：" + lineFile.getAbsolutePath());
            return;
        }
        String lineCsv = new String(Files.readAllBytes(lineFile.toPath()), StandardCharsets.UTF_8);
        GlyphTable table;
        try {
            table = GlyphTable.parse(lineCsv);
        } catch (GlyphTable.ParseException e) {
            check("形状表解析", false, e.getMessage());
            System.exit(1);
            return;
        }
        check("形状表解析", true, table.size() + " 个画符");

        // ---- 1) 自识别 ----
        int selfOk = 0;
        List<String> selfBad = new ArrayList<>();
        for (String name : table.names()) {
            int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
            Set<String> edges = GlyphGrid.undirectedEdges(nodes);
            String hit = table.match(edges);
            if (name.equals(hit)) {
                selfOk++;
            } else {
                selfBad.add(name + "→" + hit);
            }
        }
        check("自识别正确率 100%", selfOk == table.size(),
                selfOk + "/" + table.size() + (selfBad.isEmpty() ? "" : " 失败:" + selfBad));

        // ---- 2) 反向识别 ----
        int revOk = 0;
        List<String> revBad = new ArrayList<>();
        for (String name : table.names()) {
            int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
            int[] rev = new int[nodes.length];
            for (int i = 0; i < nodes.length; i++) {
                rev[i] = nodes[nodes.length - 1 - i];
            }
            String hit = table.match(GlyphGrid.undirectedEdges(rev));
            if (name.equals(hit)) {
                revOk++;
            } else {
                revBad.add(name + "→" + hit);
            }
        }
        check("反向笔画识别正确率 100%", revOk == table.size(),
                revOk + "/" + table.size() + (revBad.isEmpty() ? "" : " 失败:" + revBad));

        // ---- 3) 长边归一（相差 2 跳以上的点对，交给 normalize 拆中间点）----
        int normOk = 0;
        List<String> normBad = new ArrayList<>();
        for (String name : table.names()) {
            int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
            Set<String> raw = new LinkedHashSet<>();
            for (int i = 0; i + 1 < nodes.length; i++) {
                raw.add(nodes[i] + "-" + nodes[i + 1]);
            }
            String hit = table.match(raw);
            if (name.equals(hit)) {
                normOk++;
            } else {
                normBad.add(name + "→" + hit);
            }
        }
        check("未归一的长边也能认对", normOk == table.size(),
                normOk + "/" + table.size() + (normBad.isEmpty() ? "" : " 失败:" + normBad));

        // ---- 4) 键冲突 ----
        Map<String, List<String>> byKey = new LinkedHashMap<>();
        for (String name : table.names()) {
            int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
            String key = GlyphGrid.keyOf(GlyphGrid.undirectedEdges(nodes));
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(name);
        }
        int collisions = 0;
        StringBuilder coll = new StringBuilder();
        for (Map.Entry<String, List<String>> e : byKey.entrySet()) {
            if (e.getValue().size() > 1) {
                collisions++;
                coll.append(e.getValue()).append("  ");
            }
        }
        check("不同画符不共享无向边集", collisions == 0,
                collisions == 0 ? "0 组冲突" : collisions + " 组：" + coll);

        // ---- 5) 序列表完整性 ----
        if (seqFile.isFile()) {
            String seqCsv = new String(Files.readAllBytes(seqFile.toPath()), StandardCharsets.UTF_8);
            Set<String> known = new LinkedHashSet<>(table.names());
            int seqCount = 0;
            int unknownCount = 0;
            Set<String> unknownNames = new LinkedHashSet<>();
            int[] byLength = new int[6];
            for (String raw : seqCsv.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty()) {
                    continue;
                }
                String[] fields = line.split(",", -1);
                int n = 0;
                for (String f : fields) {
                    String name = f.trim();
                    if (name.isEmpty()) {
                        continue;
                    }
                    n++;
                    if (!known.contains(name)) {
                        unknownCount++;
                        unknownNames.add(name);
                    }
                }
                if (n > 0) {
                    seqCount++;
                    if (n <= 5) {
                        byLength[n]++;
                    }
                }
            }
            check("序列表里引用的画符都存在", unknownCount == 0,
                    unknownCount == 0 ? seqCount + " 条序列全部有效"
                            : unknownCount + " 处未知：" + unknownNames);
            StringBuilder lens = new StringBuilder();
            for (int i = 2; i <= 5; i++) {
                lens.append(i).append("个=").append(byLength[i]).append("  ");
            }
            System.out.println("        序列条数 " + seqCount + "，按长度：" + lens.toString().trim());
        } else {
            System.out.println("  （没有序列表，跳过）");
        }

        // ---- 6) 网格合法性：节点必须在 0..10，且相邻不代表原地 ----
        int illegal = 0;
        for (String name : table.names()) {
            int[] nodes = GlyphGrid.parseShape(table.shapeOf(name));
            for (int i = 0; i < nodes.length; i++) {
                if (nodes[i] < 0 || nodes[i] >= GlyphGrid.NODE_COUNT) {
                    illegal++;
                }
                if (i > 0 && nodes[i] == nodes[i - 1]) {
                    illegal++;
                }
            }
        }
        check("形状里没有非法节点/原地重复", illegal == 0, illegal + " 处");

        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }
}
