import io.loottracker.ingress.GearCountBoxes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * M4 离线回归：数量段定位（{@link GearCountBoxes}）。
 *
 * <p>这一层被真机打脸过两次：先是「数量不一定在段尾」，再是「整行会被并成一段」。
 * 案例全部来自 2026-11-08 16:11 真机面板的 OCR 原文：</p>
 * <pre>
 *   x1 Portal Key / L4 x1 Power Cube / 四L3x1 XMP 能量炮
 *   深1/x1 Heat Sink / 空L4X3 XMP 量炮 / L5x1共振器
 * </pre>
 *
 * <p>退出码 0 = 全部通过。</p>
 */
public final class GearCountCheck {

    private static int failures;

    public static void main(String[] args) {
        parse();
        geometry();
        claim();
        if (failures > 0) {
            System.out.println("失败 " + failures + " 项");
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    private static void parse() {
        System.out.println("== 解析（真实 OCR 形态） ==");
        parseCase("x1", true, "1", 0.0f, 1.0f);
        parseCase("X1", true, "1", 0.0f, 1.0f);
        parseCase("x12", true, "12", 0.0f, 1.0f);
        parseCase("x1 Portal Key", true, "1", 0.0f, 2f / 11f);   // 归一化后 11 字符
        parseCase("L4 x1 Power Cube", true, "1", 2f / 13f, 4f / 13f);   // 空格被归一化删掉
        parseCase("四L3x1", true, "1", 0.6f, 1.0f);
        parseCase("深1/x1", true, "1", 0.6f, 1.0f);
        parseCase("空L4X3", true, "3", 0.6f, 1.0f);
        parseCase("L5x1共振器", true, "1", 2f / 7f, 4f / 7f);
        parseCase("x2.", true, "2", 0.0f, 1.0f);        // 尾标点要削掉

        // 不该被当成数量的
        parseNull("Portal Key");
        parseNull("Heat Sink");
        parseNull("23d 9h");          // 计时器
        parseNull("x1x2");            // 出现两次，不知道裁哪
        parseNull("");
        parseNull("2,444/2,500");     // HUD 数字
    }

    private static void geometry() {
        System.out.println("== 像素位置（按比例估算） ==");
        GearCountBoxes.Box whole = GearCountBoxes.of("", "x1", 100, 50, 140, 90);
        check("整段就是数量 → 左边界 = 框左", 100, whole.qtyLeft());
        check("整段就是数量 → 宽度 = 框宽", 40, whole.qtyWidth());
        check("整段就是数量 → isWholeCount", Boolean.TRUE, whole.isWholeCount());

        GearCountBoxes.Box tail = GearCountBoxes.of("", "深1/x1", 100, 50, 200, 90);
        check("数量在段尾(0.6~1.0) → 左边界 160", 160, tail.qtyLeft());
        check("数量在段尾(0.6~1.0) → 宽度 40", 40, tail.qtyWidth());
        check("不是整段 → isWholeCount=false", Boolean.FALSE, tail.isWholeCount());

        GearCountBoxes.Box head = GearCountBoxes.of("", "x1PortalKey", 100, 50, 320, 90);
        check("数量在段首 → 左边界 = 框左", 100, head.qtyLeft());
        check("数量在段首(0~2/11) → 宽度约 40", 40, head.qtyWidth());
    }

    private static void claim() {
        System.out.println("== 认领（一帧内每个数量段只能用一次） ==");
        List<GearCountBoxes.Box> boxes = new ArrayList<>(Arrays.asList(
                GearCountBoxes.of("x1 Portal Key", "x1", 200, 1000, 240, 1040),
                GearCountBoxes.of("L4 x1 Power Cube", "x1", 800, 1000, 840, 1040),
                GearCountBoxes.of("四L3x1 XMP 能量炮", "四L3x1", 150, 1080, 300, 1120),
                GearCountBoxes.of("L5x1共振器", "L5x1共振器", 150, 1160, 300, 1200)));

        GearCountBoxes.Box a = GearCountBoxes.claim(boxes, "", "x1", "Portal Key");
        check("Portal Key 拿到自己那行（整段就是数量）", Boolean.TRUE,
                a != null && a.isWholeCount() && a.left == 200);

        GearCountBoxes.Box b = GearCountBoxes.claim(boxes, "L4", "x1", "Power Cube");
        check("Power Cube 按名字命中 → 右列那个", Boolean.TRUE,
                b != null && b.left == 800);

        GearCountBoxes.Box c = GearCountBoxes.claim(boxes, "L3", "x1", "XMP 能量炮");
        check("XMP(L3) 名字被粘在段里也能命中 → 只取右侧", Boolean.TRUE,
                c != null && !c.isWholeCount() && c.left == 150);

        GearCountBoxes.Box d = GearCountBoxes.claim(boxes, "L5", "x1", "共振器");
        check("共振器(L5) 名字粘连 → 命中同一行", Boolean.TRUE,
                d != null && d.left == 150);

        // 已经用掉的不再被认领
        GearCountBoxes.Box again = GearCountBoxes.claim(boxes, "", "x1", "Portal Key");
        check("用过的段不再被认领（Portal Key 已用）", Boolean.FALSE,
                again != null && again.left == 200);

        // 只有数量不对时才给 null
        check("数量对不上 → null", null,
                GearCountBoxes.claim(boxes, "", "x9", "Portal Key"));

        // 优先「整段就是数量」而不是粘连段
        List<GearCountBoxes.Box> mixed = new ArrayList<>(Arrays.asList(
                GearCountBoxes.of("", "L4x1", 100, 900, 200, 940),
                GearCountBoxes.of("", "x1", 500, 900, 540, 940)));
        GearCountBoxes.Box pick = GearCountBoxes.claim(mixed, "", "x1", "无所谓");
        check("优先选整段就是数量的那个", 500, pick == null ? null : pick.left);

        check("digitsOf(x12) = 12", "12", GearCountBoxes.digitsOf("x12"));
        check("digitsOf(\"\") = \"\"", "", GearCountBoxes.digitsOf(""));
    }

    // ------------------------------------------------------------------

    private static void parseCase(String word, boolean ignored, String digits,
                                  float startFrac, float endFrac) {
        GearCountBoxes.Box b = GearCountBoxes.of("line", word, 0, 0, 100, 40);
        if (b == null) {
            failures++;
            System.out.println("  FAIL  \"" + word + "\" 期望非 null，实际 null");
            return;
        }
        boolean ok = digits.equals(b.digits)
                && Math.abs(b.startFrac - startFrac) < 0.011f
                && Math.abs(b.endFrac - endFrac) < 0.011f;
        if (ok) {
            System.out.println("  PASS  \"" + word + "\" -> x" + b.digits
                    + " [" + fmt(b.startFrac) + "," + fmt(b.endFrac) + "]");
        } else {
            failures++;
            System.out.println("  FAIL  \"" + word + "\" 期望 x" + digits
                    + " [" + fmt(startFrac) + "," + fmt(endFrac) + "] 实际 x" + b.digits
                    + " [" + fmt(b.startFrac) + "," + fmt(b.endFrac) + "]");
        }
    }

    private static void parseNull(String word) {
        GearCountBoxes.Box b = GearCountBoxes.of("line", word, 0, 0, 100, 40);
        if (b == null) {
            System.out.println("  PASS  \"" + word + "\" -> null");
        } else {
            failures++;
            System.out.println("  FAIL  \"" + word + "\" 期望 null，实际 " + b);
        }
    }

    private static String fmt(float f) {
        return String.format(java.util.Locale.US, "%.2f", f);
    }

    private static void check(String name, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) {
            System.out.println("  PASS  " + name + " -> " + got);
        } else {
            failures++;
            System.out.println("  FAIL  " + name + " 期望 " + want + " 实际 " + got);
        }
    }
}
