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
 * {@code ingest} / {@code export_csv} / {@code ocr_one}（带 {@code -e frame}、可选 {@code -e roiSpec}）/`r`n * {@code stroke_read}（屏幕笔画提取，带 {@code -e frame}，省略则用最新一帧）。</p>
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
        // 正式构建里彻底关闭命令入口：这个 receiver 是 exported 的（adb 必须能发），
        // 同机其它应用也能触发；虽然只做读库/写文件/OCR，但没必要在发布版暴露。
        // 用运行时的 debuggable 标志判断（AGP 8 默认不生成 BuildConfig）。
        boolean debuggable = (context.getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (!debuggable) {
            Log.w(TAG, "命令广播仅调试构建可用，已忽略");
            return;
        }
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
            try {
                switch (auto.trim()) {
                    case "db_selftest":
                        LootCommands.dbSelfTest(app, cb);
                        break;
                    case "context_selftest":
                        // 元数据上下文的静态初始化 + 正则 + 往返（ICU 正则坑的真机防线）
                        LootCommands.contextSelfTest(app, cb);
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
                    case "fg_check":
                        LootCommands.fgCheck(app, cb);
                        break;
                    case "backfill_rarity":
                        // M4-2：按固定稀有度目录回填历史记录（不覆盖已读出的值）
                        LootCommands.backfillRarity(app, cb);
                        break;
                    case "export_csv":
                        LootCommands.exportCsv(app, cb);
                        break;
                    case "ocr_one":
                        LootCommands.ocrOne(app, frame, roiSpec, cb);
                        break;
                    case "hud_on":
                        startHud(app, true, cb);
                        break;
                    case "hud_off":
                        startHud(app, false, cb);
                        break;
                    case "auto_record":
                        // -e on false 关掉；缺省 = 开
                        boolean on = !"false".equalsIgnoreCase(intent.getStringExtra("on"));
                        SettingsPrefs.setAutoRecordOnGlyph(app, on);
                        if (cb != null) {
                            cb.onResult("auto_record: " + on);
                        }
                        break;
                    case "stroke_read":
                    // 屏幕笔画提取：-e frame <文件名>（省略则用最新一帧）
                    LootCommands.readStroke(context, intent.getStringExtra("frame"), cb);
                    break;
                case "detect_frame":
                        LootCommands.detectFrame(app, frame, cb);
                        break;
                    default:
                        Log.w(TAG, "未知广播命令: " + auto);
                        break;
                }
            } catch (Throwable t) {
                // 绝不能让一条命令把整个进程打崩（实测 startForegroundService 被系统拒绝时会 FATAL）
                Log.e(TAG, "command " + auto + " 失败（已捕获，进程继续）", t);
                if (cb != null) {
                    cb.onResult("command " + auto + " 失败: " + t.getClass().getSimpleName());
                }
            }
        }, "loot-cmd").start();
    }

    /**
     * 开关悬浮窗。
     *
     * <p><b>限制</b>：Android 12+ 不允许从**后台**（广播就是后台）启动前台服务，
     * 会抛 {@code ForegroundServiceStartNotAllowedException}。所以 {@code hud_on} 走广播时
     * 只会在应用本身处于前台时成功；正常使用应当从 App 里点按钮启动悬浮窗。</p>
     */
    private static void startHud(Context app, boolean on, LootCommands.Callback cb) {
        Intent intent = new Intent(app, OverlayHudService.class)
                .setAction(on ? OverlayHudService.ACTION_START : OverlayHudService.ACTION_STOP);
        if (on) {
            try {
                app.startForegroundService(intent);
                if (cb != null) {
                    cb.onResult("hud: 已请求启动悬浮窗");
                }
            } catch (Throwable t) {
                Log.w(TAG, "hud_on 被系统拒绝（后台不允许启动前台服务）", t);
                if (cb != null) {
                    cb.onResult("hud_on 被拒绝：请从 App 界面里启动悬浮窗");
                }
            }
        } else {
            app.startService(intent);
            if (cb != null) {
                cb.onResult("hud: 已请求停止悬浮窗");
            }
        }
    }
}
