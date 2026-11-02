package io.loottracker.ingress;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Log;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ML Kit 端侧文字识别封装（中文模型，同时识别拉丁字母）。
 *
 * <p>为什么只用中文模型：ML Kit 的中文识别器本身支持中文 + 拉丁字符，一个模型覆盖简中与英文界面，
 * 比同时挂中英两个 bundled 模型省一半包体。若后续英文准确率不达标，再补
 * {@code com.google.mlkit:text-recognition} 做语言二选。</p>
 *
 * <p>全部推理在端上完成，图片不出设备。</p>
 */
public final class ProbeOcr {

    private static final String TAG = "M0_PROBE";

    /** 单行识别结果（带包围盒，方便后续按 ROI 过滤）。 */
    public static final class Line {
        public final String text;
        public final Rect box;
        public final float confidence;

        Line(String text, Rect box, float confidence) {
            this.text = text;
            this.box = box;
            this.confidence = confidence;
        }
    }

    /** 一次识别的完整结果。 */
    public static final class Result {
        public final String text;
        public final int blocks;
        public final int lines;
        public final int chars;
        public final long costMs;
        public final List<Line> lineList;

        Result(String text, int blocks, List<Line> lineList, long costMs) {
            this(text, blocks, lineList, costMs, lineList.size());
        }

        Result(String text, int blocks, List<Line> lineList, long costMs, int lineCount) {
            this.text = text == null ? "" : text;
            this.blocks = blocks;
            this.lineList = Collections.unmodifiableList(lineList);
            this.lines = lineCount;
            this.chars = this.text.length();
            this.costMs = costMs;
        }

        /** 多区域 OCR 的合并结果（没有行包围盒，只有文本与统计）。 */
        public static Result combined(String text, int lines, long costMs) {
            return new Result(text, 0, new ArrayList<>(), costMs, lines);
        }

        /** 单行摘要，写日志用。 */
        public String brief() {
            StringBuilder sb = new StringBuilder();
            sb.append("lines=").append(lines).append(" chars=").append(chars)
                    .append(" cost=").append(costMs).append("ms");
            if (!lineList.isEmpty()) {
                sb.append(" first=\"").append(lineList.get(0).text).append('"');
            }
            return sb.toString();
        }
    }

    /** 识别回调；成功/失败都在主线程回调。 */
    public interface Callback {
        void onDone(Result result);

        void onError(Throwable t);
    }

    private static final ProbeOcr INSTANCE = new ProbeOcr();

    public static ProbeOcr get() {
        return INSTANCE;
    }

    private final TextRecognizer recognizer;

    private ProbeOcr() {
        recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
    }

    /**
     * 对一张 Bitmap 做文字识别。
     *
     * <p>注意：Bitmap 的所有权仍在调用方，回调返回后再 {@code recycle()}，本类不回收。</p>
     */
    public void recognize(final Bitmap bitmap, final int rotationDegrees, final Callback callback) {
        if (bitmap == null || bitmap.isRecycled()) {
            callback.onError(new IllegalArgumentException("bitmap 为空或已回收"));
            return;
        }
        final long startMs = SystemClock.elapsedRealtime();
        try {
            InputImage image = InputImage.fromBitmap(bitmap, rotationDegrees);
            recognizer.process(image)
                    .addOnSuccessListener(text -> {
                        long cost = SystemClock.elapsedRealtime() - startMs;
                        try {
                            callback.onDone(toResult(text, cost));
                        } catch (Throwable t) {
                            callback.onError(t);
                        }
                    })
                    .addOnFailureListener(t -> {
                        Log.w(TAG, "mlkit recognize failed", t);
                        callback.onError(t);
                    });
        } catch (Throwable t) {
            callback.onError(t);
        }
    }

    private static Result toResult(Text text, long costMs) {
        List<Line> out = new ArrayList<>();
        int blocks = 0;
        for (Text.TextBlock block : text.getTextBlocks()) {
            blocks++;
            for (Text.Line line : block.getLines()) {
                String s = line.getText();
                if (s == null || s.trim().isEmpty()) {
                    continue;
                }
                Float conf = line.getConfidence();
                out.add(new Line(s, line.getBoundingBox(), conf == null ? -1f : conf));
            }
        }
        return new Result(text.getText(), blocks, out, costMs);
    }

    /** 释放底层识别器（进程退出前调用；探针里通常不需要）。 */
    public void close() {
        try {
            recognizer.close();
        } catch (Throwable t) {
            Log.w(TAG, "recognizer close failed", t);
        }
    }
}
