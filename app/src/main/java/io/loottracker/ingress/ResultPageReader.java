package io.loottracker.ingress;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M3-1/M3-2 的纯逻辑：从结果页/门界面读到的文本或像素里取出结构化值。
 *
 * <p>刻意与 Android 解耦（只吃 int[] 像素与字符串），这样能用仓库里的样本帧离线验证，
 * 不必反复上真机。</p>
 */
public final class ResultPageReader {

    /** 顶部符格行在屏幕高度的比例范围（实测结果页 4 个符格落在 0.08–0.17）。 */
    private static final double SLOT_TOP = 0.075;
    private static final double SLOT_BOTTOM = 0.175;
    /** 符格行的亮度阈值与最小块尺寸（采样到 316 宽后：符格约 38 px 宽）。 */
    private static final int SLOT_LUM = 120;
    private static final int SLOT_MIN_AREA = 12;
    private static final int SLOT_MIN_WIDTH = 6;

    // 标签容错：真机 OCR 把「速度」读成过「遠度」（frame_20261103_133433_833），
    // 「奖励」也常被读成「奖笑励」「三励」。所以标签只锚「奖励」二字，中间允许杂字。
    private static final Pattern P_HACKING =
            Pattern.compile("入侵[^0-9%]{0,6}奖励[^0-9]{0,8}(\\d{1,3})\\s*%");
    private static final Pattern P_SPEED =
            Pattern.compile("(?:速度|遠度|支度|遼度|速渡)[^0-9]{0,6}奖励[^0-9]{0,8}(\\d{1,3})\\s*%");
    /** 兜底：只有两个百分号时按出现顺序取。 */
    private static final Pattern P_PERCENT = Pattern.compile("(\\d{1,3})\\s*%");
    private static final Pattern P_LEVEL = Pattern.compile("^\\s*(\\d{1,2})\\s*$");

    private ResultPageReader() {
    }

    /**
     * 数结果页顶部的符格个数。
     *
     * <p>做法：把 y∈[0.075,0.175] 的区域降采样到 316 宽，按亮度二值化后数连通块——
     * 每个符格（描边+辉光）会连成一块，块与块之间有明显空隙。</p>
     *
     * @return 数出来的个数，识别不出返回 -1
     */
    public static int slotCount(int[] argb, int width, int height) {
        return slotCountInBand(argb, width, height, SLOT_TOP, SLOT_BOTTOM);
    }

    /**
     * 指定纵向范围数符格（用来数「开始！⬡⬡⬡⬡」提示屏上的六边形个数）。
     *
     * <p>提示屏的六边形比结果页的符格大得多、彼此分得更开，所以复用同一套
     * 「阈值 + 连通域 + 按 x 聚类」逻辑就够；只是纵向范围不同。</p>
     *
     * @param top    起始比例（0~1）
     * @param bottom 结束比例（0~1）
     */
    public static int slotCountInBand(int[] argb, int width, int height,
                                      double top, double bottom) {
        return slotCountInBand(argb, width, height, top, bottom, SLOT_LUM);
    }

