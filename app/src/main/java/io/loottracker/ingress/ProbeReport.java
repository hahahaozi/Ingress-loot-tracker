package io.loottracker.ingress;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 探针报告：把 {@link ProbeState} 快照 + 设备信息 + 时间戳拼成合法 JSON 并落盘。
 *
 * <p>职责边界：只做「读快照 → 拼字符串 → 写文件」，不抓屏、不碰 UI。手写 JSON 是为了
 * 不引第三方库（本工程零依赖）；字符串值统一过 {@link #escape(String)} 转义，
 * float 统一走 {@link #num(float)}，NaN/Infinity 输出 null 以保证 JSON 合法。</p>
 *
 * <p>输出位置：{@code <external-files>/probe/probe-report.json}，同时用
 * {@code Log.i("M0_PROBE", json)} 打一条完整日志，方便 {@code adb logcat -s M0_PROBE} 抓取。</p>
 */
public final class ProbeReport {

    /** logcat tag（与服务/Activity 保持一致）。 */
    public static final String TAG = "M0_PROBE";
    /** 报告文件名。 */
    public static final String FILE_NAME = "probe-report.json";

    private ProbeReport() {
    }

    /** 拼出完整 JSON（不做 IO，不抛异常）。 */
    public static String buildJson(Context context) {
        ProbeState.Snapshot s = ProbeState.get().snapshot();
        long nowMs = System.currentTimeMillis();
        String isoTime = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
                .format(new Date(nowMs));

        String versionName = null;
        int versionCode = 0;
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            versionName = info.versionName;
            versionCode = (int) info.getLongVersionCode();
        } catch (Throwable t) {
            Log.w(TAG, "read package info failed", t);
        }

        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        File probeDir = probeDir(context);

        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        sb.append("  \"schema\": \"m0-probe/1\",\n");
        sb.append("  \"generatedAt\": ").append(quoted(isoTime)).append(",\n");
        sb.append("  \"generatedAtMs\": ").append(nowMs).append(",\n");

        sb.append("  \"app\": {\n");
        sb.append("    \"package\": ").append(quoted(context.getPackageName())).append(",\n");
        sb.append("    \"versionName\": ").append(quoted(versionName)).append(",\n");
        sb.append("    \"versionCode\": ").append(versionCode).append("\n");
        sb.append("  },\n");

        sb.append("  \"device\": {\n");
        sb.append("    \"manufacturer\": ").append(quoted(Build.MANUFACTURER)).append(",\n");
        sb.append("    \"brand\": ").append(quoted(Build.BRAND)).append(",\n");
        sb.append("    \"model\": ").append(quoted(Build.MODEL)).append(",\n");
        sb.append("    \"device\": ").append(quoted(Build.DEVICE)).append(",\n");
        sb.append("    \"hardware\": ").append(quoted(Build.HARDWARE)).append(",\n");
        sb.append("    \"sdkInt\": ").append(Build.VERSION.SDK_INT).append(",\n");
        sb.append("    \"release\": ").append(quoted(Build.VERSION.RELEASE)).append(",\n");
        sb.append("    \"supportedAbis\": ").append(stringArray(Build.SUPPORTED_ABIS)).append("\n");
        sb.append("  },\n");

        sb.append("  \"display\": {\n");
        sb.append("    \"sourceWidth\": ").append(s.sourceWidth).append(",\n");
        sb.append("    \"sourceHeight\": ").append(s.sourceHeight).append(",\n");
        sb.append("    \"virtualWidth\": ").append(s.virtualWidth).append(",\n");
        sb.append("    \"virtualHeight\": ").append(s.virtualHeight).append(",\n");
        sb.append("    \"densityDpi\": ").append(s.densityDpi).append(",\n");
        sb.append("    \"windowWidthPx\": ").append(metrics.widthPixels).append(",\n");
        sb.append("    \"windowHeightPx\": ").append(metrics.heightPixels).append(",\n");
        sb.append("    \"density\": ").append(num(metrics.density)).append("\n");
        sb.append("  },\n");

        sb.append("  \"capture\": {\n");
        sb.append("    \"capturing\": ").append(s.capturing).append(",\n");
        sb.append("    \"frames\": ").append(s.frames).append(",\n");
        sb.append("    \"fps\": ").append(num(s.fps)).append(",\n");
        sb.append("    \"meanLuma\": ").append(num(s.meanLuma)).append(",\n");
        sb.append("    \"lumaStdDev\": ").append(num(s.lumaStdDev)).append(",\n");
        sb.append("    \"distinctColors\": ").append(s.distinctColors).append(",\n");
        sb.append("    \"blackSuspected\": ").append(s.blackSuspected).append(",\n");
        sb.append("    \"savedPngs\": ").append(s.savedPngs).append(",\n");
        sb.append("    \"recording\": ").append(s.recording).append(",\n");
        sb.append("    \"recordedFrames\": ").append(s.recordedFrames).append(",\n");
        sb.append("    \"recordIntervalMs\": ").append(CaptureService.DEFAULT_RECORD_INTERVAL_MS).append(",\n");
        sb.append("    \"captureUserChoice\": ").append(s.captureUserChoice).append(",\n");
        sb.append("    \"ocrBusy\": ").append(s.ocrBusy).append(",\n");
        sb.append("    \"ocrTotal\": ").append(s.ocrTotal).append(",\n");
        sb.append("    \"ocrDone\": ").append(s.ocrDone).append(",\n");
        sb.append("    \"lastOcrLines\": ").append(s.lastOcrLines).append(",\n");
        sb.append("    \"lastOcrCostMs\": ").append(s.lastOcrCostMs).append(",\n");
        sb.append("    \"startedAtMs\": ").append(s.startedAtMs).append(",\n");
        sb.append("    \"lastFrameAtMs\": ").append(s.lastFrameAtMs).append("\n");
        sb.append("  },\n");

        sb.append("  \"power\": {\n");
        sb.append("    \"thermalStatus\": ").append(s.thermalStatus).append(",\n");
        sb.append("    \"thermalLabel\": ").append(quoted(ProbeState.thermalLabel(s.thermalStatus))).append(",\n");
        sb.append("    \"cpuPercent\": ").append(num(s.cpuPercent)).append(",\n");
        sb.append("    \"batteryTempC\": ").append(num(s.batteryTempC)).append("\n");
        sb.append("  },\n");

        sb.append("  \"overlay\": {\n");
        sb.append("    \"running\": ").append(s.overlayRunning).append(",\n");
        sb.append("    \"touchThrough\": ").append(s.overlayTouchThrough).append("\n");
        sb.append("  },\n");

        sb.append("  \"errors\": {\n");
        sb.append("    \"count\": ").append(s.errorCount).append(",\n");
        sb.append("    \"last\": ").append(quoted(s.lastError)).append("\n");
        sb.append("  },\n");

        sb.append("  \"paths\": {\n");
        sb.append("    \"probeDir\": ").append(quoted(probeDir == null ? null : probeDir.getAbsolutePath())).append(",\n");
        sb.append("    \"framesDir\": ").append(quoted(framesDirString(context))).append(",\n");
        sb.append("    \"lastSavedPng\": ").append(quoted(s.lastSavedPngPath)).append("\n");
        sb.append("  }\n");
        sb.append("}\n");
        return sb.toString();
    }

    /** 把当前快照写成 {@link #FILE_NAME}；失败返回 null 并记录 lastError。 */
    public static File write(Context context) {
        String json = buildJson(context);
        try {
            Log.i(TAG, json);
        } catch (Throwable t) {
            // 日志失败不影响落盘
        }
        File target = reportFile(context);
        if (target == null) {
            ProbeState.get().setError("写报告失败：可写目录不可用");
            return null;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            ProbeState.get().setError("写报告失败：无法创建目录 " + parent.getAbsolutePath());
            return null;
        }
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(target);
            fos.write(json.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            ProbeState.get().lastReportPath = target.getAbsolutePath();
            return target;
        } catch (Throwable t) {
            Log.e(TAG, "write report failed: " + target.getAbsolutePath(), t);
            ProbeState.get().setError("写报告失败: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage()));
            return null;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable t) {
                    Log.w(TAG, "close report stream failed", t);
                }
            }
        }
    }

    /** 探针数据根目录：{@code <external-files>/probe}，外部存储不可用时退回内部目录。 */
    public static File probeDir(Context context) {
        File dir = context.getExternalFilesDir("probe");
        if (dir == null) {
            dir = context.getFilesDir();
        }
        return dir;
    }

    /** 报告文件：{@code <probeDir>/probe-report.json}。 */
    public static File reportFile(Context context) {
        File dir = probeDir(context);
        return dir == null ? null : new File(dir, FILE_NAME);
    }

    private static String framesDirString(Context context) {
        File dir = CaptureService.framesDir(context);
        return dir == null ? null : dir.getAbsolutePath();
    }

    private static String stringArray(String[] values) {
        if (values == null || values.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(quoted(values[i]));
        }
        return sb.append(']').toString();
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + escape(value) + "\"";
    }

    /** float 转 JSON 数字；NaN/Infinity 输出 null（JSON 不允许这两个值）。 */
    private static String num(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return "null";
        }
        return String.format(Locale.US, "%.3f", value);
    }

    /** 手写 JSON 字符串转义：引号、反斜杠、换行、制表符与所有控制字符。 */
    private static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }
}
