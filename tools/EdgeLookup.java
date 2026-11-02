import io.loottracker.ingress.GlyphGrid;
import io.loottracker.ingress.GlyphTable;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 反查工具：给一组无向边（如 {@code 1-3,3-5,5-7,7-9}），列出题库里归一化后完全一致的画符。
 *
 * <p>用途：核对「笔画提取得到的边集」到底对应哪个画符，避免只靠识别结果自证。</p>
 *
 * <pre>
 * java -cp build/tools EdgeLookup captures/glyph-data/glyph_line.csv "1-3,3-5,5-7,7-9"
 * </pre>
 */
public final class EdgeLookup {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: EdgeLookup <glyph_line.csv> \"1-3,3-5,5-7,7-9\"");
            return;
        }
        GlyphTable table = GlyphTable.parse(new String(
                Files.readAllBytes(new File(args[0]).toPath()), StandardCharsets.UTF_8));
        Set<String> query = new LinkedHashSet<>();
        for (String part : args[1].split(",")) {
            String e = part.trim();
            if (!e.isEmpty()) {
                query.add(e);
            }
        }
        Set<String> normQuery = GlyphGrid.normalize(query);
        System.out.println("输入 " + query + " → 归一化 " + normQuery);
        List<String> names = table.names();
        int hits = 0;
        for (String name : names) {
            Set<String> want = GlyphGrid.normalize(table.edgesOf(name));
            if (want.equals(normQuery)) {
                System.out.println("  匹配画符: " + name + "  shape=" + table.shapeOf(name));
                hits++;
            }
        }
        if (hits == 0) {
            System.out.println("  题库里没有完全一致的画符（可能是部分笔画，或提取有误）");
        }
        // 顺便打印最接近的几个
        System.out.println();
        System.out.println("最接近的 5 个（按边集差异数）：");
        names.stream()
                .map(n -> {
                    Set<String> want = GlyphGrid.normalize(table.edgesOf(n));
                    int diff = 0;
                    for (String e : want) {
                        if (!normQuery.contains(e)) {
                            diff++;
                        }
                    }
                    for (String e : normQuery) {
                        if (!want.contains(e)) {
                            diff++;
                        }
                    }
                    return new Object[]{n, diff, table.shapeOf(n)};
                })
                .sorted((a, b) -> Integer.compare((Integer) a[1], (Integer) b[1]))
                .limit(5)
                .forEach(o -> System.out.println("  " + o[0] + "  diff=" + o[1] + "  shape=" + o[2]));
        System.out.println();
        System.out.println("题库 " + table.size() + " 个画符");
    }
}
