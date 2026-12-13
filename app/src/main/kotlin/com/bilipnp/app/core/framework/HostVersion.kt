package com.bilipnp.app.core.framework

/**
 * 宿主版本闸门。
 *
 * 语义对齐 上游 的 `HostVersion.resolve(versionCode, versionName)`：
 * **versionCode 与 versionName 必须同时相等**才算支持。只比对一个会让
 * 「同 versionCode 但被改过 versionName 的重打包宿主」混进来。
 *
 * 闸门是 Hook 注册前的**硬前置**：不匹配 → 只装诊断日志，不装任何业务 Hook。
 * 不允许"先注册后判断"。
 *
 * ## 2026-12-13：只适配 9.21.0
 *
 * 用户定案「只适配当前版本，以前适配版本全部下线」：
 * - 7.4.0 / 9.18.0 / 9.20.0 的枚举已删除（源码见 `docs/回退/20261213-只适配9.21/`）。
 * - 旧版本宿主不再放行；`resolve` 返回 [UNSUPPORTED]，日志里能看出宿主版本号，
 *   便于排查「为什么功能没装」。
 * - 保留 [entryOnly] 字段与 [isEntryOnlyHostClassLoader]：9.21 仍是入口先行宿主，
 *   这两个是当前版本的运行时判定，不是旧版兼容。
 */
enum class HostVersion(
    val versionCode: Long,
    val versionName: String,
    /**
     * 入口先行版本：只装「模块入口 + 我的页」这一层，其余业务 Hook 按锚点逐项放开。
     *
     * 9.21.0 的 R8 类名相对 9.20 再次漂移，先保证用户能打开模块菜单；
     * 不做「全量装上、各自 MISSED」——那会让未适配的锚点有机会命中错误类。
     */
    val entryOnly: Boolean = false,
) {
    /** 当前唯一支持版本：9.21.0（9210300，arm64-v8a 官方包）。 */
    BILI_9_21_0(9210300L, "9.21.0", entryOnly = true),
    UNSUPPORTED(-1L, ""),
    ;

    val isSupported: Boolean get() = this != UNSUPPORTED

    companion object {
        /**
         * 支持版本集合：只有 9.21.0。
         *
         * 名字保留 `V1_SUPPORTED` 以免牵动调用方（`Module.kt`）。
         */
        val V1_SUPPORTED: Set<HostVersion> = setOf(BILI_9_21_0)

        fun resolve(versionCode: Long, versionName: String): HostVersion =
            entries.firstOrNull { it.versionCode == versionCode && it.versionName == versionName }
                ?: UNSUPPORTED

        /**
         * 早期（onPackageLoaded，尚无 Context）判定 9.21 入口先行宿主。
         *
         * 9.20 的 `MineUserCenterViewModelV2` 只有 `y1(J,List)` / `z1(List)`；
         * 9.21 把 Item 工厂改名成 `z1(J,List)`、Tip 改成 `A1(List)`、事件入口改成 `B1(j)`。
         * `B1` 是本版独有的稳定判据，用于把 `onPackageLoaded` 的早装范围收敛到入口。
         *
         * 拿不到类就返回 false（退回全量早装逻辑，绝不因为探测失败把功能关掉）。
         */
        fun isEntryOnlyHostClassLoader(cl: ClassLoader): Boolean = runCatching {
            Class.forName(
                "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2", false, cl,
            ).declaredMethods.any { it.name == "B1" && it.parameterCount == 1 }
        }.getOrDefault(false)
    }
}

/** 宿主包名。scope.list 单作用域。 */
const val HOST_PACKAGE = "tv.danmaku.bili"
