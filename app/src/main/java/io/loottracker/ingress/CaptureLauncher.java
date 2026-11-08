package io.loottracker.ingress;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.widget.Toast;

/**
 * 投屏采集的启动/停止（M5-1）。
 *
 * <h3>为什么单独抽出来</h3>
 * 投屏授权是一段「必须照抄不能改」的流程：系统弹窗 → {@code onActivityResult} → 带 token
 * 启动前台服务。之前这段逻辑只在探针页里，用户端主界面要用同一套——
 * 抄一份就会有两份会各自漂移的代码（尤其是 Android 14+ 的整屏/单应用选项）。
 *
 * <h3>整屏还是单个应用</h3>
 * Android 14+ 的投屏弹窗可以让用户选「单个应用」。**默认交给用户选**（所有者决定：
 * 只录游戏更省电、也不碰其它应用的画面）。代价是选成别的应用时会
 * 「采集在跑却抓不到游戏画面」，所以设置里保留「锁定整屏」
 * （{@code createConfigForDefaultDisplay}）作为排障开关。
 */
public final class CaptureLauncher {

    /** 投屏授权请求码（Activity 里用同一个）。 */
    public static final int REQ_CAPTURE = 2101;

    private CaptureLauncher() {
    }

    /** 弹系统投屏授权。用户确认后结果回到 {@code onActivityResult}。 */
    public static void requestCapture(Activity activity) {
        if (activity == null) {
            return;
        }
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (manager == null) {
                throw new IllegalStateException("MediaProjectionManager 不可用");
            }
            Intent intent;
            boolean allowSingle = SettingsPrefs.allowSingleAppCapture(activity);
            if (Build.VERSION.SDK_INT >= 34) {
                // 默认整屏；开了「允许改选单个应用」才把选择权交给用户
                intent = manager.createScreenCaptureIntent(allowSingle
                        ? MediaProjectionConfig.createConfigForUserChoice()
                        : MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                intent = manager.createScreenCaptureIntent();
            }
            ProbeState.get().captureUserChoice = allowSingle;
            activity.startActivityForResult(intent, REQ_CAPTURE);
        } catch (Throwable t) {
            toast(activity, "打开投屏授权失败：" + t.getMessage());
        }
    }

    /**
     * 处理投屏授权的返回。
     *
     * @return {@code true} = 是投屏授权的返回（已处理）；{@code false} = 不是，调用方继续处理
     */
    public static boolean handleResult(Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_CAPTURE) {
            return false;
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            toast(activity, "没有投屏权限，采集无法开始");
            return true;
        }
        start(activity, resultCode, data);
        return true;
    }

    /** 带 token 启动前台采集服务。 */
    public static void start(Activity activity, int resultCode, Intent data) {
        try {
            Intent serviceIntent = new Intent(activity, CaptureService.class);
            serviceIntent.setAction(CaptureService.ACTION_START);
            serviceIntent.putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode);
            serviceIntent.putExtra(CaptureService.EXTRA_RESULT_DATA, data);
            activity.startForegroundService(serviceIntent);
            toast(activity, "已开始采集，切到 Ingress 即可");
        } catch (Throwable t) {
            toast(activity, "启动采集失败：" + t.getMessage());
        }
    }

    /** 停止采集（保留前台服务生命周期由服务自己收尾）。 */
    public static void stop(Context context) {
        try {
            Intent intent = new Intent(context, CaptureService.class);
            intent.setAction(CaptureService.ACTION_STOP);
            context.startService(intent);
        } catch (Throwable t) {
            toast(context, "停止采集失败：" + t.getMessage());
        }
    }

    private static void toast(Context context, String text) {
        try {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            // 没有 UI 上下文时静默
        }
    }
}
