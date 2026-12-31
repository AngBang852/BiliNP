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
 * ## 2026-12-31：新增 9.26.0（arm64-v8a 官方包）
 *
 * - 9.26.0（9260300）在保留 9.25.0 / 9.24.0 / 9.21.0 适配的基础上放行；入口先行判据不变：
 *   `MineUserCenterViewModelV2#I1`（1 参 void）在 9.26 仍是原方法表（H1/B1 旧版兜底照旧）。
 * - 9.25 → 9.26 的类索引比对：源码精确类名 192 个 ALIVE、0 个新 GONE；49 个类方法表变化
 *   以 R8 返回类型改名为主（见 `docs/适配-9.26.0.md`）。
 * - 保留 [entryOnly] 字段与 [isEntryOnlyHostClassLoader]：9.21/9.24/9.25/9.26 仍是入口先行宿主。
 *
 * ## 2026-12-24：新增 9.25.0（arm64-v8a 官方包）
 *
 * - 9.25.0（9250300）在保留 9.24.0 / 9.21.0 适配的基础上放行；入口先行判据随 R8 改名更新：
 *   9.24 的 `MineUserCenterViewModelV2#H1` 在 9.25 改名为 `I1`（同为 1 参 void），
 *   `B1`（9.21）继续作为旧版兜底。
 * - 其余业务落点的 R8 漂移见 `docs/适配-9.25.0.md`。
 * - 保留 [entryOnly] 字段与 [isEntryOnlyHostClassLoader]：9.21/9.24/9.25 仍是入口先行宿主。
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
    /** 最新适配：9.26.0（9260300，arm64-v8a 官方包）。 */
    BILI_9_26_0(9260300L, "9.26.0", entryOnly = true),

    /** 上一适配版本：9.25.0（9250300，arm64-v8a 官方包）。 */
    BILI_9_25_0(9250300L, "9.25.0", entryOnly = true),

    /** 更早适配版本：9.24.0（9240300，arm64-v8a 官方包）。 */
    BILI_9_24_0(9240300L, "9.24.0", entryOnly = true),

    /** 更早适配版本：9.21.0（9210300，arm64-v8a 官方包）。 */
    BILI_9_21_0(9210300L, "9.21.0", entryOnly = true),
    UNSUPPORTED(-1L, ""),
    ;

    val isSupported: Boolean get() = this != UNSUPPORTED

    companion object {
        /**
         * 支持版本集合：9.26.0、9.25.0、9.24.0 与 9.21.0（均为 arm64-v8a 官方包）。
         *
         * 名字保留 `V1_SUPPORTED` 以免牵动调用方（`Module.kt`）。
         */
        val V1_SUPPORTED: Set<HostVersion> = setOf(BILI_9_26_0, BILI_9_25_0, BILI_9_24_0, BILI_9_21_0)

        fun resolve(versionCode: Long, versionName: String): HostVersion =
            entries.firstOrNull { it.versionCode == versionCode && it.versionName == versionName }
                ?: UNSUPPORTED

        /**
         * 早期（onPackageLoaded，尚无 Context）判定入口先行宿主。
         *
         * 9.20 的 `MineUserCenterViewModelV2` 只有 `y1(J,List)` / `z1(List)`；
         * 9.21 把 Item 工厂改名成 `z1(J,List)`、Tip 改成 `A1(List)`、事件入口改成 `B1(j)`。
         * 9.24 再漂移一档：`z1→F1(J,List)`、`A1→G1(List)`、`B1→H1(j)`。
         * 9.25 把事件入口从 `H1` 改成 `I1`（同为 1 参 void，其余方法表不变）。
         * 事件入口方法（I1/H1/B1，1 参 void）是本版独有的稳定判据，用于把 `onPackageLoaded`
         * 的早装范围收敛到入口。
         *
         * 拿不到类就返回 false（退回全量早装逻辑，绝不因为探测失败把功能关掉）。
         */
        fun isEntryOnlyHostClassLoader(cl: ClassLoader): Boolean = runCatching {
            val methods = Class.forName(
                "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2", false, cl,
            ).declaredMethods
            methods.any { it.name == "I1" && it.parameterCount == 1 } ||
                methods.any { it.name == "H1" && it.parameterCount == 1 } ||
                methods.any { it.name == "B1" && it.parameterCount == 1 }
        }.getOrDefault(false)
    }
}

/** 宿主包名。scope.list 单作用域。 */
const val HOST_PACKAGE = "tv.danmaku.bili"
