package com.bilipnp.app.feature.adblock

import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.resolve.AnchorResolver
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoListFilter
import com.bilipnp.app.feature.roam.HiddenGateFeature
import com.bilipnp.app.feature.roam.HomeCardFilter
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * 「开屏净化」子系统（2026-12-31 审核修复 P2-2：从 AdblockFeature.kt 搬出，
 * 12 个成员 / 约 240 行）。
 *
 * 内容：installSplash（幂等入口）、site0Splash / site55ShowStrategy / site56HotSplashLaunch /
 * site57EventSplash / site58SplashSelect、purifySplashOn、splashGuard 与 splash 锚点 / F 常量。
 * 原 AdblockFeature 保留 `F` 别名与 `installSplash` 薄委托（见其文件头）。
 */
internal object AdblockSplash {

    internal const val F = HookRegistry.FEATURE_ADBLOCK


    /** 锚点 id（`anchors/anchors.json`）：开屏选片模型 BrandShowInfo/Splash 的 isValid。 */
    private const val ANCHOR_SPLASH_MODEL = "adblock.splash.model"


    /** 锚点 id：实时开屏策略的「无广告」判据（9.20+ `isEmptyAd`）。 */
    private const val ANCHOR_SPLASH_STRATEGY = "adblock.splash.strategy"


    /** 锚点 id：9.21 三源汇聚的静态选片方法（`SplashManager.a(boolean, SplashSource)`）。 */
    private const val ANCHOR_SPLASH_MANAGER = "adblock.splash.manager"


    /** 开屏净化装过一次就不再重装（幂等；早期入口与兜底入口都调这里）。 */
    private val splashGuard = java.util.concurrent.atomic.AtomicBoolean(false)


    /**
     * 「净化开屏页面」独立入口（2026-11-06 重做）。
     *
     * 三个必须点：
     * 1. **早装**：由 `Module.onPackageLoaded` 调（不依赖 DexKit、不依赖 Context）。
     *    旧实现在 `registerFeatures` 里，要等 `DexWarmUp.awaitReady`（真机日志实测 +0.4~3.2s），
     *    而 7.4.0 的开屏选片发生在 `MainActivityV2` / `StartupFragmentV2` 首帧之前 ⇒ 第一次冷启动必然漏。
     * 2. **开关在拦截器里现查**：早装时 `Prefs` 还没 `init`（`sp == null` 只会返回默认 false），
     *    所以这里**不按开关决定装不装**，只在每次调用时读 `roam.purify_splash` —— 顺带让开关免重启生效。
     * 3. **四条路径全装**：见 [SplashAdPaths] 的 dex 证据表（冷启动选片 / 实时策略 / 热启动插屏 / 活动闪屏）。
     */
    fun installSplash(xp: IHookBridge, cl: ClassLoader) {
        if (!splashGuard.compareAndSet(false, true)) return
        site0Splash(xp, cl)
        site55ShowStrategy(xp, cl)
        site56HotSplashLaunch(xp, cl)
        site57EventSplash(xp, cl)
        site58SplashSelect(xp, cl)
    }


    /** 每次调用现查开关（早装时 Prefs 未 init，不能在装钩阶段判定）。 */
    private fun purifySplashOn(): Boolean =
        runCatching { Prefs.bool(Prefs.K_ROAM_PURIFY_SPLASH) }.getOrDefault(false)


