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
     * ★★ 2026-12-04 修（审核 P2-78）：这里原来写死 `"7.4.0 (7040300)"`，
     *   而 `HostVersion` 早已支持 7.4.0 / 9.18.0 / 9.20.0 / 9.21.0（9.21 为 entryOnly）。
     *
     * ⚠️ **当前没有任何代码读它** —— 唯一的使用点（`Tabs.home()` 里那句字符串比较）
     *   随那 290 行死代码一起删掉了，界面上的版本闸门由 `OverviewScreen` 直接调
     *   `HostVersion.resolve(code, name)` 展示。
     *
     *   保留这个常量是因为它是「本模块适配哪些宿主版本」的**唯一文档口径**，
     *   `strings.xml` 的 `module_desc` 与 README 都以它为准。
     *   **不要拿它做字符串比较** —— 判定请用 `HostVersion.resolve`。
     */
    const val HOST_VERSION_LABEL = "9.21.0 / 9.20.0 / 9.18.0 / 7.4.0"

}
