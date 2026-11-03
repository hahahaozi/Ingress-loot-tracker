package io.loottracker.ingress;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * 悬浮窗 HUD 前台服务（foregroundServiceType=specialUse）。
 *
 * <p>职责：在 M0 阶段验证「探针能不能盖在游戏画面之上、会不会让小游戏点不动」这两个关键
 * 风险点。用 {@code TYPE_APPLICATION_OVERLAY} 画一张深色半透明小卡片，实时显示
 * fps / frames / meanLuma / 黑屏 / distinctColors / 尺寸。</p>
 *
 * <p>交互：</p>
 * <ul>
 *   <li>拖动：手指按住卡片移动即可移动 HUD；</li>
 *   <li>长按（600ms）：切换「触摸穿透」（{@code FLAG_NOT_TOUCHABLE}）。穿透期间点击会
 *       透传给下层游戏，这正是要验证的能力；由于穿透后卡片收不到触摸，实现里加了
 *       20 秒自动恢复 + 倒计时显示，避免把 HUD 卡成不可操作。</li>
 * </ul>
 */
public class OverlayHudService extends Service {

    /** 显示/重建 HUD（若已在显示则只刷新）。 */
    public static final String ACTION_START = "io.loottracker.ingress.action.OVERLAY_START";
    /** 移除 HUD 并停止服务。 */
    public static final String ACTION_STOP = "io.loottracker.ingress.action.OVERLAY_STOP";

    private static final String TAG = "M0_PROBE";
    private static final String CHANNEL_ID = "m0-overlay";
    private static final int NOTIF_ID = 1002;

    /** 文本刷新周期。 */
    private static final long REFRESH_INTERVAL_MS = 500L;
    /** 长按判定时长。 */
    private static final long LONG_PRESS_MS = 600L;
    /** 进入穿透模式后自动恢复的时长（保证还能点回来）。 */
    private static final long PASS_THROUGH_AUTO_REVERT_MS = 20000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private WindowManager windowManager;
    private LinearLayout hudView;
    private TextView metricsView;
    private WindowManager.LayoutParams layoutParams;

    private boolean attached;
    private boolean everAttached;
    private boolean touchThrough;
    private long passThroughUntilMs;
    private long lastReattachAttemptMs;
    private int touchSlop;

