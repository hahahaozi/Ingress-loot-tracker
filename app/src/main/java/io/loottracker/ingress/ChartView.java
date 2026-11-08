package io.loottracker.ingress;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

/**
 * 统计图表控件（M4.5）：竖柱状图 + 横向条形图，**不引第三方库**。
 *
 * <h3>为什么自己画</h3>
 * 这类图只有「按值算高度/宽度」一件事，引一个图表库要带上几 MB 和一套 API，
 * 而这个 App 的包体已经很敏感（ML Kit 中文模型占大头）。自绘 200 行就够，
 * 还能精确套用 App 的配色与稀有度颜色。
 *
 * <h3>数据从哪来</h3>
 * 只吃 {@link ChartSeries}（纯 Java）。所有刻度和比例都在那边算好并离线验证过，
 * 这里只负责把 0~1 的 {@link ChartSeries#ratio} 映射成像素——**本类不做除法**，
 * 避免出现「图看起来正常但读数不对」。
 */
public final class ChartView extends View {

    private static final int COLOR_AXIS = 0xFFD8D8E0;
    private static final int COLOR_TEXT = 0xFF5A5A66;
    private static final int COLOR_BAR = 0xFF7E6BD9;
    private static final int COLOR_BAR_DIM = 0xFFC9C2EA;

    private ChartSeries series;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    /** 行高（横向图）与柱间距，按密度换算。 */
    private final float dp1;

    public ChartView(Context context) {
        this(context, null);
    }

