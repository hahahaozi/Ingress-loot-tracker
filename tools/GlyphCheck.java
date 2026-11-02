import io.loottracker.ingress.GlyphGrid;
import io.loottracker.ingress.GlyphTable;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 画符机制（M2-E）的离线校验。只用**自造的假数据**（TEST_A / TEST_B），
 * 不含任何游戏题库内容——题库本身需要使用者自备（见 {@link GlyphTable} 注释）。
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphTable.java \
 *   tools/GlyphCheck.java
 * java -cp build/tools GlyphCheck
 * </pre>
 */
public final class GlyphCheck {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        // 0 顶点、5 中心、a 底点共线（x=0.5）→ 0-a 这条长边应被拆成 0-5 + 5-a
        Set<String> longEdge = new LinkedHashSet<>();
        longEdge.add("0-10");
        Set<String> normalized = GlyphGrid.normalize(longEdge);
        check("长边 0-a 被拆成 0-5 与 5-a",
                normalized.contains("0-5") && normalized.contains("5-10") && normalized.size() == 2,
                normalized.toString());

        // 有向行走 → 无向边
        int[] shapeA = GlyphGrid.parseShape("05a");
        check("形状 05a 解析出 3 个节点", shapeA != null && shapeA.length == 3, "nodes=" + shapeA.length);
        Set<String> edgesA = GlyphGrid.undirectedEdges(shapeA);
        check("05a 的无向边 = {0-5, 5-10}", edgesA.contains("0-5") && edgesA.contains("5-10"),
                edgesA.toString());

        // 反着画（a50）应得到同一组边
        int[] reverse = GlyphGrid.parseShape("a50");
        Set<String> edgesRev = GlyphGrid.undirectedEdges(reverse);
        check("反向笔画得到同一组边",
                GlyphGrid.keyOf(edgesA).equals(GlyphGrid.keyOf(edgesRev)),
                GlyphGrid.keyOf(edgesRev));

        // 非法字符
        check("非法节点字符被拒", GlyphGrid.parseShape("0z5") == null, "z");

        // ---- 表解析 ----
        String csv = "name,shape\nTEST_A,05a\nTEST_B,129\n";
        GlyphTable table = GlyphTable.parse(csv);
        check("解析出 2 条", table.size() == 2, "size=" + table.size());
        check("名字排序", table.names().toString().equals("[TEST_A, TEST_B]"), table.names().toString());
        check("原始编码可回读", "05a".equals(table.shapeOf("TEST_A")), table.shapeOf("TEST_A"));

        // ---- 识别（方向无关）----
        check("正向识别 TEST_A", "TEST_A".equals(table.match(edgesA)), table.match(edgesA));
        check("反向也识别成 TEST_A", "TEST_A".equals(table.match(edgesRev)), table.match(edgesRev));

        // 用长边直接识别（未归一化输入）也要成功
        check("直接用长边 0-a 也识别成 TEST_A", "TEST_A".equals(table.match(longEdge)),
                table.match(longEdge));

        // 未知形状
        Set<String> unknown = new LinkedHashSet<>();
        unknown.add("1-2");
        check("未知形状返回 null", table.match(unknown) == null, String.valueOf(table.match(unknown)));

        // ---- 严格解析 ----
        expectError("列数不对要报错", "name,shape\nTEST_A,05a,extra\n");
        expectError("名字为空要报错", "name,shape\n,05a\n");
        expectError("非法形状字符要报错", "name,shape\nTEST_A,0z\n");
        expectError("名字重复要报错", "name,shape\nTEST_A,05a\nTEST_A,129\n");
        expectError("第二行出现 shape 头要报错", "TEST_A,05a\nx,shape\n");
        expectError("空文件要报错", "\n\n");

        // 只有表头没数据
        expectError("只有表头要报错", "name,shape\n");

        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    private static void expectError(String name, String csv) {
        try {
            GlyphTable.parse(csv);
            check(name, false, "没有抛异常");
        } catch (GlyphTable.ParseException e) {
            check(name, true, e.getMessage());
        }
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }
}