    private float downRawX;
    private float downRawY;
    private int downParamsX;
    private int downParamsY;
    private boolean dragging;
    /** 按下时刻（用于区分「点一下」和「按住拖」）。 */
    private long downTimeMs;
    /** 展开态：false = 只显示本次掉落（默认）；true = 累计 + 最近 3 次。 */
    private boolean expanded;
    /** HUD 位置记忆（进游戏后要能摆到不挡操作的位置，下次打开还在那儿）。 */
    private static final String PREFS = "loot_hud";
    private static final String KEY_X = "x";
    private static final String KEY_Y = "y";
    /** 位置版本：2 = 中下偏右（不再压住门界面左上角的等级数字）。 */
    private static final String KEY_POS_VERSION = "pos_version";
    private static final int POS_VERSION_CURRENT = 2;

    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (!attached) {
                return;
            }
            boolean next = !touchThrough;
            applyTouchThrough(next, next
                    ? "触摸穿透：开（20s 后自动恢复）/ pass-through ON (auto revert in 20s)"
                    : "触摸穿透：关（可点击）/ pass-through OFF (touchable)");
            updateHud();
        }
    };

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                updateHud();
            } catch (Throwable t) {
                reportError("刷新 HUD 失败", t);
            }
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS);
        }
    };

    private final Runnable stateListener = new Runnable() {
        @Override
        public void run() {
            try {
                updateHud();
            } catch (Throwable t) {
                reportError("HUD 状态回调失败", t);
            }
        }
    };

    /* ===================== 生命周期 ===================== */

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            ensureNotificationChannel();
        } catch (Throwable t) {
            reportError("创建悬浮窗通知渠道失败", t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        Log.i(TAG, "onStartCommand action=" + action + " startId=" + startId);
        if (ACTION_STOP.equals(action)) {
            // 只有显式的 STOP 才允许拆 HUD / 停服
            stopHud("action-stop");
            return START_NOT_STICKY;
        }
        try {
            startForegroundInternal();
            showHud();
            loadLatestFromDbOnce();
        } catch (Throwable t) {
            // 启动期异常只记录：已经挂上的 HUD 绝不能被一次 START 失败拆掉
            reportError("启动悬浮窗失败（仅记录，不停服）", t);
            if (!attached) {
                stopHud("start-failed");
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopHud("service-destroy");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ===================== HUD ===================== */

    /**
     * 开 HUD 时先把**最近一条记录**读出来当初始内容。
     *
     * <p>否则服务重启后 HUD 会一直显示「等待面板…」，直到下一次归组发生——
     * 而 ADR-017 要的是「本次掉落明细」，重启后看最近一次才是符合直觉的。</p>
     *
     * <p>放后台线程：读库不在主线程做。</p>
     */
    private void loadLatestFromDbOnce() {
        new Thread(() -> {
            try {
                ProbeState state = ProbeState.get();
                if (state.lastLootSummary != null && !state.lastLootSummary.isEmpty()) {
                    return;
                }
                java.util.List<HackRecord> recent = LootDb.get(this).queryRecent(1);
                if (!recent.isEmpty()) {
                    state.lastLootSummary = recent.get(0).hudText(SettingsPrefs.hudMaxItems(this));
                    state.notifyChanged();
                }
            } catch (Throwable t) {
                Log.w(TAG, "load latest record failed", t);
            }
        }, "hud-latest").start();
    }

    private void showHud() {
        if (attached) {
            updateHud();
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            throw new IllegalStateException("悬浮窗权限未授予（SYSTEM_ALERT_WINDOW）");
        }
        windowManager = getSystemService(WindowManager.class);
        if (windowManager == null) {
            throw new IllegalStateException("WindowManager 不可用");
        }
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(8), dp(12), dp(8));

        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.argb(205, 16, 18, 22));
        background.setCornerRadius(dp(10));
        background.setStroke(dp(1), Color.argb(120, 255, 255, 255));
        card.setBackground(background);

        TextView title = new TextView(this);
        title.setText("掉落统计");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        metricsView = new TextView(this);
        metricsView.setTextColor(Color.argb(255, 226, 230, 236));
        metricsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        metricsView.setTypeface(Typeface.MONOSPACE);
        card.addView(metricsView);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        android.content.SharedPreferences prefs =
                getSharedPreferences(PREFS, MODE_PRIVATE);
        // 默认位置改到**屏幕中下偏右**（ADR-034）：原来在左上角，正好压住门界面
        // 那个大号等级数字（x 0~13%、y 4.5~16%），导致 M3-2 的门等级颜色永远读不到——
        // 录屏拿到的是**叠加后的画面**，HUD 挡住数字 = 我们自己也看不见。
        // 面板窄带在 y 30~47%，中下偏右不会盖住面板，也不会盖住底部 XM/画符轮。
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        final int posVersion = prefs.getInt(KEY_POS_VERSION, 1);
        int defaultX = Math.max(24, (int) (screenW * 0.46f));
        int defaultY = (int) (screenH * 0.62f);
        if (posVersion < POS_VERSION_CURRENT) {
            // 一次性迁移：老版本把位置存在左上角，会挡住门等级，直接挪到新默认位
            params.x = defaultX;
            params.y = defaultY;
            prefs.edit().putInt(KEY_POS_VERSION, POS_VERSION_CURRENT)
                    .putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply();
        } else {
            params.x = prefs.getInt(KEY_X, defaultX);
            params.y = prefs.getInt(KEY_Y, defaultY);
        }
        layoutParams = params;

        card.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View view, MotionEvent event) {
                return handleTouch(event);
            }
        });
        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                everAttached = true;
                Log.i(TAG, "hud view attached");
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                Log.i(TAG, "hud view detached");
            }
        });

        try {
            windowManager.addView(card, params);
        } catch (Throwable t) {
            metricsView = null;
            hudView = null;
            layoutParams = null;
            attached = false;
            // 按验收要求：addView 失败只记 lastError，绝不停服（用户可再点一次开悬浮窗）
            reportError("addView 失败（仅记录，不停服）", t);
            return;
        }

        hudView = card;
        attached = true;
        touchThrough = false;
        passThroughUntilMs = 0L;

        ProbeState state = ProbeState.get();
        state.overlayRunning = true;
        state.overlayTouchThrough = false;
        state.setListener(stateListener);
        state.notifyChanged();

        updateHud();
        mainHandler.removeCallbacks(refreshRunnable);
        mainHandler.postDelayed(refreshRunnable, REFRESH_INTERVAL_MS);
        Log.i(TAG, "overlay hud shown");
    }

    private boolean handleTouch(MotionEvent event) {
        if (layoutParams == null) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                downParamsX = layoutParams.x;
                downParamsY = layoutParams.y;
                dragging = false;
                downTimeMs = SystemClock.elapsedRealtime();
                mainHandler.removeCallbacks(longPressRunnable);
                mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                    dragging = true;
                    mainHandler.removeCallbacks(longPressRunnable);
                }
                if (dragging) {
                    layoutParams.x = downParamsX + (int) dx;
                    layoutParams.y = downParamsY + (int) dy;
                    updateLayout();
                }
                return true;
            case MotionEvent.ACTION_UP:
                mainHandler.removeCallbacks(longPressRunnable);
                if (dragging) {
                    // 记住位置：进游戏后用户会把它拖到不挡 hack 按钮的地方
                    try {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                .putInt(KEY_X, layoutParams.x)
                                .putInt(KEY_Y, layoutParams.y)
                                .putInt(KEY_POS_VERSION, POS_VERSION_CURRENT)
                                .apply();
                    } catch (Throwable t) {
                        Log.w(TAG, "save hud position failed", t);
                    }
                } else if (SystemClock.elapsedRealtime() - downTimeMs < LONG_PRESS_MS) {
                    // 没拖动、也没按住到长按时长 → 当作「点一下」：展开/收起
                    expanded = !expanded;
                    Log.i(TAG, "hud tap -> expanded=" + expanded);
                    updateHud();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                mainHandler.removeCallbacks(longPressRunnable);
                return true;
            default:
                return false;
        }
    }

    /**
     * 切换触摸穿透。
     *
     * <p><b>硬约束</b>：这里只允许改 flags + updateViewLayout。绝不能出现
     * stopHud / stopSelf / stopForeground / removeView —— 穿透只是显示属性开关，
     * 任何异常都只记 lastError，HUD 必须留在屏幕上。</p>
     */
    private void applyTouchThrough(boolean on, String toastMessage) {
        Log.i(TAG, "pass-through -> " + on);
        if (touchThrough == on) {
            if (toastMessage != null) {
                toast(toastMessage);
            }
            return;
        }
        touchThrough = on;
        passThroughUntilMs = on ? SystemClock.elapsedRealtime() + PASS_THROUGH_AUTO_REVERT_MS : 0L;
        try {
            if (layoutParams != null && hudView != null) {
                if (on) {
                    layoutParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                } else {
                    layoutParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                }
                updateLayout();
            }
        } catch (Throwable t) {
            reportError("切换触摸穿透失败（仅记录，HUD 保留）", t);
        }
        try {
            ProbeState state = ProbeState.get();
            state.overlayTouchThrough = on;
            state.notifyChanged();
        } catch (Throwable t) {
            reportError("同步穿透状态失败（仅记录）", t);
        }
        if (toastMessage != null) {
            toast(toastMessage);
        }
    }

    /**
     * 展开态内容：累计 + 最近 3 次。
     *
     * <p>只查 3 条记录 + 一次聚合，量很小，主线程可接受；展开/收起是低频动作。</p>
     */
    private void appendExpanded(StringBuilder sb) {
        try {
            LootDb db = LootDb.get(this);
            LootDb.Stats st = db.stats();
            sb.append("累计 ").append(st.records).append(" 次 · 原始 ").append(st.baseQty)
                    .append(" 个 · 奖励 ").append(st.bonusQty).append(" 个\n");
            java.util.List<HackRecord> recent = db.queryRecent(3);
            if (recent.isEmpty()) {
                sb.append("还没有记录\n");
            } else {
                for (HackRecord r : recent) {
                    sb.append(r.timeHm()).append(' ')
                            .append(r.failed ? "失败" : r.portalName)
                            .append(" 原").append(r.baseQuantity())
                            .append("/奖").append(r.bonusQuantity());
                    if (r.mode == PanelParser.HackMode.DRONE) {
                        sb.append(" 无人机");
                    }
                    sb.append('\n');
                }
            }
        } catch (Throwable t) {
            sb.append("读库失败\n");
        }
        sb.append("（点一下收起）\n");
    }

    private void updateLayout() {
        if (windowManager == null || hudView == null || layoutParams == null) {
            return;
        }
        try {
            windowManager.updateViewLayout(hudView, layoutParams);
        } catch (Throwable t) {
            // 失败只记录：HUD 保持现状，绝不停服、绝不移除
            reportError("updateViewLayout 失败（仅记录，HUD 保留）", t);
        }
    }

    /**
     * 自愈：HUD 窗口被平台摘掉时（例如悬浮窗权限被撤、系统清理 overlay 窗口）重新挂上，
     * 避免「HUD 凭空消失」。失败只记 lastError，绝不停服。
     */
    private void ensureHudAttached(String reason) {
        if (windowManager == null || hudView == null || layoutParams == null) {
            return;
        }
        if (!everAttached) {
            // 首次 addView 之后、第一次 traversal 之前 isAttachedToWindow() 还是 false，
            // 不能把它误判成「窗口被平台摘掉」，否则会反复 remove/add 抖动。
            return;
        }
        if (hudView.isAttachedToWindow()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastReattachAttemptMs != 0L && now - lastReattachAttemptMs < 2000L) {
            return;
        }
        lastReattachAttemptMs = now;
        boolean overlayAllowed;
        try {
            overlayAllowed = Settings.canDrawOverlays(this);
        } catch (Throwable t) {
            overlayAllowed = false;
        }
        Log.i(TAG, "hud detached, re-attach attempt reason=" + reason + " overlayAllowed=" + overlayAllowed);
        if (!overlayAllowed) {
            return;
        }
        try {
            if (hudView.getParent() != null) {
                windowManager.removeViewImmediate(hudView);
            }
        } catch (Throwable t) {
            Log.w(TAG, "removeViewImmediate before re-attach failed", t);
        }
        try {
            windowManager.addView(hudView, layoutParams);
            Log.i(TAG, "hud re-attached reason=" + reason);
        } catch (Throwable t) {
            reportError("HUD 重新挂载失败（仅记录，不停服）", t);
        }
    }

    private void updateHud() {
        if (metricsView == null) {
            return;
        }
        // 自愈：窗口若被平台摘掉（权限变更 / 系统清理 overlay），自动重挂而不是让 HUD 消失
        ensureHudAttached("update-hud");
        // 穿透模式自动恢复：否则卡片不可点，用户无法再切回来
        if (touchThrough && passThroughUntilMs > 0L
                && SystemClock.elapsedRealtime() >= passThroughUntilMs) {
            Log.i(TAG, "pass-through auto-revert");
            applyTouchThrough(false, null);
        }

        ProbeState.Snapshot s = ProbeState.get().snapshot();

        // 收起态（默认）：ADR-017 的「只显示本次掉落明细」，一行都不多占。
        // 展开态：点一下 HUD 展开成「累计 + 最近 3 次」，再点收起——游戏内看历史用这个，
        // 不需要切出游戏（切出去 Ingress 会掉线重连，hack 就断了）。
        StringBuilder sb = new StringBuilder(256);
        if (expanded) {
            appendExpanded(sb);
        } else {
            String loot = ProbeState.get().lastLootSummary;
            if (loot == null || loot.isEmpty()) {
                sb.append("等待面板…\n");
            } else {
                sb.append(loot);
            }
            sb.append("（点一下展开）\n");
        }
        if (!s.capturing) {
            sb.append("（未抓屏）\n");
        }
        metricsView.setText(sb.toString());
    }

    /** 唯一允许移除 HUD / 停服的出口；调用点必须显式给出 reason，便于 logcat 定位。 */
    private void stopHud(String reason) {
        mainHandler.removeCallbacks(refreshRunnable);
        mainHandler.removeCallbacks(longPressRunnable);

        ProbeState state = ProbeState.get();
        state.setListener(null);
        state.overlayRunning = false;
        state.overlayTouchThrough = false;

        if (hudView != null) {
            try {
                windowManager.removeView(hudView);
            } catch (Throwable t) {
                reportError("removeView 失败", t);
            }
        }
        hudView = null;
        metricsView = null;
        layoutParams = null;
        attached = false;
        everAttached = false;
        touchThrough = false;
        passThroughUntilMs = 0L;
        lastReattachAttemptMs = 0L;

        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable t) {
            Log.w(TAG, "stopForeground failed", t);
        }
        Log.i(TAG, "hud removed reason=" + reason);
        stopSelf();
    }

    /* ===================== 通知 ===================== */

    private void startForegroundInternal() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    private Notification buildNotification() {
        ensureNotificationChannel();
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                1,
                new Intent(this, ProbeActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("悬浮窗 HUD / Overlay HUD")
                .setContentText("长按卡片切换触摸穿透 / long-press to toggle pass-through")
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(contentIntent)
                .build();
    }

    private void ensureNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "悬浮窗 HUD / Overlay HUD",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("悬浮窗 HUD 前台服务");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    /* ===================== 工具 ===================== */

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private static String fmt(float value, int decimals) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return "n/a";
        }
        return String.format(Locale.US, "%." + decimals + "f", value);
    }

    private void toast(String message) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Log.w(TAG, "toast failed", t);
        }
    }

    private void reportError(String what, Throwable throwable) {
        String message = what;
        if (throwable != null) {
            message = message + ": " + throwable.getClass().getSimpleName();
            if (throwable.getMessage() != null) {
                message = message + " " + throwable.getMessage();
            }
        }
        try {
            Log.e(TAG, message, throwable);
        } catch (Throwable ignored) {
            // 日志失败不影响业务
        }
        try {
            ProbeState.get().setError(message);
        } catch (Throwable ignored) {
            // 状态写入失败不再递归处理
        }
    }
}