    public ChartView(Context context, AttributeSet attrs) {
        super(context, attrs);
        dp1 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1,
                context.getResources().getDisplayMetrics());
        textPaint.setColor(COLOR_TEXT);
        textPaint.setTextSize(11 * dp1);
        paint.setColor(COLOR_BAR);
    }

    public void setSeries(ChartSeries series) {
        this.series = series;
        requestLayout();
        invalidate();
    }

    public ChartSeries getSeries() {
        return series;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = resolveSize((int) (280 * dp1), widthMeasureSpec);
        int want;
        if (series == null || series.isEmpty()) {
            want = (int) (56 * dp1);
        } else if (series.horizontal) {
            // 横条：每条 30dp，加标题/留白
            want = (int) ((series.bars.size() * 30 + 16) * dp1);
        } else {
            want = (int) (170 * dp1);
        }
        setMeasuredDimension(width, resolveSize(want, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (series == null || series.isEmpty() || series.total() <= 0) {
            paint.setColor(COLOR_TEXT);
            canvas.drawText("（这个范围内没有数据）", 8 * dp1, getHeight() / 2f, textPaint);
            return;
        }
        if (series.horizontal) {
            drawHorizontal(canvas);
        } else {
            drawVertical(canvas);
        }
    }

    // ------------------------------------------------------------------
    // 竖向柱状图（日期趋势）
    // ------------------------------------------------------------------

    private void drawVertical(Canvas canvas) {
        final float w = getWidth();
        final float h = getHeight();
        final float leftGutter = 34 * dp1;     // y 轴刻度文字
        final float bottomGutter = 18 * dp1;   // x 轴标签
        final float topPad = 10 * dp1;

        float plotLeft = leftGutter;
        float plotRight = w - 6 * dp1;
        float plotTop = topPad;
        float plotBottom = h - bottomGutter;
        if (plotRight <= plotLeft || plotBottom <= plotTop) {
            return;
        }

        // 网格线 + y 轴刻度（0 / 半 / 满）
        String[] ticks = series.axisTicks();
        paint.setStrokeWidth(1);
        for (int i = 0; i < ticks.length; i++) {
            float y = plotBottom - (plotBottom - plotTop) * (i / (float) (ticks.length - 1));
            paint.setColor(COLOR_AXIS);
            canvas.drawLine(plotLeft, y, plotRight, y, paint);
            paint.setColor(COLOR_TEXT);
            float tw = textPaint.measureText(ticks[i]);
            canvas.drawText(ticks[i], plotLeft - 4 * dp1 - tw, y + 4 * dp1, textPaint);
        }

        int n = series.bars.size();
        float slot = (plotRight - plotLeft) / n;
        float barW = Math.max(3 * dp1, slot * 0.62f);
        // 标签抽稀按**像素**算：主题字体/大字号下同一个「7 天」也可能挤成一团
        float widest = 0;
        for (ChartSeries.Bar b : series.bars) {
            widest = Math.max(widest, textPaint.measureText(b.label));
        }
        int step = ChartSeries.labelStep(widest, slot);
        for (int i = 0; i < n; i++) {
            ChartSeries.Bar b = series.bars.get(i);
            float cx = plotLeft + slot * (i + 0.5f);
            float ratio = (float) series.ratio(b.value);
            float barH = (plotBottom - plotTop) * ratio;
            paint.setColor(barColor(b));
            if (barH >= 1) {
                rect.set(cx - barW / 2, plotBottom - barH, cx + barW / 2, plotBottom);
                canvas.drawRoundRect(rect, 3 * dp1, 3 * dp1, paint);
            }
            // 数值写在柱顶（柱太矮就不写，避免糊成一片）
            if (b.value > 0 && barH > 14 * dp1) {
                paint.setColor(COLOR_TEXT);
                String v = ChartSeries.fmt(b.value);
                float tw = textPaint.measureText(v);
                canvas.drawText(v, cx - tw / 2, plotBottom - barH - 3 * dp1, textPaint);
            }
            // 横轴标签抽稀（步长按宽度算）
            if (ChartSeries.showLabelAt(i, n, step)) {
                paint.setColor(COLOR_TEXT);
                String label = b.label;
                float tw = textPaint.measureText(label);
                canvas.drawText(label, cx - tw / 2, plotBottom + 13 * dp1, textPaint);
            }
        }
    }

    // ------------------------------------------------------------------
    // 横向条形图（物品 Top N / 稀有度占比 / 门等级）
    // ------------------------------------------------------------------

    private void drawHorizontal(Canvas canvas) {
        final float w = getWidth();
        final float h = getHeight();
        final float labelW = 96 * dp1;      // 左侧标签
        final float valueW = 46 * dp1;      // 右侧数值
        final float rowH = 30 * dp1;
        final float barH = 16 * dp1;
        final float padTop = 8 * dp1;

        float barLeft = labelW;
        float barRight = w - valueW;
        if (barRight <= barLeft) {
            return;
        }
        int n = series.bars.size();
        for (int i = 0; i < n; i++) {
            ChartSeries.Bar b = series.bars.get(i);
            float cy = padTop + rowH * i + rowH / 2f;
            if (cy + barH > h) {
                break;
            }
            // 标签（长了就截断加省略号）
            paint.setColor(COLOR_TEXT);
            String label = ellipsize(b.label, labelW - 8 * dp1);
            canvas.drawText(label, 4 * dp1, cy + 4 * dp1, textPaint);

            // 轨道（让「很短」和「没有」区分开）
            paint.setColor(COLOR_BAR_DIM);
            rect.set(barLeft, cy - barH / 2, barRight, cy + barH / 2);
            canvas.drawRoundRect(rect, barH / 2, barH / 2, paint);

            // 实际值
            float ratio = (float) series.ratio(b.value);
            float right = barLeft + (barRight - barLeft) * ratio;
            if (right > barLeft + 1) {
                paint.setColor(barColor(b));
                rect.set(barLeft, cy - barH / 2, right, cy + barH / 2);
                canvas.drawRoundRect(rect, barH / 2, barH / 2, paint);
            }

            // 数值
            paint.setColor(COLOR_TEXT);
            String v = ChartSeries.fmt(b.value) + series.unit;
            canvas.drawText(v, barRight + 6 * dp1, cy + 4 * dp1, textPaint);
        }
    }

    // ------------------------------------------------------------------

    /** 稀有度用固定色（与游戏里斜条同色系），其它用主题紫。 */
    private static int barColor(ChartSeries.Bar b) {
        if (b.colorKey == null) {
            return COLOR_BAR;
        }
        switch (b.colorKey) {
            case RarityCatalog.COMMON:
                return 0xFF35C08A;      // 绿
            case RarityCatalog.RARE:
                return 0xFF9B7BE8;      // 紫
            case RarityCatalog.VERY_RARE:
                return 0xFFE86FB4;      // 粉
            case RarityCatalog.UNREADABLE:
                return 0xFF9A9AA6;      // 灰
            default:
                return 0xFFCFCBE3;      // 无稀有度（不适用）
        }
    }

    /** 按像素宽度截断并加省略号。 */
    private String ellipsize(String s, float maxWidth) {
        if (s == null) {
            return "";
        }
        if (textPaint.measureText(s) <= maxWidth) {
            return s;
        }
        String ell = "…";
        for (int i = s.length() - 1; i > 0; i--) {
            String cut = s.substring(0, i) + ell;
            if (textPaint.measureText(cut) <= maxWidth) {
                return cut;
            }
        }
        return ell;
    }

    /** 供空状态用：全零也算「没有数据」。 */
    static boolean meaningless(ChartSeries s) {
        return s == null || s.isEmpty() || s.total() <= 0;
    }
}
