package com.bilipnp.app.feature.adblock

/**
 * 「净化开屏页面」的四条路径常量 + 纯逻辑（可单测，不含 Android 调用）。
 *
 * 为什么单独抽出来：这个功能**不是一条钩子能覆盖的**。7.4.0（`_scratch/phone-bili-base-20261026.apk`，
 * 17 个 dex）里「开屏」有四个互不引用的入口，2026-11-06 用 dexsql 逐个复核过：
 *
 * | # | 路径 | dex 证据（file_id / 类 / 方法） |
 * |---|------|----------------------------------|
 * | ① | 冷启动广告图选片 | `ad/model/Splash;->isValid()Z` 被 `ad/z;->v(List)`（77 行）与 `n0` 调用 |
 * | ② | 实时开屏策略 | `ad/z;->s(Context,SplashData,List,Z)` 遍历 `SplashData$ShowStrategy;->isValid()Z`，全 false ⇒ 返回 null |
 * | ③ | 热启动插屏 | `ad/z;->k(Activity)V` → `ad/page/t;->a=true` → `BLRouter.routeTo("bilibili://main/hot-splash")`，落地页 `ad/page/HotSplashActivity` |
 * | ④ | 活动/运营闪屏 | `main2/StartupFragmentV2$c;->run` → `splash/event/EventSplashStorage;->r(AppCompatActivity)V` 挂 `EventSplashFragment` |
 *
 * 品牌启动图（`splash/brand/BrandSplashHelper` + `brand/ui/` 下的 Fragment）**不在这四条里**：
 * 那是 B 站自己的启动 Logo/启动图，属于「美化」页的替换启动图能力（[com.bilipnp.app.feature.roam.SplashFeature]），
 * 净化不该动它。
 */
internal object SplashAdPaths {

    // ---- 类 ------------------------------------------------------------------
    // ★ 9.18.0 适配（2026-11-10 dexsql dataset-2 实测）：
    // - `ui.splash.ad.*` 整包去掉 `ui` 段迁 `tv.danmaku.bili.splash.ad.*`：
    //   `page.HotSplashActivity` E1 精确复核命中（类名保留）；`model.Splash` 与
    //   `ad.z`（逻辑汇聚点）无同名列——Splash 模型家族现为 SplashBrandSpace/SplashEgg/
    //   SplashDanmaku/SplashOrder 等，`isValid` 选片模型的继任者待深挖，暂留旧名如实 MISSED。
    // - `EventSplashStorage`（ui.splash.event）经 E1/E4 双源确认仍在原位，不动。

    /**
     * 开屏广告数据模型。
     *
     * ★ 9.20.0 适配（dexsql dataset-2 实测）：旧 `ui.splash.ad.model.Splash` 已消失，
     * 继任者是 `tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo`，
     * 其 `isValid()Z` 方法在位（`METHOD_IS_VALID` 可直接复用）。
     */
    const val SPLASH_CLASS = "tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo"

    /** 实时开屏的展示策略。★ 9.20.0：`tv.danmaku.bili.splash.ad.model.SplashShowStrategy`（无 ui 段）。 */
    const val SHOW_STRATEGY_CLASS = "tv.danmaku.bili.splash.ad.model.SplashShowStrategy"

    /** 开屏逻辑汇聚点：读缓存、选片、组装 Fragment、拉起热启动页都在这里。★ 9.18.0：待深挖。 */
    const val HELPER_CLASS = "tv.danmaku.bili.ui.splash.ad.z"

    /** 热启动插屏 Activity（manifest：`theme=AppTheme.HotSplash`、`noHistory=true`）。 */
    const val HOT_SPLASH_ACTIVITY = "tv.danmaku.bili.splash.ad.page.HotSplashActivity"

    /** 活动闪屏存储（把 `EventSplashFragment` 挂进启动页容器）。 */
    const val EVENT_SPLASH_STORAGE = "tv.danmaku.bili.ui.splash.event.EventSplashStorage"

