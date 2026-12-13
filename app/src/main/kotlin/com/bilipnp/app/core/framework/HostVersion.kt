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
    /**
     * 入口先行版本：只装「模块入口」两条链路（设置页入口 + 我的页入口），
     * 其余业务 Hook 等逐项适配后再放行。
     *
     * 2026-11-28：9.21.0 的 R8 类名再次漂移，先保证用户能打开模块菜单；
     * 不做「全量装上、各自 MISSED」——那会让未适配的锚点有机会命中错误类。
     */
    val entryOnly: Boolean = false,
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

    /**
     * ★ 2026-11-28 新目标：9.21.0（9210300，arm64-v8a 官方包）。
     *
     * 本版先走「入口先行」：设置页入口 + 我的页入口可用；
     * 其余功能仍按 9.20 的锚点逐项复核后再放开，不随版本门一起放行。
     */
    BILI_9_21_0(9210300L, "9.21.0", entryOnly = true),
    UNSUPPORTED(-1L, ""),
    ;

    val isSupported: Boolean get() = this != UNSUPPORTED

    companion object {
        /**
         * 支持版本集合。
         *
         * ★ 2026-12-12 用户定案：「不放行，就只适配当前版本」。
         *   7.4.0 与 9.18.0 **移出放行集**：枚举常量保留（日志里能看出宿主到底是哪个版本，
         *   便于排查「为什么功能没装」），但 `Module.onHostReady` 的版本门会直接拒绝装载。
         *
         *   依据：7.4.0 的锚点取证停在 2026-10-15，之后 8 条锚点测试已因类名漂移变红；
         *   9.18.0 只做过静态清单对照（`docs/适配-9.18.0-锚点差异清单.json`），
         *   96 存活 / 93 消失 / 26 待复核 —— 放行等于让用户装上去看到「已激活」
         *   而业务 Hook 大半 MISSED，属静默半残，比拒装更难排查。
         *
         *   名字保留 `V1_SUPPORTED` 以免牵动调用方（`Module.kt`）。
         */
        val V1_SUPPORTED: Set<HostVersion> = setOf(BILI_9_20_0, BILI_9_21_0)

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
         * 拿不到类就返回 false（退回原全量早装逻辑，绝不因为探测失败把功能关掉）。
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
