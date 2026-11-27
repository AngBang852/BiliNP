package com.bilipnp.app.core.framework

/**
 * 宿主版本闸门。
 *
 * 语义对齐 bili-hook 的 `HostVersion.resolve(versionCode, versionName)`：
 * **versionCode 与 versionName 必须同时相等**才算支持。只比对一个会让
 * 「同 versionCode 但被改过 versionName 的重打包宿主」混进来。
 *
 * 闸门是 Hook 注册前的**硬前置**：不匹配 → 只装诊断日志，不装任何业务 Hook。
 * 不允许"先注册后判断"。
 */
enum class HostVersion(
    val versionCode: Long,
    val versionName: String,
) {
    BILI_7_4_0(7040300L, "7.4.0"),

    /**
     * ★ 2026-11-10 适配目标（9.18.0）。
     * 依据：dexsql dataset-1 对 iBiliPlayer-release-9.18.0-b30591258.apk 的
     * Manifest 实测：package=tv.danmaku.bili，versionCode=9180300，
     * versionName=9.18.0，application=tv.danmaku.bili.HiltApplication，
     * targetSdk 35 / minSdk 24（与 7.4.0 相同），组件 activity 725 /
     * service 85 / receiver 33 / provider 61。
     *
     * 注意：9.18.0 相对 7.4.0 有大规模 R8 类名漂移（96 存活 / 93 消失 /
     * 26 待复核，见 docs/适配-9.18.0-锚点差异清单.json）。本枚举放行
     * 装载闸门后，各 feature 的锚点按各自容错路径如实记 MISSED——
     * 版本门放行 ≠ 全部锚点可用。
     */
    BILI_9_18_0(9180300L, "9.18.0"),

    /** ★ 2026-11-24 新目标：9.20.0（9200300），官方签名与 7.4.0 相同。 */
    BILI_9_20_0(9200300L, "9.20.0"),
    UNSUPPORTED(-1L, ""),
    ;

    val isSupported: Boolean get() = this != UNSUPPORTED

    companion object {
        /**
         * 支持版本集合。名字保留 V1_SUPPORTED 以免牵动调用方（Module.kt），
         * 语义已从「v1 唯一目标」扩展为「多版本支持清单」。
         */
        val V1_SUPPORTED: Set<HostVersion> = setOf(BILI_7_4_0, BILI_9_18_0, BILI_9_20_0)

        fun resolve(versionCode: Long, versionName: String): HostVersion =
            entries.firstOrNull { it.versionCode == versionCode && it.versionName == versionName }
                ?: UNSUPPORTED
    }
}

/** 宿主包名。scope.list 单作用域。 */
const val HOST_PACKAGE = "tv.danmaku.bili"
