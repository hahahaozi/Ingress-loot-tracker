package io.loottracker.ingress;

/**
 * 面板上的「读色」两件事（M4-2 / M4-3）：**稀有度三段斜条**与**数量红字**。
 *
 * <h3>为什么这两项必须读像素</h3>
 * <ul>
 *   <li><b>稀有度</b>：Portal Shield / Heat Sink / Multi-Hack / Link Amp / Kinetic Capsule
 *       在游戏里存在多种稀有度，物品名无法区分。面板上印着三段斜条：
 *       一根绿 + 两根灰 = 普通（common），两根紫 + 一根灰 = 稀有（rare），三根粉 = 极稀有（veryRare）。</li>
 *   <li><b>红字倍率 {@code multiplied}</b>：数量平时是白字，命中倍率（如当天第一次 hack）时**印成红字**。
 *       这是像素层面的差别，OCR 读不出颜色。</li>
 * </ul>
 *
 * <h3>出处（照示范工程移植，不自己发明阈值）</h3>
 * {@code _ref/Dynamic-Glyph/.../GearRarityReader.swift} 与
 * {@code GearQuantityColorReader.swift}。两者的判据都是**色相 + 饱和度 + 亮度占比**，
 * 与具体分辨率无关，所以可以直接搬过来；只把 Swift 的 {@code ColorImage} 换成 {@code int[] ARGB}。
 *
 * <h3>为什么稀有度要「三种图案 + 中间必须有暗缝」</h3>
 * 只数「亮了几段」会把**连续大片彩色**（例如物品图标本身、或者光效）误判成稀有度条。
 * 所以①要求三段的颜色组合**恰好**是三种已知图案之一，
 * ②要求第 1/2 段之间、第 2/3 段之间有足够的背景像素——真正的斜条之间是**有缝隙**的。
 *
 * <p>本类**只依赖 JDK**（数组 + 整数运算），{@code tools/GearColorCheck.java} 可在 PC 上离线校验。</p>
 */
public final class GearColorReader {

    /** 稀有度条墨色分类。 */
    private enum Ink {
        /** 绿色：点亮 = 普通。 */
        COMMON,
        /** 紫色：点亮 = 稀有。 */
        RARE,
        /** 粉色：点亮 = 极稀有。 */
        VERY_RARE,
        /** 灰色：未点亮。 */
        INACTIVE,
        /** 面板底色。 */
        BACKGROUND,
        /** 不属于以上任何一种（光效、图标边缘等）。 */
        UNKNOWN
    }

    private GearColorReader() {
    }

    // ==================================================================
    // 稀有度：三段斜条
    // ==================================================================