    /** 同上，可指定亮度阈值（提示屏的暗色六边形需要更低的阈值）。 */
    public static int slotCountInBand(int[] argb, int width, int height,
                                      double top, double bottom, int lumThreshold) {
        if (argb == null || width <= 0 || height <= 0) {
            return -1;
        }
        int y0 = (int) (height * top);
        int y1 = (int) (height * bottom);
        if (y1 <= y0) {
            return -1;
        }
        boolean[] mask = new boolean[width * (y1 - y0)];
        int w = width;
        int hh = y1 - y0;
        int bright = 0;
        for (int y = 0; y < hh; y++) {
            int row = (y0 + y) * width;
            for (int x = 0; x < w; x++) {
                int p = argb[row + x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                int lum = (r * 299 + g * 587 + b * 114) / 1000;
                if (lum >= lumThreshold) {
                    mask[y * w + x] = true;
                    bright++;
                }
            }
        }
        if (bright < SLOT_MIN_AREA) {
            return -1;
        }
        // 连通域（4 邻域，显式栈避免递归爆栈）
        // 注意：符格的「描边」和「辉光」常被阈值切成多个碎块（实测 4 个符格 → 12 块），
        // 所以不能直接数块，要先按 x 范围聚类：相邻/重叠的块属于同一个符格。
        boolean[] seen = new boolean[mask.length];
        int[] stack = new int[mask.length];
        java.util.List<int[]> spans = new java.util.ArrayList<>();
        for (int i = 0; i < mask.length; i++) {
            if (!mask[i] || seen[i]) {
                continue;
            }
            int sp = 0;
            stack[sp++] = i;
            seen[i] = true;
            int area = 0;
            int minX = w;
            int maxX = -1;
            while (sp > 0) {
                int idx2 = stack[--sp];
                int cx = idx2 % w;
                int cy = idx2 / w;
                area++;
                if (cx < minX) {
                    minX = cx;
                }
                if (cx > maxX) {
                    maxX = cx;
                }
                if (cx > 0 && mask[idx2 - 1] && !seen[idx2 - 1]) {
                    seen[idx2 - 1] = true;
                    stack[sp++] = idx2 - 1;
                }
                if (cx + 1 < w && mask[idx2 + 1] && !seen[idx2 + 1]) {
                    seen[idx2 + 1] = true;
                    stack[sp++] = idx2 + 1;
                }
                if (cy > 0 && mask[idx2 - w] && !seen[idx2 - w]) {
                    seen[idx2 - w] = true;
                    stack[sp++] = idx2 - w;
                }
                if (cy + 1 < hh && mask[idx2 + w] && !seen[idx2 + w]) {
                    seen[idx2 + w] = true;
                    stack[sp++] = idx2 + w;
                }
            }
            if (area >= SLOT_MIN_AREA && (maxX - minX + 1) >= SLOT_MIN_WIDTH) {
                spans.add(new int[]{minX, maxX});
            }
        }
        if (spans.isEmpty()) {
            return -1;
        }
        spans.sort((a, b) -> Integer.compare(a[0], b[0]));
        int mergeGap = Math.max(4, Math.round(width * 0.02f));
        int clusters = 1;
        int curMax = spans.get(0)[1];
        for (int i = 1; i < spans.size(); i++) {
            int[] s = spans.get(i);
            if (s[0] - curMax <= mergeGap) {
                curMax = Math.max(curMax, s[1]);
            } else {
                clusters++;
                curMax = s[1];
            }
        }
        return clusters <= 0 || clusters > 8 ? -1 : clusters;
    }

    /**
     * 从结果页 OCR 文本里取两个百分比。
     *
     * @return {@code int[2]} = {入侵奖励, 速度奖励}，取不到的项为 -1
     */
    public static int[] parseBonuses(String text) {
        int[] out = {-1, -1};
        if (text == null || text.isEmpty()) {
            return out;
        }
        text = normalizeLabels(text);
        Matcher mh = P_HACKING.matcher(text);
        if (mh.find()) {
            out[0] = clampPercent(mh.group(1));
        }
        Matcher ms = P_SPEED.matcher(text);
        if (ms.find()) {
            out[1] = clampPercent(ms.group(1));
        }
        if (out[0] < 0 || out[1] < 0) {
            // 标签没认出来时退回「按出现顺序取两个百分数」（实测标签行常被 OCR 拆坏）
            Matcher mp = P_PERCENT.matcher(text);
            int idx = 0;
            while (mp.find() && idx < 2) {
                int v = clampPercent(mp.group(1));
                if (idx == 0 && out[0] < 0) {
                    out[0] = v;
                } else if (idx == 1 && out[1] < 0) {
                    out[1] = v;
                }
                idx++;
            }
        }
        return out;
    }

    /** 结果页是否出现（用标题或「入侵奖励/速度奖励」判据）。 */
    public static boolean isResultPage(String text) {
        if (text == null) {
            return false;
        }
        String t = normalizeLabels(text);
        if (t.contains("符文入侵完成") || t.contains("FUTURE")) {
            return true;
        }
        // 标签成对出现，或者「入侵奖励」+ 任意一个百分数（速度奖励那行可能被切掉/读错）
        boolean hasInvasion = t.contains("入侵") && t.contains("奖励");
        boolean hasSpeed = t.contains("速度奖励") || t.contains("遠度奖励") || t.contains("支度奖励");
        boolean hasPercent = t.contains("%");
        return (hasInvasion && hasSpeed) || (hasInvasion && hasPercent);
    }

    /** 把常见的 OCR 误读统一掉（速度/遠度、奖励/奖笑励…）。 */
    private static String normalizeLabels(String s) {
        return s.replace("遠度", "速度").replace("支度", "速度").replace("遼度", "速度")
                .replace("速渡", "速度").replace("奖笑励", "奖励").replace("奖肋", "奖励");
    }

    /**
     * 门界面左上角等级数字。
     *
     * @return 1..15 的等级；不是纯数字或超范围返回 -1
     */
    public static int parsePortalLevel(String text) {
        if (text == null) {
            return -1;
        }
        Matcher m = P_LEVEL.matcher(text.trim());
        if (!m.find()) {
            return -1;
        }
        try {
            int v = Integer.parseInt(m.group(1));
            return v >= 1 && v <= 8 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int clampPercent(String digits) {
        try {
            int v = Integer.parseInt(digits);
            return v >= 0 && v <= 999 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 门等级 / 物品等级的颜色（L1–L8），来自所有者提供的 {@code captures/color.jpg}：
     * L1 黄绿 → L8 蓝紫。用**色度**（归一化 RGB）比较，避免亮度差异影响。
     */
    private static final int[][] LEVEL_RGB = {
            {207, 223, 62},   // L1 黄绿
            {214, 155, 51},   // L2 琥珀
            {213, 122, 64},   // L3 橙
            {214, 96, 59},    // L4 橙红
            {167, 14, 51},    // L5 深红
            {203, 27, 108},   // L6 洋红
            {149, 16, 205},   // L7 紫
            {69, 9, 202},     // L8 蓝紫
    };

    /** 色度距离超过这个值就认为「不是等级色」（比如界面上的白色文字）。 */
    private static final double MAX_COLOR_DIST = 0.12;

    /**
     * 按颜色判定等级（1–8）。
     *
     * @return 匹配不上返回 -1
     */
    public static int levelFromColor(int r, int g, int b) {
        int sum = r + g + b;
        if (sum <= 0) {
            return -1;
        }
        double nr = r / (double) sum;
        double ng = g / (double) sum;
        double nb = b / (double) sum;
        int best = -1;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < LEVEL_RGB.length; i++) {
            int[] p = LEVEL_RGB[i];
            int ps = p[0] + p[1] + p[2];
            double pr = p[0] / (double) ps;
            double pg = p[1] / (double) ps;
            double pb = p[2] / (double) ps;
            double d = Math.sqrt((nr - pr) * (nr - pr) + (ng - pg) * (ng - pg) + (nb - pb) * (nb - pb));
            if (d < bestD) {
                bestD = d;
                best = i + 1;
            }
        }
        return bestD <= MAX_COLOR_DIST ? best : -1;
    }

    /**
     * 在整帧的某个矩形里（比例坐标）取「高饱和高亮像素」的平均色，按调色板判定等级。
     *
     * <p>这是门等级的**主判据**：门界面左上角的大号数字会被染成等级色（ADR-028 的补充），
     * 比 OCR 数字更稳（数字可能被抗锯齿/遮挡读坏）。</p>
     *
     * @return 1–8；判不出返回 -1
     */
    public static int levelFromRegion(int[] argb, int width, int height,
                                      double l, double t, double r, double b) {
        if (argb == null || width <= 0 || height <= 0) {
            return -1;
        }
        int x1 = Math.max(0, (int) (width * l));
        int x2 = Math.min(width, (int) (width * r));
        int y1 = Math.max(0, (int) (height * t));
        int y2 = Math.min(height, (int) (height * b));
        if (x2 <= x1 || y2 <= y1) {
            return -1;
        }
        long sr = 0;
        long sg = 0;
        long sb = 0;
        int n = 0;
        for (int y = y1; y < y2; y++) {
            int row = y * width;
            for (int x = x1; x < x2; x++) {
                int p = argb[row + x];
                int rr = (p >> 16) & 0xFF;
                int gg = (p >> 8) & 0xFF;
                int bb = p & 0xFF;
                int mx = Math.max(rr, Math.max(gg, bb));
                int mn = Math.min(rr, Math.min(gg, bb));
                if (mx < 110) {
                    continue;
                }
                if (mx - mn < 40) {
                    continue;   // 白/灰：不是等级色
                }
                sr += rr;
                sg += gg;
                sb += bb;
                n++;
            }
        }
        if (n < 20) {
            return -1;
        }
        return levelFromColor((int) (sr / n), (int) (sg / n), (int) (sb / n));
    }}