    /**
     * **开屏选片汇聚点**（9.21 新增，最有效的一条）。
     *
     * dex 证据（9.21.0 classes30）：
     * - `MainActivitySplashComponentExtKt.e()` → `SplashManager.a(false, SplashSource.COLD)`；
     * - `MainActivitySplashComponentExtKt` 内另有 `SplashManager.a(false, SplashSource.CALL_UP)`（deeplink）；
     * - `ad/page/HotSplashActivity.java:123` → `SplashManager.a(false, SplashSource.HOT)`。
     *
     * 三条来源（冷启动 / 深链 / 热启动）全部经这一个静态方法选片，返回 `SplashOrder`。
     * 调用方 `MainActivitySplashComponentExtKt.d()` 的结局判定：
     * ```java
     * BaseSplash baseSplashA = z1i2.a(splashOrder);
     * if (splashOrder == null || baseSplashA == null) { …; return false; }  // 不展示开屏
     * ```
     * ⇒ **返回 null = 宿主走「无开屏」分支**，不崩、不黑屏（品牌启动页走
     * `ColdSplashWrapper` / `SplashShellActivity` 的 `SplashContainerFragment`，不经过本方法）。
     */
    const val SPLASH_MANAGER = "tv.danmaku.bili.splash.ad.core.SplashManager"

    // ---- 方法 ---------------------------------------------------------------

    const val METHOD_IS_VALID = "isValid"

    /** `static k(Landroid/app/Activity;)V` —— 7.4.0 热启动插屏唯一拉起口（9.20 已无）。 */
    const val METHOD_HOT_LAUNCH = "k"

    /** `isEmptyAd()Z` —— 9.20.0 `SplashShowStrategy` 的「无广告」判据（代替旧 `isValid`）。 */
    const val METHOD_STRATEGY_VALID = "isEmptyAd"

    /** `g(Landroidx/appcompat/app/AppCompatActivity;)V` —— 活动闪屏唯一挂载口（9.20.0 由 r 改名 g）。 */
    const val METHOD_EVENT_ATTACH = "g"

    /** `static a(Z, SplashSource) LSplashOrder;` —— 9.21 开屏选片汇聚点（返回 null = 不展示）。 */
    const val METHOD_SELECT = "a"

    // ---- 站点号（adblock 号段，接在 site47-54 之后） -------------------------

    /** 路径①：沿用上游 site0（`Splash#isValid`），不重新编号。 */
    const val SITE_SPLASH_VALID = 0

    /** 路径②：实时开屏策略。 */
    const val SITE_SHOW_STRATEGY = 55

    /** 路径③：热启动插屏拉起。 */
    const val SITE_HOT_LAUNCH = 56

    /** 路径④：活动闪屏挂载。 */
    const val SITE_EVENT_SPLASH = 57

    /** 路径⑤：9.21 开屏选片汇聚点（`SplashManager.a`，冷启动/深链/热启动三源合一）。 */
    const val SITE_SPLASH_SELECT = 172

    // ---- 签名（用于 HookRegistry 诊断行） -----------------------------------

    const val SIG_VALID = "$SPLASH_CLASS#$METHOD_IS_VALID"
    const val SIG_STRATEGY = "$SHOW_STRATEGY_CLASS#$METHOD_STRATEGY_VALID"
    const val SIG_HOT_LAUNCH = "$HOT_SPLASH_ACTIVITY#onCreate(Bundle)"
    const val SIG_EVENT_SPLASH = "$EVENT_SPLASH_STORAGE#$METHOD_EVENT_ATTACH(AppCompatActivity)"
    const val SIG_SELECT = "$SPLASH_MANAGER#$METHOD_SELECT(Z,SplashSource)"

    val ALL_SIGS: List<String> = listOf(SIG_VALID, SIG_STRATEGY, SIG_HOT_LAUNCH, SIG_EVENT_SPLASH, SIG_SELECT)

    /** 开关键的**字面量**副本：钩子在宿主进程里跑，`Prefs` 常量变了这里也不该悄悄漂移。 */
    const val SWITCH_KEY = "roam.purify_splash"

    /**
     * 钩子里每一次调用都现查开关（不缓存）。
     *
     * 为什么必须现查：钩子在 `onPackageLoaded` 就要装（见 `Module`），那个时刻 `Prefs` 还没 `init`，
     * 读出来只会是默认值 false。把判定放进拦截器 ⇒ 用户在菜单里开开关**不需要重启**就生效。
     */
    fun shouldBlock(enabled: Boolean): Boolean = enabled

    /** 诊断行文案（`HookRegistry.report()` 里每个人都能看懂哪条路径没装上）。 */
    fun describe(enabled: Boolean, armed: Int, total: Int = ALL_SIGS.size): String {
        val gate = if (enabled) "switch=on" else "switch=off(pass-through)"
        return "splash purify paths armed=$armed/$total ($gate)"
    }
}
