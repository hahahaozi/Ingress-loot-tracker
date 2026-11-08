package io.loottracker.ingress;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

/**
 * 只做一件事的无障碍服务（M5-3 可选后端）：记录「最近切到前台的是哪个包」。
 *
 * <h3>刻意不做的三件事</h3>
 * <ol>
 *   <li><b>不读屏幕内容</b>：配置里 {@code canRetrieveWindowContent="false"}，
 *       我们要的只有包名。这既够用，也让这项权限的语义尽可能窄。</li>
 *   <li><b>不注入手势</b>：{@code canPerformGestures} 不开。</li>
 *   <li><b>不常驻做别的事</b>：只在 {@code TYPE_WINDOW_STATE_CHANGED} 时写一个静态字段。</li>
 * </ol>
 *
 * <p>为什么它只是「可选后端」：权限提示是「查看屏幕内容并控制设备」，用户容易顾虑；
 * 被系统/用户关掉时我们**收不到任何通知**，会表现为「自动采集突然不灵」。
 * 默认用 {@link ForegroundWatcher#MODE_USAGE}，这条留给愿意换实时性的人。</p>
 */
public final class AccessibilityWatchService extends AccessibilityService {

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (pkg != null && pkg.length() > 0) {
            ForegroundWatcher.accessiblePackage = pkg.toString();
        }
    }

    @Override
    public void onInterrupt() {
        // 不做事：我们没有正在执行的操作
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        ForegroundWatcher.accessiblePackage = null;
        return super.onUnbind(intent);
    }
}