    private fun site0Splash(xp: IHookBridge, cl: ClassLoader) {
        val sig = SplashAdPaths.SIG_VALID
        // ★ 2026-12-13 锚点化试点：候选链在 anchors/anchors.json 里维护
        //   （9.20+ BrandShowInfo#isValid → 7.4 Splash#isValid），解析结果按
        //   宿主版本 + 签名缓存。日志 `[anchor] id=adblock.splash.model via=candN`
        //   直接说明这次命中的是哪个候选。
        val r = AnchorResolver.resolveResult(ANCHOR_SPLASH_MODEL, cl)
        val m = r?.method
        val ok = if (m == null) false else runCatching {
            val id = HookRegistry.makeId(F, SplashAdPaths.SITE_SPLASH_VALID, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val on = purifySplashOn()
                    Logger.d("adblock", "splash_model: switch=$on")
                    if (SplashAdPaths.shouldBlock(on)) false else chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SplashAdPaths.SITE_SPLASH_VALID, sig,
            resolved = m != null, armed = ok,
            reason = when {
                ok -> HookRegistry.Reason.armed(
                    "Splash#isValid gate armed via ${r?.via} (${r?.clazz?.name}); switch read per call",
                )
                m == null -> HookRegistry.Reason.miss("anchor miss: ${r?.reason ?: "unknown anchor id"}")
                else -> HookRegistry.Reason.raw("Splash#isValid found but hook threw")
            },
        )
    }

    // ---- site 55：实时开屏策略（路径②） ------------------------------------------
    //
    // dex 证据（file 17）：`ad/z;->s(Context,SplashData,List,Z)Splash` 遍历
    // `SplashData$ShowStrategy` 列表，对每个策略调 `ShowStrategy;->isValid()Z`：
    //   `if-nez v1, :label_003b` / `goto :label_0028`  ⇒ 无效策略直接跳过；
    //   循环走完仍没有有效策略 ⇒ `const/4 v8, 0x0` 返回 null（同方法末尾 "splash has no strategy."）。
    // 只把 isValid 置 false ⇒ 冷启动不再选中任何广告片；生日开屏在方法开头（S()→v()）已单独返回，
    // 不走策略分支，所以仍按宿主原逻辑展示。


    private fun site55ShowStrategy(xp: IHookBridge, cl: ClassLoader) {
        val sig = SplashAdPaths.SIG_STRATEGY
        // ★ 2026-12-13 锚点化：候选链在 anchors/anchors.json（9.20+ SplashShowStrategy#isEmptyAd）。
        val r = AnchorResolver.resolveResult(ANCHOR_SPLASH_STRATEGY, cl)
        val m = r?.method
        val ok = if (m == null) false else runCatching {
            val id = HookRegistry.makeId(F, SplashAdPaths.SITE_SHOW_STRATEGY, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    // 9.20.0：`isEmptyAd()Z` 为 true = 这条策略没有广告 → 冷启动选不中任何广告片。
                    if (SplashAdPaths.shouldBlock(purifySplashOn())) true else chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SplashAdPaths.SITE_SHOW_STRATEGY, sig,
            resolved = m != null, armed = ok,
            reason = when {
                ok -> HookRegistry.Reason.armed("ShowStrategy#isEmptyAd gate armed via ${r?.via} (${r?.clazz?.name})")
                m == null -> HookRegistry.Reason.miss("anchor miss: ${r?.reason ?: "unknown anchor id"}")
                else -> HookRegistry.Reason.raw("SplashShowStrategy#isEmptyAd found but hook threw")
            },
        )
    }

    // ---- site 56：热启动插屏（路径③） --------------------------------------------
    //
    // dex 证据（file 17）：`ad/z;->k(Landroid/app/Activity;)V` 是热启动开屏的**唯一**拉起口：
    //   前置判定：`IDrawerHost.isSplashShowing()` / `instanceof HotSplashActivity` /
    //   青少年模式 / `RestrictedMode(LESSONS,"splash")` / BLKV `last_splash_show_time`（0 直接 return）/
    //   pref `splash_hot_show_interval` 与 `SystemClock.elapsedRealtime()/1000` 的间隔；
    //   通过后：`ad/page/t;->a=true` + `BLRouter.routeTo("bilibili://main/hot-splash")`
    //   （落地页就是 manifest 里 `theme=AppTheme.HotSplash`、`noHistory=true` 的 `HotSplashActivity`，
    //     该 Activity 的 onCreate 直接 `ad/z.F`→`ad/z.G` 挂 `BaseSplash` 子类）。
    // 唯一调用方：`tv/danmaku/bili/ui/splash/service/a$a;->a`（前台切换回调）。
    // 置空 k() ⇒ 热启动插屏再也不拉起；冷启动链路（MainActivityV2/StartupFragmentV2）不受影响，
    // 也不会出现「Activity 起来了但 Fragment 为 null」的崩溃面（我们不动 F/G 的返回值）。


    private fun site56HotSplashLaunch(xp: IHookBridge, cl: ClassLoader) {
        val sig = SplashAdPaths.SIG_HOT_LAUNCH
        val ok = runCatching blk@{
            // 9.20.0：旧的 `ad/z#k(Activity)` 已不存在；改为直接 hook 落地页
            // `HotSplashActivity#onCreate(Bundle)`，开关打开时 finish() 掉。
            val c = Class.forName(SplashAdPaths.HOT_SPLASH_ACTIVITY, false, cl)
            val bundle = Class.forName("android.os.Bundle", false, cl)
            val m = c.getDeclaredMethod("onCreate", bundle)
            val id = HookRegistry.makeId(F, SplashAdPaths.SITE_HOT_LAUNCH, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    if (SplashAdPaths.shouldBlock(purifySplashOn())) {
                        runCatching { (chain.thisObject as? android.app.Activity)?.finish() }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, SplashAdPaths.SITE_HOT_LAUNCH, sig, resolved = true, armed = ok,
            reason = if (ok) "HotSplashActivity#onCreate finished (hot splash never shown)"
            else "HotSplashActivity#onCreate not found")
    }

    // ---- site 57：活动/运营闪屏（路径④） -----------------------------------------
    //
    // dex 证据（file 1 / file 17）：
    //   `main2/StartupFragmentV2$c;->run` → `splash/event/EventSplashStorage;->r(AppCompatActivity)V`
    //   把 `EventSplashFragment` add 进启动页容器；该 Fragment 自带 IjkMediaPlayer、倒计时、点击跳转，
    //   整条链路**不引用** `ad/model/Splash`（EventSplashStorage 的方法集里 0 处 Splash 引用），
    //   所以 site0/site55 对它完全无效 —— 这就是「有时还有广告」的第二类来源。
    // 置空 r() ⇒ 活动闪屏永不挂载。品牌启动图（BrandSplashHelper）是另外一条链路，这里不动。


    private fun site57EventSplash(xp: IHookBridge, cl: ClassLoader) {
        val sig = SplashAdPaths.SIG_EVENT_SPLASH
        var armed = 0
        runCatching {
            val c = Class.forName(SplashAdPaths.EVENT_SPLASH_STORAGE, false, cl)
            // 9.21 实测：`g(Landroidx/appcompat/app/AppCompatActivity;)V`。
            // 不比较 Class 对象身份 —— 宿主的 AppCompatActivity 可能由另一层 ClassLoader 加载，
            // 同名但 `!=`；按参数类型名匹配即可。
            for (m in c.declaredMethods) {
                if (m.name != SplashAdPaths.METHOD_EVENT_ATTACH) continue
                if (m.parameterTypes.size != 1 ||
                    m.parameterTypes[0].name != "androidx.appcompat.app.AppCompatActivity"
                ) continue
                val id = HookRegistry.makeId(F, SplashAdPaths.SITE_EVENT_SPLASH, "$sig#$armed")
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        if (SplashAdPaths.shouldBlock(purifySplashOn())) null else chain.proceed()
                    }
                armed++
            }
        }
        HookRegistry.register(F, SplashAdPaths.SITE_EVENT_SPLASH, sig, resolved = true, armed = armed > 0,
            reason = if (armed > 0) "event-splash attach swallowed ($armed method(s))"
            else "EventSplashStorage#${SplashAdPaths.METHOD_EVENT_ATTACH}(AppCompatActivity) not found")
    }

    // ---- site 58：9.21 开屏选片汇聚点（路径⑤，**最有效的一条**）--------------------
    //
    //
    // 为什么前面四条在 9.21 上都挡不住（真机日志 + 反编译双向确认）：
    // - site0 钩的是 `ui.splash.brand.model.BrandShowInfo#isValid` —— 那是**品牌启动图**
    //   （美化页的替换启动图走这条），不是广告；日志里它一直是 `0 ARMED`，也从没有
    //   「Splash#isValid gate armed」这行；
    // - site55 钩 `SplashShowStrategy#isEmptyAd` —— 9.21 的选片已不在这个类里做判定；
    // - site56 只 finish 热启动落地页 Activity，冷启动链路完全不经过它；
    // - site57 管活动/运营闪屏，与「启动广告」是两条数据源。
    //
    // 9.21 的真实汇聚点（classes30 反编译）：
    //   `MainActivitySplashComponentExtKt.e()` → `SplashManager.a(false, SplashSource.COLD)`
    //   `MainActivitySplashComponentExtKt`     → `SplashManager.a(false, SplashSource.CALL_UP)`
    //   `ad/page/HotSplashActivity.java:123`   → `SplashManager.a(false, SplashSource.HOT)`
    // 三条来源全部经这一个静态方法，返回 `SplashOrder`。
    //
    // 调用方（`MainActivitySplashComponentExtKt.d`）：
    //   `BaseSplash p = z1i2.a(order); if (order == null || p == null) { …; return false; }`
    // ⇒ 直接返回 null = 宿主走「这次没有开屏」分支，**不崩、不黑屏**，也不会误伤品牌启动页
    //   （品牌启动页由 `ColdSplashWrapper` / `SplashShellActivity` 挂 `SplashContainerFragment`，
    //     不经过 SplashManager）。


    private fun site58SplashSelect(xp: IHookBridge, cl: ClassLoader) {
        val sig = SplashAdPaths.SIG_SELECT
        // ★ 2026-12-13 锚点化：`a(boolean, SplashSource)` 的重载区分交给锚点的
        //   `paramTypes` + `isStatic`（anchors/anchors.json），不再在这里写反射筛选。
        val r = AnchorResolver.resolveResult(ANCHOR_SPLASH_MANAGER, cl)
        val m = r?.method
        val ok = if (m == null) false else runCatching {
            val id = HookRegistry.makeId(F, SplashAdPaths.SITE_SPLASH_SELECT, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val on = purifySplashOn()
                    // ★ 2026-12-13 真机诊断：冷启动选片可能早于 `Prefs.init`，
                    //   此时开关读出来是默认 false —— 这条日志用于确认「到底是没拦，
                    //   还是拦了但没打日志」。确认后可降级为只在 on=true 时打。
                    Logger.d("adblock", "splash_select: switch=$on")
                    if (SplashAdPaths.shouldBlock(on)) {
                        Logger.i("adblock", "splash_select: blocked (order=null)")
                        null
                    } else chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SplashAdPaths.SITE_SPLASH_SELECT, sig,
            resolved = m != null, armed = ok,
            reason = when {
                ok -> HookRegistry.Reason.armed(
                    "SplashManager#a(Z,SplashSource) -> null via ${r?.via} (cold/deeplink/hot splash all blocked)",
                )
                m == null -> HookRegistry.Reason.miss("anchor miss: ${r?.reason ?: "unknown anchor id"}")
                else -> HookRegistry.Reason.raw("SplashManager#a(Z,SplashSource) found but hook threw")
            },
        )
        Logger.i("adblock", "splash_select armed=$ok via=${r?.via} site=${SplashAdPaths.SITE_SPLASH_SELECT}")
    }

    // ---- site 1：ViewReply.getRelatesList 过滤 hasCm + 相关推广条目 ---------------


}