    /**
     * 读一段稀有度条的裁剪图（就是面板上那三根斜条所在的小矩形）。
     *
     * <h3>为什么不用示范工程的「固定三个采样点」</h3>
     * Swift 原实现按 {@code 0.216 / 0.459 / 0.702} 三个比例取点。那是**按 iPhone 布局量出来的**；
     * 我们这台 1264×2780 上实测三根斜条在裁剪图里的比例是 {@code 0.18 / 0.42 / 0.66}
     * （2026-11-08 13:31 的「已申领小目标」面板，Turret 两根紫 + 一根灰）。
     * 照搬固定点会偏 4~10 px，第三根正好落进斜条之间的缝里 —— 结果不是读错而是读不出。
     *
     * <p>所以采样几何换成**从像素自己找斜条**：逐行找「条墨」的连续段，
     * 一行里恰好 3 段就按位置记给第 1/2/3 根。斜条是倾斜的，**逐行看**才不会把相邻两根
     * 粘成一坨（整列投影会把三根并成一根，实测确认）；逐行判定也天然不受倾斜量影响。</p>
     *
     * @param argb 裁剪图，行优先，{@code width*height} 个 ARGB 像素
     * @return {@link RarityCatalog#COMMON} / {@link RarityCatalog#RARE} /
     *         {@link RarityCatalog#VERY_RARE}；读不准（混合颜色、缺段、被遮挡）返回 {@code null}
     */
    public static String readRarity(int[] argb, int width, int height) {
        if (argb == null || width < 16 || height < 12 || argb.length < width * height) {
            return null;
        }
        // 每根斜条的颜色计数 + 出现行数
        int[][] count = new int[3][Ink.values().length];
        int[] rows = new int[3];
        final Ink[] all = Ink.values();

        for (int y = 0; y < height; y++) {
            // 找出这一行里的「条墨」连续段
            java.util.List<int[]> runs = new java.util.ArrayList<>(4);
            int x = 0;
            while (x < width) {
                if (!isBarInk(inkOf(argb[y * width + x]))) {
                    x++;
                    continue;
                }
                int start = x;
                while (x < width && isBarInk(inkOf(argb[y * width + x]))) {
                    x++;
                }
                runs.add(new int[]{start, x - 1});
            }
            // 只有恰好 3 段才算「这一行三根都在」；2 段（被裁掉一根）整行跳过。
            // 多于 3 段时取**最宽的 3 段**：实测右列的裁剪框右缘会扫进卡片分隔线的
            // 5 px 残影，那一行就成了 4 段（2026-11-08 16:11 真机回归暴露），
            // 而真正的斜条每根有 11~12 px，按宽度就能把残影筛掉。
            if (runs.size() > 3) {
                runs.sort((p, q) -> Integer.compare(q[1] - q[0], p[1] - p[0]));
                java.util.List<int[]> keep = new java.util.ArrayList<>(runs.subList(0, 3));
                keep.sort((p, q) -> Integer.compare(p[0], q[0]));
                runs = keep;
            }
            if (runs.size() != 3) {
                continue;
            }
            for (int i = 0; i < 3; i++) {
                rows[i]++;
                int[] run = runs.get(i);
                for (int px = run[0]; px <= run[1]; px++) {
                    Ink v = inkOf(argb[y * width + px]);
                    if (isBarInk(v)) {
                        count[i][v.ordinal()]++;
                    }
                }
            }
        }

        // 每根斜条至少要覆盖 40% 的行高（真机实测 38~39/72；文字边缘只有几行）
        int minRows = Math.max(4, Math.round(height * 0.4f));
        Ink[] pattern = new Ink[3];
        for (int i = 0; i < 3; i++) {
            if (rows[i] < minRows) {
                return null;
            }
            int total = 0;
            int best = -1;
            Ink dominant = Ink.UNKNOWN;
            for (int k = 0; k < all.length; k++) {
                total += count[i][k];
                if (count[i][k] > best) {
                    best = count[i][k];
                    dominant = all[k];
                }
            }
            if (total == 0 || best < total * 0.8) {
                return null;      // 一根条里混了两种墨色 → 读不准
            }
            pattern[i] = dominant;
        }

        // 三种已知图案（与示范工程一致）：
        // 绿 + 灰 + 灰 = common；紫 + 紫 + 灰 = rare；粉 + 粉 + 粉 = veryRare
        if (pattern[0] == Ink.COMMON && pattern[1] == Ink.INACTIVE
                && pattern[2] == Ink.INACTIVE) {
            return RarityCatalog.COMMON;
        }
        if (pattern[0] == Ink.RARE && pattern[1] == Ink.RARE
                && pattern[2] == Ink.INACTIVE) {
            return RarityCatalog.RARE;
        }
        if (pattern[0] == Ink.VERY_RARE && pattern[1] == Ink.VERY_RARE
                && pattern[2] == Ink.VERY_RARE) {
            return RarityCatalog.VERY_RARE;
        }
        return null;
    }

    private static boolean isBarInk(Ink v) {
        return v == Ink.COMMON || v == Ink.RARE || v == Ink.VERY_RARE || v == Ink.INACTIVE;
    }

    private static double meanCenter(java.util.List<int[]> runs) {
        double sum = 0;
        for (int[] r : runs) {
            sum += (r[0] + r[1]) / 2.0;
        }
        return sum / runs.size();
    }

    /** 单个像素的墨色分类（与 Swift 的 {@code ink(_:)} 逐条对应）。 */
    private static Ink inkOf(int p) {
        int r = (p >> 16) & 0xFF;
        int g = (p >> 8) & 0xFF;
        int b = p & 0xFF;
        int high = Math.max(r, Math.max(g, b));
        int low = Math.min(r, Math.min(g, b));
        int delta = high - low;
        if (high < 45) {
            return Ink.BACKGROUND;
        }
        if (delta < 22 && high < 160) {
            return Ink.INACTIVE;
        }
        if (high < 75 || delta * 1.0 / high < 0.25) {
            return Ink.UNKNOWN;
        }
        double hue;
        if (high == r) {
            hue = 60.0 * (g - b) / delta;
        } else if (high == g) {
            hue = 120.0 + 60.0 * (b - r) / delta;
        } else {
            hue = 240.0 + 60.0 * (r - g) / delta;
        }
        if (hue < 0) {
            hue += 360;
        }
        if (hue >= 135 && hue <= 180) {
            return Ink.COMMON;
        }
        if (hue >= 245 && hue <= 285) {
            return Ink.RARE;
        }
        if (hue >= 300 && hue <= 340) {
            return Ink.VERY_RARE;
        }
        return Ink.UNKNOWN;
    }

    // ==================================================================
    // 红字倍率：数量文本的颜色
    // ==================================================================

