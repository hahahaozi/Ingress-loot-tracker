package io.loottracker.ingress;

import android.app.Activity;
import android.graphics.Insets;
import android.view.View;
import android.view.WindowInsets;

/**
 * 系统栏（状态栏 / 导航栏）内边距处理。
 *
 * <p><b>为什么需要</b>：{@code targetSdk 36} 在 Android 15+ 上强制 **edge-to-edge** ——
 * 窗口从屏幕顶端开始，内容会画到状态栏下面。旧版 ActionBar 又仍然叠在内容上方，
 * 实测表现为「应用名把内容第一行盖住了」（标题 bounds 正好压在第一项上）。</p>
 *
 * <p>本类的做法：去掉 ActionBar（见 {@code res/values/styles.xml}）后，
 * 给内容根视图加上系统栏高度的 padding，页面就不会再顶到状态栏里。</p>
 */
public final class Ui {

    private Ui() {
    }

    /** 把状态栏/导航栏的高度作为内容区 padding（各 Activity 在 setContentView 之后调用一次）。 */
    public static void applySystemBarPadding(final Activity activity) {
        if (activity == null) {
            return;
        }
        final View content = activity.findViewById(android.R.id.content);
        if (content == null) {
            return;
        }
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        content.requestApplyInsets();
    }
}
