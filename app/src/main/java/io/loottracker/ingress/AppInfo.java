package io.loottracker.ingress;

/**
 * 应用版本信息（**纯 Java，不依赖 Android**）。
 *
 * <p>为什么单独抽一个类：{@link CsvExporter} 要在 PC 上用 JDK 直接编译验证，
 * 如果版本号只在 {@link LootDb}（依赖 {@code android.database}）里，导出器就没法离线测。</p>
 *
 * <p>改版本号时三处一起改：{@code app/build.gradle} 的 {@code versionName}/{@code versionCode}、
 * 这里的 {@link #VERSION}/{@link #BUILD}。项目关闭了 {@code buildConfig}，所以没有自动生成。</p>
 */
public final class AppInfo {

    /** 与 {@code app/build.gradle} 的 {@code versionName} 一致。 */
    public static final String VERSION = "0.3.0-m3";
    /** 与 {@code app/build.gradle} 的 {@code versionCode} 一致。 */
    public static final int BUILD = 4;

    private AppInfo() {
    }
}
