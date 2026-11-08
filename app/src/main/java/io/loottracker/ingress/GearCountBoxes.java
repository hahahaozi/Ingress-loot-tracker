package io.loottracker.ingress;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「数量文本段」的定位（M4-3 / ADR-047）：从 OCR 的一段文字里算出**数量标记 {@code xN} 的像素框**。
 *
 * <h3>为什么单独抽一个类</h3>
 * ML Kit 的元素切分很不稳定，实测同一块面板里三种形态同时出现：
 * <pre>
 *   x1                 ← 整段就是数量（最理想）
 *   深1/x1             ← 图标噪声 + 数量（数量在最右）
 *   x1 Portal Key      ← 整行被并成一段（数量在最左）
 *   四l3x1             ← 图标噪声 + 等级 + 数量
 * </pre>
 * 靠「段首 / 段尾 / 正则前缀」这类假设都会翻车（真机上就是这样：6 行物品只有 2 行认得出）。
 * 正确做法是**在段内定位 {@code xN} 的字符位置比例**，再按比例裁那一小块 —— 左中右都适用。
 *
 * <p>抽成纯 Java 还有一个实际好处：这段逻辑最容易被真机的各种 OCR 形态打脸，
 * 而每次真机往返要十几分钟；现在可以在 {@code tools/GearCountCheck.java} 里用
 * 真实出现过的文本形态直接回归。</p>
 *
 * <p><b>已知误差</b>：按字符比例估像素位置，中文比数字宽，所以裁出来的框可能偏大或偏小。
 * 偏大的后果是「读不出」（混杂 → 返回 null），不会读错；偏小也是读不出。
 * 所以带等级的物品还额外要求「整段就是数量」才读红字——红色 L4 被裁进来会假阳性。</p>
 */
public final class GearCountBoxes {

    /** 数量标记 {@code x12}。 */
    private static final Pattern P_COUNT = Pattern.compile("x\\d+");

    /** OCR 常见的尾标点（{@code x1.} / {@code x2,}），匹配前先削掉。 */
    private static final Pattern P_TAIL_PUNCT =
            Pattern.compile("[.,;:!?\\u3002\\uFF0C\\uFF1B\\uFF1A\\uFF01\\uFF1F]+$");

    /** 一个数量和它在屏幕上的估算位置。 */
    public static final class Box {
        /** 这一行 OCR 原文（认领时用来匹配物品名 / 等级）。 */
        public final String lineText;
        /** 数量标记的整段文字（归一化后）。 */
        public final String wordText;
        /** OCR 给出的**整段**文字框。 */
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;
        /** 数量标记在整段文字里的位置比例。 */
        public final float startFrac;
        public final float endFrac;
        /** 数字部分（不含 {@code x}）。 */
        public final String digits;
        /** 是否已被某一行物品认领（一帧内每个数量段只能用一次）。 */
        public boolean used;

        Box(String lineText, String wordText, int left, int top, int right, int bottom,
            float startFrac, float endFrac, String digits) {
            this.lineText = lineText;
            this.wordText = wordText;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.startFrac = startFrac;
            this.endFrac = endFrac;
            this.digits = digits;
        }

        public int width() {
            return right - left;
        }

        public int height() {
            return bottom - top;
        }

        public int centerX() {
            return (left + right) / 2;
        }

        public int centerY() {
            return (top + bottom) / 2;
        }

        /** 整段文字**只有**数量（{@code x1}）——只有这种情况才能拿它当稀有度条的锚点。 */
        public boolean isWholeCount() {
            return startFrac <= 0.001f && endFrac >= 0.999f;
        }

        /** 数量文字的估算左边界。 */
        public int qtyLeft() {
            if (isWholeCount()) {
                return left;
            }
            return left + Math.round(width() * startFrac);
        }

        /** 数量文字的估算宽度。 */
        public int qtyWidth() {
            if (isWholeCount()) {
                return Math.max(4, width());
            }
            float f = Math.max(0.05f, endFrac - startFrac);
            return Math.max(6, Math.round(width() * f));
        }

        @Override
        public String toString() {
            return wordText + " x" + digits + " @" + left + "," + top + " "
                    + width() + "x" + height()
                    + " [" + String.format(java.util.Locale.US, "%.2f-%.2f", startFrac, endFrac) + "]";
        }
    }

    private GearCountBoxes() {
    }

    /**
     * 解析一段 OCR 文字；段内**恰好**出现一次 {@code xN} 才算数量段。
     *
     * @return 数量段；没有数量标记、或出现多次（不知道该裁哪一段）时返回 {@code null}
     */
    public static Box of(String lineText, String wordText,
                         int left, int top, int right, int bottom) {
        String norm = PanelParser.normalize(wordText);
        norm = P_TAIL_PUNCT.matcher(norm).replaceAll("");
        if (norm.isEmpty()) {
            return null;
        }
        Matcher m = P_COUNT.matcher(norm);
        int start = -1;
        int end = -1;
        int hits = 0;
        while (m.find()) {
            hits++;
            start = m.start();
            end = m.end();
            if (hits > 1) {
                return null;
            }
        }
        if (hits != 1) {
            return null;
        }
        float startFrac = (float) start / norm.length();
        float endFrac = (float) end / norm.length();
        return new Box(lineText == null ? "" : lineText, norm, left, top, right, bottom,
                startFrac, endFrac, norm.substring(start + 1, end));
    }

    /**
     * 给一件物品认领它的数量段。
     *
     * <p>优先级：</p>
     * <ol>
     *   <li>「同一行里出现了物品名或等级」且**整段就是数量**（最可信）；</li>
     *   <li>同上的任意段；</li>
     *   <li>按顺序第一个没用过的「整段就是数量」；</li>
     *   <li>按顺序第一个没用过的任意段。</li>
     * </ol>
     * <p>一个面板里 {@code x1} 常有好几个，靠名字/等级才认得准。</p>
     */
    public static Box claim(List<Box> boxes, String level, String count, String name) {
        if (boxes == null || boxes.isEmpty()) {
            return null;
        }
        String digits = digitsOf(count);
        if (digits.isEmpty()) {
            return null;
        }
        String wantName = PanelParser.normalize(name == null ? "" : name);
        String wantLevel = PanelParser.normalize(level == null ? "" : level);

        Box wholeNamed = null;
        Box named = null;
        Box anyWhole = null;
        Box any = null;
        for (Box b : boxes) {
            if (b.used || !digits.equals(b.digits)) {
                continue;
            }
            String lineNorm = PanelParser.normalize(b.lineText);
            boolean namedHit = (!wantName.isEmpty() && lineNorm.contains(wantName))
                    || (!wantLevel.isEmpty() && lineNorm.contains(wantLevel));
            if (b.isWholeCount()) {
                if (namedHit && wholeNamed == null) {
                    wholeNamed = b;
                }
                if (anyWhole == null) {
                    anyWhole = b;
                }
            }
            if (namedHit && named == null) {
                named = b;
            }
            if (any == null) {
                any = b;
            }
        }
        Box pick = wholeNamed != null ? wholeNamed
                : named != null ? named
                : anyWhole != null ? anyWhole : any;
        if (pick != null) {
            pick.used = true;
        }
        return pick;
    }

    /** {@code "x12"} → {@code "12"}；不是数量时返回 {@code ""}。 */
    public static String digitsOf(String count) {
        if (count == null || count.length() < 2) {
            return "";
        }
        String n = PanelParser.normalize(count);
        if (!P_COUNT.matcher(n).matches()) {
            return "";
        }
        return n.substring(1);
    }
}
