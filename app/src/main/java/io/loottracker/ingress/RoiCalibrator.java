package io.loottracker.ingress;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 面板 ROI 自校准（M1-6）：在整屏截图里找出掉落面板，输出可直接落库的分区 ROI。
 *
 * <h3>为什么要重写（v1 → v2）</h3>
 * 原 {@code scripts/autocalibrate-roi.ps1} 的做法是「扫固定高度的横带，数 {@code L\d}/{@code x\d} 密度」。
 * 移植到 App 后实测发现它会**漂移**：在无人机面板帧上选中的带是 {@code 0.340–0.500}，
 * 而真实面板在 {@code 0.302–0.465}——带子往下载，**把标题「奖励物品:」切掉了**。
 * 结果再用该 ROI 跑 OCR，{@code [roi1]} 里出现的是物品文本，BONUS 面板会被误判成 BASE。
 *
 * <h3>v2 的做法</h3>
 * 固定高度的带子本身就会把「找面板」和「定边界」混在一起，所以改成**一次宽窗 OCR + 行包围盒**：
 * <ol>
 *   <li>对纵向 {@code [0.18, 0.62]} 的宽窗做一次 OCR，**拿到每行的包围盒**；</li>
 *   <li>挑出「物品行」（{@code L\d[x×]\d} 或 {@code x\d}），按 y 聚成块；</li>
 *   <li>取物品行最多的一块，用**真实行框**算出面板上下边界（不再靠带宽猜）；</li>
 *   <li>在物品块上方找标题行（{@code 奖励物品:} / 门名），找不到就按 M0 标定的几何留出标题高度；</li>
 *   <li>**自校验**：用派生出的 ROI 再 OCR 一次，要求两列里至少出现 1 条物品行，否则外扩重试一次。</li>
 * </ol>
 *
 * <p>宽窗 OCR 会把左右两列粘在一行（M0 已知），但校准时只需要 **y 坐标**，不受影响。</p>
 */
public final class RoiCalibrator {

    private static final String TAG = "M0_PROBE";

    /** 物品行：{@code L6x3 共振器} / {@code x1 Portal Key}。 */
    private static final Pattern P_ITEM_LINE =
            Pattern.compile("(?i)(?:^|\\s)L\\s*\\d\\s*[x×]\\s*\\d|(?:^|\\s)[x×]\\s*\\d");
    /** 奖励面板标题。 */
    private static final Pattern P_BONUS_TITLE =
            Pattern.compile("奖励物品|获得物品|gained|bonus", Pattern.CASE_INSENSITIVE);
    /** 小目标面板标题（不是 hack 面板）。 */
    private static final Pattern P_BOUNTY_TITLE =
            Pattern.compile("已申领|小目标|bounty", Pattern.CASE_INSENSITIVE);

    /** 宽窗 OCR 的纵向范围（占屏高比例）。 */
    private static final double WINDOW_TOP = 0.18;
    private static final double WINDOW_BOTTOM = 0.62;
    /** 标题在物品块上方时，标题高度的兜底值（M0 标定：约 4.4% 屏高）。 */
    private static final double TITLE_HEIGHT_FALLBACK = 0.050;
    /** 物品块内判定「同一行组」的最大行间距（屏高比例）。 */
    private static final double ROW_GAP = 0.030;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private RoiCalibrator() {
    }

    /** 校准结果。 */
    public static final class Result {
        public boolean ok;
        /** 可直接喂给探针的分区 ROI（标题 + 左列 + 右列 + 底部条）。 */
        public String roiSpec = "";
        public String error = "";

        /** 诊断信息。 */
        public int itemLines;
        public double itemTop;
        public double itemBottom;
        public double titleTop;
        public double titleBottom;
        public boolean titleDetected;
        public String titleText = "";
        public boolean validated;
        public String warning = "";

        public String summary() {
            if (!ok) {
                return "校准失败：" + error;
            }
            return String.format(Locale.US,
                    "面板 %.3f–%.3f（物品行 %d），标题 %.3f–%.3f%s\n校验：%s\nroiSpec = %s",
                    itemTop, itemBottom, itemLines, titleTop, titleBottom,
                    titleDetected ? "（识别到「" + titleText + "」）" : "（未识别到标题文本，按几何推算）",
                    validated ? "通过" : "未通过",
                    roiSpec);
        }
    }

