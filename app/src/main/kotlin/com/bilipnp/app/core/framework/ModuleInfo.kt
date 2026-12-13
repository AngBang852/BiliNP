package com.bilipnp.app.core.framework

/**
 * 模块元信息（单一事实源）。
 *
 * 为什么不用 `BuildConfig`：AGP 8 默认关闭 `buildFeatures.buildConfig`，
 * 打开它会往产物里塞一份常量类；这个模块只需要一个版本号，不值得。
 * 改版本时**只改这里**，`app/build.gradle.kts` 的 versionName 需同步。
 */
object ModuleInfo {
    const val VERSION = "1.4"

    /**
     * 宿主版本闸门（**人类可读的展示串**）。
     *
     * 2026-12-13 用户定案「只适配当前版本，以前适配版本全部下线」：
     * `HostVersion` 的枚举已收敛到 9.21.0，这个常量同步。
     *
     * ⚠️ **当前没有任何代码读它** —— 界面上的版本闸门由 `OverviewScreen` 直接调
     *   `HostVersion.resolve(code, name)` 展示。保留它是「本模块适配哪个宿主版本」的
     *   唯一文档口径，`strings.xml` 的 `module_desc` 与 README 都以它为准。
     *   **不要拿它做字符串比较** —— 判定请用 `HostVersion.resolve`。
     */
    const val HOST_VERSION_LABEL = "9.21.0"

}
