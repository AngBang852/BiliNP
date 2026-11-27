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

    /** 宿主版本闸门：本模块只针对该版本适配。 */
    const val HOST_VERSION_LABEL = "7.4.0 (7040300)"

}
