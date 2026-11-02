package io.loottracker.ingress;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * adb 命令入口（广播）。**不依赖 Activity 是否在前台，也不需要重启 App。**
 *
 * <p>为什么加它：原来的自动化入口挂在 {@link ProbeActivity} 的 {@code onCreate}/{@code onNewIntent} 上，
 * 屏幕休眠或 Activity 不在前台时 intent 不会被分发，只能用 {@code am force-stop} 冷启动绕过——
 * 而 force-stop 会**杀掉正在跑的抓屏服务**，真实采集时等于把录制打断。</p>
 *
 * <p>用法：</p>
 * <pre>
 * adb shell am broadcast -a io.loottracker.ingress.COMMAND -e auto db_dump
 * adb shell am broadcast -a io.loottracker.ingress.COMMAND -e auto ocr_one \
 *     -e frame frame_xxx.png -e roiSpec "0.2,0.3,0.8,0.35;..."
 * </pre>
 *
 * <p>支持：{@code db_selftest} / {@code db_dump} / {@code db_delete}（带 {@code -e id}）/
 * {@code ingest} / {@code export_csv} / {@code ocr_one}（带 {@code -e frame}、可选 {@code -e roiSpec}）。</p>
 *
 * <p><b>安全</b>：这个 receiver 是 exported 的（adb 不能给未导出的组件发广播），
 * 意味着同机其它应用也能触发这些命令。它们只做「读库/写文件/OCR」，
 * 不修改游戏、不发起网络请求，可接受；正式发布前应改成只在 debug 构建里启用。</p>
 */
public final class LootCommandReceiver extends BroadcastReceiver {

    public static final String ACTION = "io.loottracker.ingress.COMMAND";
    private static final String TAG = "M0_PROBE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        final String auto = intent.getStringExtra("auto");
        if (auto == null || auto.trim().isEmpty()) {
            Log.w(TAG, "COMMAND 缺少 -e auto");
            return;
        }
        final Context app = context.getApplicationContext();
        final String id = intent.getStringExtra("id");
        final String frame = intent.getStringExtra("frame");
        final String roiSpec = intent.getStringExtra("roiSpec");
        Log.i(TAG, "broadcast command: " + auto);

        // OCR / 数据库操作可能几百毫秒，别占着广播回调线程
        new Thread(() -> {
            LootCommands.Callback cb = summary -> Log.i(TAG, "command " + auto + " → " + summary);
            switch (auto.trim()) {
                case "db_selftest":
                    LootCommands.dbSelfTest(app, cb);
                    break;
                case "db_dump":
                    LootCommands.dbDump(app, cb);
                    break;
                case "db_delete":
                    LootCommands.dbDelete(app, id, cb);
                    break;
                case "ingest":
                    LootCommands.ingest(app, cb);
                    break;
                case "export_csv":
                    LootCommands.exportCsv(app, cb);
                    break;
                case "ocr_one":
                    LootCommands.ocrOne(app, frame, roiSpec, cb);
                    break;
                default:
                    Log.w(TAG, "未知广播命令: " + auto);
                    break;
            }
        }, "loot-cmd").start();
    }
}
