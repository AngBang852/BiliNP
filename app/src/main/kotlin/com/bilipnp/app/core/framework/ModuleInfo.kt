package com.bilipnp.app.core.framework

/**
 * 模块元信息（单一事实源）。
 *
 * ★ 2026-12-21：VERSION 改为直接取 `BuildConfig.VERSION_NAME`（app/build.gradle.kts 的
 *   versionName 是唯一来源）。此前这里与 build.gradle.kts 各写一份 "1.6"，靠注释同步，
 *   改版本时容易漏一边。`buildFeatures.buildConfig = true` 已在 app/build.gradle.kts 打开。
 */
object ModuleInfo {
    val VERSION: String = com.bilipnp.app.BuildConfig.VERSION_NAME

    /**
     * 宿主版本闸门（**人类可读的展示串**）。
     *
     * `HostVersion` 当前支持 9.26.0、9.25.0、9.24.0 与 9.21.0，这个常量同步到最新适配版本。
     *
     * ⚠️ **当前没有任何代码读它** —— 界面上的版本闸门由 `OverviewScreen` 直接调
     *   `HostVersion.resolve(code, name)` 展示。保留它是「本模块适配哪个宿主版本」的
     *   唯一文档口径，`strings.xml` 的 `module_desc` 与 README 都以它为准。
     *   **不要拿它做字符串比较** —— 判定请用 `HostVersion.resolve`。
     */
    const val HOST_VERSION_LABEL = "9.26.0"

}