    /** 回调（主线程）。 */
    public interface Callback {
        void onDone(Result result);

        void onError(Throwable t);
    }

    /** 用一张整屏截图做校准；调用方负责 {@code recycle()} 传进来的 bitmap。 */
    public static void calibrate(final Bitmap screen, final Callback callback) {
        if (screen == null || screen.isRecycled()) {
            callback.onError(new IllegalArgumentException("截图为空"));
            return;
        }
        int top = (int) Math.round(WINDOW_TOP * screen.getHeight());
        int bottom = (int) Math.round(WINDOW_BOTTOM * screen.getHeight());
        top = Math.max(0, Math.min(screen.getHeight() - 8, top));
        bottom = Math.max(top + 8, Math.min(screen.getHeight(), bottom));

        Bitmap crop;
        try {
            crop = Bitmap.createBitmap(screen, 0, top, screen.getWidth(), bottom - top);
        } catch (Throwable t) {
            callback.onError(t);
            return;
        }
        final int cropTop = top;
        final int cropHeight = bottom - top;
        ProbeOcr.get().recognize(crop, 0, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result ocr) {
                recycle(crop);
                Result r;
                try {
                    r = analyze(ocr, cropTop, cropHeight, screen.getHeight());
                } catch (Throwable t) {
                    recycle(crop);
                    callback.onError(t);
                    return;
                }
                final Result result = r;
                // 自校验：用派生 ROI 再 OCR 一次，确认两列真能读到物品行
                if (!result.ok) {
                    MAIN.post(() -> callback.onDone(result));
                    return;
                }
                verify(screen, result, new VerifyCallback() {
                    @Override
                    public void onVerified(boolean pass) {
                        result.validated = pass;
                        if (!pass) {
                            // 外扩一次再试（宁可多切一点，也不要切掉最后一行——ADR-014）
                            result.roiSpec = widen(result.roiSpec);
                            verify(screen, result, pass2 -> {
                                result.validated = pass2;
                                if (!pass2) {
                                    result.warning = "两列 OCR 未验证到物品行，ROI 可能不准";
                                }
                                MAIN.post(() -> callback.onDone(result));
                            });
                            return;
                        }
                        MAIN.post(() -> callback.onDone(result));
                    }
                });
            }

            @Override
            public void onError(Throwable t) {
                recycle(crop);
                callback.onError(t);
            }
        });
    }

    /** 从一次宽窗 OCR 的结果里算出面板几何与 ROI。 */
    static Result analyze(ProbeOcr.Result ocr, int cropTopPx, int cropHeightPx, int screenHeightPx) {
        Result r = new Result();
        if (ocr == null || ocr.lineList.isEmpty()) {
            r.ok = false;
            r.error = "宽窗里没有任何文字——这张截图可能不是面板画面";
            return r;
        }
        // 1) 收集物品行（转成屏幕绝对比例）
        List<int[]> itemBoxes = new ArrayList<>(); // [topPx, bottomPx]
        List<String> itemTexts = new ArrayList<>();
        for (ProbeOcr.Line line : ocr.lineList) {
            if (line.box == null || line.text == null) {
                continue;
            }
            if (!P_ITEM_LINE.matcher(line.text.trim()).find()) {
                continue;
            }
            if (P_BOUNTY_TITLE.matcher(line.text).find()) {
                continue;
            }
            itemBoxes.add(new int[]{cropTopPx + line.box.top, cropTopPx + line.box.bottom});
            itemTexts.add(line.text.trim());
        }
        if (itemBoxes.isEmpty()) {
            r.ok = false;
            r.error = "宽窗里没找到物品行（L<数字>x<数字> 或 x<数字>）";
            return r;
        }

        // 2) 按 y 聚块，取物品行最多的一块
        itemBoxes.sort((a, b) -> Integer.compare(a[0], b[0]));
        int bestStart = 0;
        int bestCount = 0;
        int start = 0;
        for (int i = 1; i <= itemBoxes.size(); i++) {
            boolean newGroup = i == itemBoxes.size()
                    || (itemBoxes.get(i)[0] - itemBoxes.get(i - 1)[1]) > ROW_GAP * screenHeightPx;
            if (newGroup) {
                int count = i - start;
                if (count > bestCount) {
                    bestCount = count;
                    bestStart = start;
                }
                start = i;
            }
        }
        int groupTop = Integer.MAX_VALUE;
        int groupBottom = 0;
        for (int i = bestStart; i < bestStart + bestCount; i++) {
            groupTop = Math.min(groupTop, itemBoxes.get(i)[0]);
            groupBottom = Math.max(groupBottom, itemBoxes.get(i)[1]);
        }
        r.itemLines = bestCount;
        r.itemTop = (double) groupTop / screenHeightPx;
        r.itemBottom = (double) groupBottom / screenHeightPx;

        // 3) 在物品块上方找标题行
        double titleCeil = r.itemTop;
        double titleFloor = Math.max(0, r.itemTop - 0.10);
        int titleTopPx = -1;
        int titleBottomPx = -1;
        String titleText = "";
        for (ProbeOcr.Line line : ocr.lineList) {
            if (line.box == null || line.text == null) {
                continue;
            }
            int absTop = cropTopPx + line.box.top;
            int absBottom = cropTopPx + line.box.bottom;
            double absTopPct = (double) absTop / screenHeightPx;
            if (absTopPct < titleFloor || absBottom > groupTop + 2) {
                continue;
            }
            String t = line.text.trim();
            if (t.isEmpty()) {
                continue;
            }
            // 标题行优先：奖励物品/门名。数字行（时间、距离、AP/XM）要排除。
            if (t.matches("^[\\d\\s.,:/-]+.*") || P_ITEM_LINE.matcher(t).find()) {
                continue;
            }
            if (P_BONUS_TITLE.matcher(t).find() || P_BOUNTY_TITLE.matcher(t).find()) {
                titleTopPx = absTop;
                titleBottomPx = absBottom;
                titleText = t;
                break;
            }
            // 候选门名：取离物品块最近的一条
            if (titleTopPx < 0 || absBottom > titleBottomPx) {
                titleTopPx = absTop;
                titleBottomPx = absBottom;
                titleText = t;
            }
        }
        if (titleTopPx > 0) {
            r.titleDetected = true;
            r.titleTop = (double) Math.max(0, titleTopPx - (int) (0.004 * screenHeightPx)) / screenHeightPx;
            r.titleBottom = (double) titleBottomPx / screenHeightPx;
            r.titleText = titleText;
        } else {
            // 没识别到标题文本：按 M0 标定的几何留出标题高度
            r.titleDetected = false;
            r.titleBottom = r.itemTop;
            r.titleTop = Math.max(0, r.itemTop - TITLE_HEIGHT_FALLBACK);
        }
        // 标题区下边界不能越过物品区起点
        r.titleBottom = Math.min(r.titleBottom + 0.004, r.itemTop);

        // 4) 派生 ROI（ADR-014：下边界外扩 1.2%，避免切掉 3 行面板最后一行）
        r.roiSpec = buildSpec(r.titleTop, r.titleBottom, r.itemTop - 0.004, r.itemBottom + 0.012);
        r.ok = r.itemBottom > r.itemTop;
        if (!r.ok) {
            r.error = "面板上下边界异常";
        }
        return r;
    }

    /** 用派生 ROI 做一次自校验 OCR：两列里至少要出现 1 条物品行。 */
    private static void verify(Bitmap screen, Result r, final VerifyCallback cb) {
        List<float[]> rects = parseSpec(r.roiSpec);
        if (rects.size() < 3) {
            cb.onVerified(false);
            return;
        }
        final StringBuilder acc = new StringBuilder();
        // 只跑左列与右列（索引 1、2）：标题区本来就可能有、也可能没有文字；
        // 底部条是给无人机判定用的，不参与面板校验。
        recognizeSeq(screen, rects, new int[]{1, 2}, 0, acc, new TextCallback() {
            @Override
            public void onText(String text) {
                int hits = 0;
                for (String line : text.split("\\r?\\n")) {
                    if (P_ITEM_LINE.matcher(line.trim()).find()) {
                        hits++;
                    }
                }
                cb.onVerified(hits > 0);
            }
        });
    }

    /** 校验回调。 */
    private interface VerifyCallback {
        void onVerified(boolean pass);
    }

    /** 文本收集回调。 */
    private interface TextCallback {
        void onText(String text);
    }

    private static void recognizeSeq(final Bitmap screen, final List<float[]> rects, final int[] order,
                                     final int i, final StringBuilder acc, final TextCallback cb) {
        if (i >= order.length) {
            cb.onText(acc.toString());
            return;
        }
        int idx = order[i];
        if (idx >= rects.size()) {
            recognizeSeq(screen, rects, order, i + 1, acc, cb);
            return;
        }
        float[] f = rects.get(idx);
        Bitmap crop = null;
        try {
            int l = (int) (f[0] * screen.getWidth());
            int t = (int) (f[1] * screen.getHeight());
            int rr = (int) (f[2] * screen.getWidth());
            int b = (int) (f[3] * screen.getHeight());
            l = Math.max(0, Math.min(screen.getWidth() - 2, l));
            t = Math.max(0, Math.min(screen.getHeight() - 2, t));
            rr = Math.max(l + 2, Math.min(screen.getWidth(), rr));
            b = Math.max(t + 2, Math.min(screen.getHeight(), b));
            crop = Bitmap.createBitmap(screen, l, t, rr - l, b - t);
        } catch (Throwable e) {
            recognizeSeq(screen, rects, order, i + 1, acc, cb);
            return;
        }
        final Bitmap toRecycle = crop;
        ProbeOcr.get().recognize(crop, 0, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result result) {
                acc.append(result.text).append('\n');
                recycle(toRecycle);
                recognizeSeq(screen, rects, order, i + 1, acc, cb);
            }

            @Override
            public void onError(Throwable t) {
                recycle(toRecycle);
                recognizeSeq(screen, rects, order, i + 1, acc, cb);
            }
        });
    }

    /** 外扩一次：上下各放宽 2%。 */
    static String widen(String spec) {
        List<float[]> rects = parseSpec(spec);
        if (rects.size() < 4) {
            return spec;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rects.size(); i++) {
            float[] f = rects.get(i);
            float t = f[1];
            float b = f[3];
            if (i < 3) { // 只外扩标题与两列，底部条固定
                t = Math.max(0f, t - 0.02f);
                b = Math.min(1f, b + 0.02f);
            }
            if (i > 0) {
                sb.append(';');
            }
            sb.append(String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f", f[0], t, f[2], b));
        }
        return sb.toString();
    }

    private static String buildSpec(double titleTop, double titleBottom, double itemsTop, double itemsBottom) {
        return String.format(Locale.US,
                "0.200,%.4f,0.800,%.4f;0.055,%.4f,0.487,%.4f;0.518,%.4f,0.940,%.4f;"
                        + "0.020,0.800,0.980,1.000",
                titleTop, titleBottom, itemsTop, itemsBottom, itemsTop, itemsBottom);
    }

    /** {@code "l,t,r,b;..."} → 矩形列表。 */
    static List<float[]> parseSpec(String spec) {
        List<float[]> out = new ArrayList<>();
        if (spec == null || spec.trim().isEmpty()) {
            return out;
        }
        for (String part : spec.split(";")) {
            String[] nums = part.trim().split(",");
            if (nums.length != 4) {
                continue;
            }
            try {
                out.add(new float[]{
                        Float.parseFloat(nums[0].trim()), Float.parseFloat(nums[1].trim()),
                        Float.parseFloat(nums[2].trim()), Float.parseFloat(nums[3].trim())});
            } catch (NumberFormatException e) {
                Log.w(TAG, "roi 解析失败: " + part);
            }
        }
        return out;
    }

    private static void recycle(Bitmap b) {
        if (b != null && !b.isRecycled()) {
            try {
                b.recycle();
            } catch (Throwable ignored) {
                // 回收失败不影响结果
            }
        }
    }
}