    /**
     * 读一个「数量文本」小框的颜色（形如 {@code x2} 的 OCR 框，**只框住这一段文字**）。
     *
     * <p>为什么不能用整行：旁边的等级 L4/L5 自己是红/粉色，会把判据污染掉。</p>
     *
     * @return {@code TRUE} 红字（命中倍率）、{@code FALSE} 白字、{@code null} 读不准
     *         （文字太暗、框里混进了等级色或光斑）
     */
    public static Boolean readQuantityColor(int[] argb, int width, int height) {
        if (argb == null || width <= 0 || height <= 0 || argb.length < width * height) {
            return null;
        }
        int ink = 0;
        int red = 0;
        int white = 0;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                int p = argb[row + x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                int high = Math.max(r, Math.max(g, b));
                // 面板底色是深蓝，文字更亮
                if (high < 90) {
                    continue;
                }
                ink++;
                int low = Math.min(r, Math.min(g, b));
                double saturation = (high - low) * 1.0 / high;
                if (saturation < 0.3) {
                    white++;
                    continue;
                }
                if (high != r || saturation < 0.5) {
                    continue;
                }
                // 纯红左右各 20° 以内
                double hue = 60.0 * (g - b) / (high - low);
                if (Math.abs(hue) <= 20) {
                    red++;
                }
            }
        }
        if (ink < 20) {
            return null;
        }
        if (red >= 0.85 * ink) {
            return Boolean.TRUE;
        }
        if (white >= 0.85 * ink) {
            return Boolean.FALSE;
        }
        return null;
    }

    // ==================================================================
    // 裁剪
    // ==================================================================

    /**
     * 从整帧取一块矩形。
     *
     * @return 裁剪后的像素数组；矩形非法或越界时返回 {@code null}
     */
    public static int[] crop(int[] frame, int frameW, int frameH,
                             int left, int top, int w, int h) {
        if (frame == null || frameW <= 0 || frameH <= 0 || w <= 0 || h <= 0) {
            return null;
        }
        if (left < 0 || top < 0 || left + w > frameW || top + h > frameH) {
            return null;
        }
        if (frame.length < frameW * frameH) {
            return null;
        }
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            System.arraycopy(frame, (top + y) * frameW + left, out, y * w, w);
        }
        return out;
    }

    /**
     * 稀有度条矩形的定位：**以数量文本框为锚点**向左量一个固定宽度。
     *
     * <h3>为什么不用固定屏幕比例</h3>
     * 示范工程用的是固定比例（面板上沿 + 行距），那是**按 iPhone 布局量出来的**；
     * 我们这台是 1264×2780，照搬过去会偏 5~10 px（实测第一根对得上、第三根落进缝里）。
     * 而「三段斜条」紧挨着数量文本的左边，用 OCR 给出的**数量框**当锚点，
     * 换分辨率、换行高都不用重新量。
     *
     * <p>尺寸仍用示范工程的比例：宽 7.4% 帧宽、高 2.6% 帧高（这正是三段斜条撑开的范围，
     * 里面还包含读取器需要的两处底色缝隙）。</p>
     *
     * @param qtyLeft   数量文本框左边
     * @param rowCenterY 数量文本框的竖直中心（斜条与数量在同一行上）
     * @return {@code {left, top, width, height}}，越界时返回 {@code null}
     */
    public static int[] rarityMeterRect(int frameW, int frameH, int qtyLeft, int rowCenterY) {
        int w = Math.max(12, Math.round(0.074f * frameW));
        int h = Math.max(10, Math.round(0.026f * frameH));
        int left = qtyLeft - w;
        int top = rowCenterY - h / 2;
        if (left < 0 || top < 0 || left + w > frameW || top + h > frameH) {
            return null;
        }
        return new int[]{left, top, w, h};
    }

    /**
     * 稀有度条矩形的**兜底定位**：按列几何算，不用数量文本框。
     *
     * <h3>什么时候需要它</h3>
     * ML Kit 常把「图标噪声 + 等级 + 数量」粘成一段（实测 {@code 四L3x1}、{@code 深1/x1}、
     * {@code L5x1共振器}），这时拿不到干净的数量文本框，也就没有锚点。
     *
     * <h3>为什么按列几何还敢用</h3>
     * 面板卡片本身是**固定布局**：实测左列的斜条落在帧宽 13.2%~17.6%，
     * 右列落在 59.1%~64.4%（1264 宽）。示范工程给的比例是 {@code 0.123 + 列×0.465}，
     * 在这台机器上和实测几乎重合（差 4~12 px），而裁剪框有 94 px 宽、斜条只占 55 px，
     * 两侧各有约 20 px 余量，所以偏几像素不影响「三根都在框里」。
     *
     * @param column 0 = 左列，1 = 右列
     */
    public static int[] rarityMeterRectByColumn(int frameW, int frameH, int column, int rowCenterY) {
        int w = Math.max(12, Math.round(0.074f * frameW));
        int h = Math.max(10, Math.round(0.026f * frameH));
        int left = Math.round((0.123f + column * 0.465f) * frameW);
        int top = rowCenterY - h / 2;
        if (left < 0 || top < 0 || left + w > frameW || top + h > frameH) {
            return null;
        }
        return new int[]{left, top, w, h};
    }
}
