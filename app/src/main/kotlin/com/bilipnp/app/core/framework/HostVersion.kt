package com.bilipnp.app.core.framework

/**
 * 宿主版本闸门。
 *
 * **versionCode 与 versionName 必须同时相等**才算支持。只比对一个会让
 * 「同 versionCode 但被改过 versionName 的重打包宿主」混进来。
 *
 * 闸门是 Hook 注册前的**硬前置**：不匹配 → 只装诊断日志，不装任何业务 Hook。
 * 不允许"先注册后判断"。
 *
 * ## 2026-12-19：新增 9.24.0（arm64-v8a 官方包）
 *
 * - 9.24.0（9240300）在保留 9.21.0 适配的基础上放行；入口先行判据随 R8 改名更新：
 *   9.21 的 `MineUserCenterViewModelV2#B1` 在 9.24 改名为 `H1`（同为 1 参 void），
 *   `z1(J,List)→F1(J,List)`、`A1(List)→G1(List)`。
 * - 7.4.0 / 9.18.0 / 9.20.0 的枚举已删除（源码见 `docs/回退/20261213-只适配9.21/`）。
 * - 旧版本宿主不再放行；`resolve` 返回 [UNSUPPORTED]，日志里能看出宿主版本号，
 *   便于排查「为什么功能没装」。
 * - 保留 [entryOnly] 字段与 [isEntryOnlyHostClassLoader]：9.21/9.24 仍是入口先行宿主。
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
    /** 最新适配：9.24.0（9240300，arm64-v8a 官方包）。 */
    BILI_9_24_0(9240300L, "9.24.0", entryOnly = true),

    /** 上一适配版本：9.21.0（9210300，arm64-v8a 官方包）。 */
    BILI_9_21_0(9210300L, "9.21.0", entryOnly = true),
    UNSUPPORTED(-1L, ""),
    ;

    val isSupported: Boolean get() = this != UNSUPPORTED

    companion object {
        /**
         * 支持版本集合：9.24.0 与 9.21.0（均为 arm64-v8a 官方包）。
         *
         * 名字保留 `V1_SUPPORTED` 以免牵动调用方（`Module.kt`）。
         */
        val V1_SUPPORTED: Set<HostVersion> = setOf(BILI_9_24_0, BILI_9_21_0)

        fun resolve(versionCode: Long, versionName: String): HostVersion =
            entries.firstOrNull { it.versionCode == versionCode && it.versionName == versionName }
                ?: UNSUPPORTED

        /**
         * 早期（onPackageLoaded，尚无 Context）判定入口先行宿主。
         *
         * 9.20 的 `MineUserCenterViewModelV2` 只有 `y1(J,List)` / `z1(List)`；
         * 9.21 把 Item 工厂改名成 `z1(J,List)`、Tip 改成 `A1(List)`、事件入口改成 `B1(j)`。
         * 9.24 再漂移一档：`z1→F1(J,List)`、`A1→G1(List)`、`B1→H1(j)`。
         * 事件入口方法（B1/H1，1 参 void）是本版独有的稳定判据，用于把 `onPackageLoaded`
         * 的早装范围收敛到入口。
         *
         * 拿不到类就返回 false（退回全量早装逻辑，绝不因为探测失败把功能关掉）。
         */
        fun isEntryOnlyHostClassLoader(cl: ClassLoader): Boolean = runCatching {
            val methods = Class.forName(
                "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2", false, cl,
            ).declaredMethods
            methods.any { it.name == "H1" && it.parameterCount == 1 } ||
                methods.any { it.name == "B1" && it.parameterCount == 1 }
        }.getOrDefault(false)
    }
}

/** 宿主包名。scope.list 单作用域。 */
const val HOST_PACKAGE = "tv.danmaku.bili"
