package io.loottracker.ingress;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 画符板（M2-E）：画 11 节点格点，能显示一个画符，也能让用户在上面画。
 *
 * <p>归一化坐标来自 {@link GlyphGrid}（实测几何），绘制时等比映射到正方形区域，
 * 所以换分辨率不影响形状比例。</p>
 *
 * <p>用户笔画会被**吸附到最近节点**：屏幕上的手指轨迹不可能精确经过格点，
 * 而识别键是「节点对集合」，所以必须先离散化。</p>
 */
public final class GlyphBoardView extends View {

    /** 笔画结束回调。 */
    public interface OnStrokeListener {
        /** @param nodes 吸附后的节点序列；@param matched 识别到的名字（没识别出为 null） */
        void onStrokeFinished(int[] nodes, String matched);
    }

    /** 吸附半径（归一化单位）。 */
    private static final float SNAP_RADIUS = 0.13f;

    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotActivePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shapePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path shapePath = new Path();
    private final Path strokePath = new Path();
    private final List<PointF> touchPoints = new ArrayList<>();
    private final List<Integer> snappedNodes = new ArrayList<>();

    private GlyphTable table;
    private int[] shapeNodes;
    private boolean interactive;
    private OnStrokeListener listener;

    public GlyphBoardView(Context context) {
        super(context);
        dotPaint.setColor(Color.parseColor("#9AA4B2"));
        dotPaint.setStyle(Paint.Style.FILL);
        dotActivePaint.setColor(Color.parseColor("#4C8DFF"));
        dotActivePaint.setStyle(Paint.Style.FILL);
        shapePaint.setColor(Color.parseColor("#E8EAF0"));
        shapePaint.setStyle(Paint.Style.STROKE);
        shapePaint.setStrokeWidth(dp(4));
        shapePaint.setStrokeCap(Paint.Cap.ROUND);
        shapePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setColor(Color.parseColor("#FFD166"));
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(5));
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        labelPaint.setColor(Color.parseColor("#6B7280"));
        labelPaint.setTextSize(dp(10));
        labelPaint.setTextAlign(Paint.Align.CENTER);
    }

    /** 设置题库（可为 null）。 */
    public void setTable(GlyphTable table) {
        this.table = table;
    }

    /** 显示某个画符（null = 只显示格点）。 */
    public void setShape(int[] nodes) {
        this.shapeNodes = nodes;
        buildShapePath();
        invalidate();
    }

    /** 是否接受触摸绘制。 */
    public void setInteractive(boolean interactive) {
        this.interactive = interactive;
        clearStroke();
    }

    public void setOnStrokeListener(OnStrokeListener listener) {
        this.listener = listener;
    }

    /** 清空用户笔画。 */
    public void clearStroke() {
        touchPoints.clear();
        snappedNodes.clear();
        strokePath.reset();
        invalidate();
    }

    /** 当前笔画吸附出的节点序列（用于「识别：」提示）。 */
    public int[] getSnappedNodes() {
        int[] out = new int[snappedNodes.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = snappedNodes.get(i);
        }
        return out;
    }

    /** 当前笔画的识别结果。 */
    public String recognize() {
        if (table == null || snappedNodes.isEmpty()) {
            return null;
        }
        Set<String> edges = new LinkedHashSet<>();
        for (int i = 0; i + 1 < snappedNodes.size(); i++) {
            int a = snappedNodes.get(i);
            int b = snappedNodes.get(i + 1);
            edges.add(Math.min(a, b) + "-" + Math.max(a, b));
        }
        return table.match(edges);
    }

    private void buildShapePath() {
        shapePath.reset();
        if (shapeNodes == null || shapeNodes.length < 2) {
            return;
        }
        float[] p = boardPoint(shapeNodes[0]);
        shapePath.moveTo(p[0], p[1]);
        for (int i = 1; i < shapeNodes.length; i++) {
            float[] q = boardPoint(shapeNodes[i]);
            shapePath.lineTo(q[0], q[1]);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float left = boardLeft();
        float top = boardTop();
        float size = boardSize();

        // 格点
        for (int n = 0; n < GlyphGrid.NODE_COUNT; n++) {
            float[] p = boardPoint(n);
            boolean active = snappedNodes.contains(n);
            canvas.drawCircle(p[0], p[1], dp(active ? 7 : 4), active ? dotActivePaint : dotPaint);
        }

        // 目标形状
        if (shapeNodes != null && shapeNodes.length >= 2) {
            canvas.drawPath(shapePath, shapePaint);
        }

        // 用户笔画
        if (!touchPoints.isEmpty()) {
            canvas.drawPath(strokePath, strokePaint);
        }

        // 节点编号（左下角小字，方便自查）
        for (int n = 0; n < GlyphGrid.NODE_COUNT; n++) {
            float[] p = boardPoint(n);
            canvas.drawText(String.valueOf(GlyphGrid.charOf(n)), p[0], p[1] - dp(9), labelPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!interactive) {
            return super.onTouchEvent(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // 关键：画板在 ScrollView 里，竖直方向的笔画会被 ScrollView 当成滚动抢走，
                // 表现为「画了没反应」。按下时先禁止父容器拦截，抬手再放开。
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                clearStroke();
                addPoint(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                addPoint(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                addPoint(event.getX(), event.getY());
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                if (listener != null) {
                    listener.onStrokeFinished(getSnappedNodes(), recognize());
                }
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void addPoint(float x, float y) {
        float size = boardSize();
        if (size <= 0) {
            return;
        }
        float nx = (x - boardLeft()) / size;
        float ny = (y - boardTop()) / size;
        if (nx < -0.1f || nx > 1.1f || ny < -0.1f || ny > 1.1f) {
            return;
        }
        touchPoints.add(new PointF(x, y));
        if (strokePath.isEmpty()) {
            strokePath.moveTo(x, y);
        } else {
            strokePath.lineTo(x, y);
        }
        // 吸附：只有真的接近某个节点才记一笔，避免轨迹噪声产生假节点
        int node = GlyphGrid.nearestNode(nx, ny, SNAP_RADIUS);
        if (node >= 0 && (snappedNodes.isEmpty() || snappedNodes.get(snappedNodes.size() - 1) != node)) {
            snappedNodes.add(node);
        }
        invalidate();
    }

    private float boardSize() {
        // 0.86 而不是 0.92：留出更大的内边距，保证顶点节点不会贴着视图边缘（实测被标题栏压住过）
        return Math.min(getWidth(), getHeight()) * 0.86f;
    }

    private float boardLeft() {
        return (getWidth() - boardSize()) / 2f;
    }

    private float boardTop() {
        return (getHeight() - boardSize()) / 2f;
    }

    private float[] boardPoint(int node) {
        return new float[]{
                boardLeft() + (float) GlyphGrid.POS[node][0] * boardSize(),
                boardTop() + (float) GlyphGrid.POS[node][1] * boardSize()};
    }

    private float dp(int v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
