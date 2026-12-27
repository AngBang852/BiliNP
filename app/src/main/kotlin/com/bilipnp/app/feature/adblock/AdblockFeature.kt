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
 *
 * 锚点（7.4.0 逐个核验过，`docs/阶段记录-2026-10-13.md`）：site0-13 + 评论 site14-16
 * 全部在位（评论锚点 classes13 实测），仅以下路径缺失并如实登记 MISSED：
 * - `viewunite.v1.CM` / `viewunite.v1.RelatesFeedReply`（整包 0 描述符，架构评审 A5）
 * - `AdSegment$f`（来源 :440-448 自己注明 7.4.0 缺失，1.4.2 曾因此 abort 整条 installHooks）
 *
 * 行为红线：
 * 1. 过滤**永远新建列表**，绝不 in-place 修改宿主集合（验收 HIGH-5 前例：
 *    CfhPurge 原地删除导致 pager 错位、画面拉伸）。
 * 2. 只处理数据层；播放器内的广告位视图折叠走"bind 完成后 GONE + 压高度"，
 * 3. 谓词判定全部集中在 [AdFilter]（可单测），钩层只做反射接线。
 * 4. 每条判定失败按"非广告"处理（宁可漏放，不可误杀）。
 */
object AdblockFeature {

    // 开屏四类模型/入口的类名与站点号统一收在 [SplashAdPaths]（带 dex 证据表，可单测）。
    private const val VIEW_REPLY = "com.bapis.bilibili.app.view.v1.ViewReply"
    private const val RELATES_FEED_REPLY = "com.bapis.bilibili.app.view.v1.RelatesFeedReply"
    private const val RELATE = "com.bapis.bilibili.app.view.v1.Relate"
    private const val AD_ABS_VIEW = "com.bilibili.ad.adview.AdAbsView" // ★ 9.20.0：旧 com.bilibili.adcommon.biz.AdAbsView 消失
    private const val UPPER_HOLDER = "com.bilibili.ad.adview.videodetail.upper.VideoUpperAdViewHolder"
    private const val NESTED_HOLDER = "com.bilibili.ad.adview.videodetail.upper.nested.AdNestedUpperHolder"
    private const val PEGASUS_PARSER = "com.bilibili.pegasus.api.BaseTMApiParser"
    private const val PEGASUS_BRPC = "com.bilibili.pegasus.utils.BrpcRespConverterKt"
    private const val PEGASUS_CARD = "com.bapis.bilibili.app.card.v1.CardOrBuilder"
    private const val PEGASUS_AD_ITEM = "com.bilibili.pegasus.api.modelv2.AdItem"
    /**
     * ★ 9.18.0 适配：搜索面迁 `com.bilibili.search2.*`（E1 精确复核 SearchResultAll 命中）；
     * BrpcSearchResultConverterKt 在 9.18.0 无 strings 残查命中——继任者待深挖，暂留旧名。
     */
    private const val SEARCH_ITEM = "com.bapis.bilibili.polymer.app.search.v1.Item"
    private const val SEARCH_AV_ITEM = "com.bapis.bilibili.polymer.app.search.v1.AvItem"
    private const val FASTJSON_ARRAY = "com.alibaba.fastjson.JSONArray"
    private const val GENERAL_RESPONSE_CLS = "com.bilibili.okretro.GeneralResponse"

    // 评论链路（classes13 dexdump 实测，2026-10-13 批1）
    private const val REPLY_MOSS = "com.bapis.bilibili.main.community.reply.v1.ReplyMoss"
    private const val REPLY_PKG = "com.bapis.bilibili.main.community.reply.v1."

    private const val F = HookRegistry.FEATURE_ADBLOCK

    /** 锚点 id（`anchors/anchors.json`）：开屏选片模型 BrandShowInfo/Splash 的 isValid。 */
    private const val ANCHOR_SPLASH_MODEL = "adblock.splash.model"

    /** 锚点 id：实时开屏策略的「无广告」判据（9.20+ `isEmptyAd`）。 */
    private const val ANCHOR_SPLASH_STRATEGY = "adblock.splash.strategy"

    /** 锚点 id：9.21 三源汇聚的静态选片方法（`SplashManager.a(boolean, SplashSource)`）。 */
    private const val ANCHOR_SPLASH_MANAGER = "adblock.splash.manager"

    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK)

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

    fun install(xp: IHookBridge, cl: ClassLoader) {
        // 开屏净化：2026-11-06 起由 [installSplash] 统一装（早装 + 四条路径 + 幂等），
        // 这里只是兜底重试 —— 早装成功时它直接返回，不会重复注册。
        installSplash(xp, cl)
        site1RelatesList(xp, cl)
        site2RelatesFeedList(xp, cl)
        site3ViewReplyCm(xp, cl)
        site7ViewUniteMissed()
        site8UpperAdViews(xp, cl)
        site9PegasusParser(xp, cl)
        site12Honor(xp, cl)
        site13LiveOrder(xp, cl)
        siteComments(xp, cl)
        // ★ 2026-12-04：site19 原来**没有任何调用点** —— `adblock.word_search`
        //   （屏蔽评论内的「关键词搜索」行内链接）菜单能点、钩子从未装上，
        //   开关完全无效。补在这里；锚点不在就如实登记 MISSED，不影响别的站点。
        site19CommentWordSearch(xp, cl)
        site18ViewReplyExtras(xp, cl)
        site20RemoveCmdDms(xp, cl)
        site21BlockUpdate(xp, cl)
        site41DmFeedback(xp, cl)
        // ★ 2026-12-04：site43/44 同样从未被调用 —— 「按类型净化搜索结果」整条链
        //   （同步改返回值 + 异步代理 handler）一直没有装钩，开关无效。补在这里。
        site43SearchPurify(xp, cl)
        site45SearchPurifyPage(xp, cl)
        site46BangumiAds(xp, cl)
        // site57-61：净化搜索页面的宿主数据面（默认关键词 moss 钩 / stardust extra 置空 /
        // 热搜+发现 square 解析器 / 发现 guessRecommend 回调）。2026-11-06 补 —— site45 的
        // okhttp 改写对 7.4.0 的三条数据源一条都命中不了，取证与实现见 [SearchPurifyHost] 文件头。
        // ★ 主装载点已提前到 Module.onPackageLoaded（installEarly，修复首装竞态 +
        //   首次进搜索页残留词）；这里只是兜底重试 —— 早装成功时它直接返回，不会重复注册。
        site57SearchPurifyHost(xp, cl)
        // site47-54（AB 配置面 / blconfig 覆盖）**故意不在这里装**：它必须早于 DexKit 就绪。
        // 宿主主进程启动后 ~1.2s 就会读 blconfig 布尔值，而本循环要等 `DexWarmUp.awaitReady`
        // （实测 +3.2s）才轮到 adblock ⇒ 放这里等于错过全部启动期读取，覆盖表形同虚设。
        // 实际装载点：`Module.onHostReady` 里 DexKit 之前那一段（见 [AbConfigFeature.install]）。
        Logger.i("adblock", HookRegistry.report())
    }

    /**
     * site 41：屏蔽弹幕氛围反馈（`/x/v2/dm/qoe/show` → 固定 `show=false`）。
     * 实现在 [DmFeedbackFeature]（挂在 moss okhttp 汇聚点上重建响应体）。
     */
    private fun site41DmFeedback(xp: IHookBridge, cl: ClassLoader) {
        DmFeedbackFeature.install(xp, cl)
    }

    // site42「隐藏右上角热门活动图标」已删除（2026-12-13 清理，功能下线）。

    /** site43/44：按类型净化搜索结果（同步改返回值 + 异步代理 handler，见 [SearchPurifyFeature]）。 */
    /**
     * 9.21 entryOnly 主进程单独安装「净化搜索结果」的 site11（CM 广告过滤）。
     * 不装整套 AdblockFeature，避免重复 site45/57 钩子。
     */
    fun installSearchResultClean(xp: IHookBridge, cl: ClassLoader) {
    }

    private fun site43SearchPurify(xp: IHookBridge, cl: ClassLoader) {
        SearchPurifyFeature.install(xp, cl)
    }

    /** site45：净化搜索页面（okhttp 响应体 JSON 改写，见 [SearchPurifyPageFeature]）。 */
    private fun site45SearchPurifyPage(xp: IHookBridge, cl: ClassLoader) {
        SearchPurifyPageFeature.install(xp, cl)
    }

    /** site46：屏蔽番剧页面广告（okhttp 响应体 JSON 改写，见 [BangumiAdsFeature]）。 */
    private fun site46BangumiAds(xp: IHookBridge, cl: ClassLoader) {
        BangumiAdsFeature.install(xp, cl)
    }

    /** site57-61：净化搜索页面 · 宿主数据面（默认关键词/extra/热搜/发现，见 [SearchPurifyHost]）。 */
    private fun site57SearchPurifyHost(xp: IHookBridge, cl: ClassLoader) {
        SearchPurifyHost.install(xp, cl)
    }

    // site47-54（AB 配置面）在本类里**没有**安装函数体，也不在 [install] 里调用 ——
    // 装载点在 `Module.onHostReady`（DexKit 之前）。六个键横跨 adblock / roam 两面，
    // 但只有一个钩子对象：登记仍走 adblock 号段（47-54），每条覆盖各自的开关分别受
    // `feat.adblock` / `feat.roam` 本体闸约束（[AbConfigFeature.switches]）。

    // ---- site 0：开屏广告选片（路径①，dex：`ad/z;->v(List)` 逐项调 `Splash#isValid`） ------
    //
    // 7.4.0 实证（file 17，`_scratch/phone-bili-base-20261026.apk`）：
    //   `ad/z;->v(Ljava/util/List;)LSplash;` 对每张候选图先看 `isBirthSplash()`（生日图绕过），
    //   再看 `isValid()` 与本地文件是否落地；`n0(Splash,Context)`/`v0(Context,List)` 同款。
    // 因此 `isValid -> false` = 非生日候选全部被剔掉，生日开屏（宿主刻意保留的仪式感）不受影响。
    // ★ 开关在拦截器里现查：早装时 Prefs 还没 init，装钩阶段读不到真实值。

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

    /**
     * relate 域只应用 home 过滤器的**标题关键词/正则**维度（保守，见
     * [HomeCardFilter.shouldFilterRelate]）；返回 null = 未开启或未配置关键词。
     * 分隔符集合与 [HomeFilterConfig] 一致（`,`, `，`, `\n`, `、`）。
     */
    private fun relateTitleFilter(): ((String?) -> Boolean)? {
    // 「按关键词过滤（视频下方推荐）」已删除。
        return null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun relateTitleFilterRemoved(): ((String?) -> Boolean)? {
        if (!Prefs.bool(Prefs.K_ROAM_ALSO_RELATE)) return null
        val keywords = Prefs.string("roam.home.title")
            .split(',', '，', '\n', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (keywords.isEmpty()) return null
        val cfg = HomeCardFilter.Config(titleKeywords = keywords)
        val regexes = HomeCardFilter.CompiledRegexes(
            title = HomeCardFilter.compile(keywords, Prefs.bool("roam.home.title_regex"))
        )
        return { title -> HomeCardFilter.shouldFilterRelate(title, cfg, regexes) }
    }

    private fun site1RelatesList(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#getRelatesList"
        val promoOn = Prefs.bool(Prefs.K_ADBLOCK_RELATE_PROMO, true)
        val kw = relateTitleFilter()
        // 「移除视频下方所有内容」模式
        val relateMode = AdFilter.normalizeRelateMode(Prefs.string(Prefs.K_ROAM_RELATE_MODE, "off"))
        // 过滤优先级：nothing > only_av > relateMode（nothing 清空全部）。
        // 「仅UP主投稿视频 / 移除所有内容」已删除，不再读取旧配置。
        val sweepAll = relateMode == "nothing"
        val avOnly = !sweepAll && relateMode == "only_av"
        val ok = runCatching blk@{
            val reply = Class.forName(VIEW_REPLY, false, cl)
            val relate = Class.forName(RELATE, false, cl)
            val hasCm = relate.getDeclaredMethod("hasCm")
            val getGoto = if (promoOn || avOnly) runCatching {
                relate.getDeclaredMethod("getGoto")
            }.getOrNull() else null
            // 联动开关开着但 getTitle 反射不到 ⇒ 关键词维度静默不上（宁漏勿误杀）
            val getTitle = if (kw != null) runCatching {
                relate.getDeclaredMethod("getTitle")
            }.getOrNull() else null
            val m = reply.getDeclaredMethod("getRelatesList")
            val id = HookRegistry.makeId(F, 1, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    if (sweepAll) {
                        // 清空全部推荐：新建空列表，绝不动宿主原集合（行为红线 1）
                        return@intercept emptyList<Any?>()
                    }
                    val filtered = filterAfter(r) { item ->
                        runCatching {
                            if (hasCm.invoke(item) == true) return@runCatching true
                            if (kw != null && getTitle != null) {
                                val t = getTitle.invoke(item) as? String
                                if (kw(t)) return@runCatching true
                            }
                            val g = getGoto?.invoke(item) as? String
                            if (avOnly) {
                                // 只保留普通视频（goto=av，宁漏勿误杀：取不到 goto 就保留）
                                return@runCatching g != null && g != "av"
                            }
                            g != null && AdFilter.isPromoGoto(g)
                        }.getOrDefault(false)
                    }
                    filtered
                }
            true
        }.getOrElse { false }
        val kwWhy = when {
            kw == null -> ""
            ok -> " + home title keywords"
            else -> " (keyword relay failed: getTitle not found)"
        }
        val modeWhy = when {
            sweepAll -> " + relate=wipeAll"
            avOnly -> " + relate=only_av"
            else -> ""
        }
        val why = when {
            !ok -> "getRelatesList not found"
            promoOn -> "legacy relates filtered by hasCm + promo goto (game/course/cheese/mall)$kwWhy$modeWhy"
            else -> "legacy relates filtered by hasCm (promo filter disabled by config)$kwWhy$modeWhy"
        }
        HookRegistry.register(F, 1, sig, resolved = true, armed = ok, reason = why)
    }

    // ---- site 2：RelatesFeedReply.getListList 过滤 --------------------------------

    private fun site2RelatesFeedList(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$RELATES_FEED_REPLY#getListList"
        val kw = relateTitleFilter()
        val ok = runCatching blk@{
            val feed = Class.forName(RELATES_FEED_REPLY, false, cl)
            val relate = Class.forName(RELATE, false, cl)
            val hasCm = relate.getDeclaredMethod("hasCm")
            val getTitle = if (kw != null) runCatching {
                relate.getDeclaredMethod("getTitle")
            }.getOrNull() else null
            val m = feed.getDeclaredMethod("getListList")
            val id = HookRegistry.makeId(F, 2, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    filterAfter(r) { item ->
                        runCatching {
                            if (runIsLegacyAd(item, hasCm)) return@runCatching true
                            if (kw != null && getTitle != null) {
                                val t = getTitle.invoke(item) as? String
                                if (kw(t)) return@runCatching true
                            }
                            false
                        }.getOrDefault(false)
                    }
                }
            true
        }.getOrElse { false }
        val kwWhy = when {
            kw == null -> ""
            ok -> " + home title keywords"
            else -> " (keyword relay failed: getTitle not found)"
        }
        HookRegistry.register(F, 2, sig, resolved = true, armed = ok,
            reason = if (ok) "relates feed filtered by hasCm$kwWhy" else "getListList not found")
    }

    // ---- site 3：ViewReply 的 CM 常量（4 个方法） ----------------------------------

    private fun site3ViewReplyCm(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#cm-constants"
        var armed = 0
        val errors = mutableListOf<String>()
        runCatching {
            val reply = Class.forName(VIEW_REPLY, false, cl)
            val anyCls = Class.forName("com.google.protobuf.Any", false, cl)
            val emptyAny = anyCls.getDeclaredMethod("getDefaultInstance").invoke(null)

            fun const(name: String, value: Any?): Boolean = runCatching {
                replace(xp, F, 3, "$sig#$name", reply.getDeclaredMethod(name)) { value }
                true
            }.getOrElse { false }

            if (const("getCmsList", emptyList<Any>())) armed++
            else errors += "getCmsList"
            if (const("getCmsCount", 0)) armed++
            else errors += "getCmsCount"
            if (const("hasCmUnderPlayer", false)) armed++
            else errors += "hasCmUnderPlayer"
            if (const("getCmUnderPlayer", emptyAny)) armed++
            else errors += "getCmUnderPlayer"
        }.onFailure { errors += it.javaClass.simpleName }

        HookRegistry.register(F, 3, sig, resolved = true, armed = armed == 4,
            reason = if (armed == 4) "4 CM constants neutralized" else "armed $armed/4, missing=${errors.joinToString(",")}")
    }

    // ---- site 4：helper.f.b() 之后清空模型里的广告字段 ------------------------------




    private fun site7ViewUniteMissed() {
        HookRegistry.register(F, 7, "com.bapis.bilibili.app.viewunite.v1.CM", resolved = false, armed = false,
            reason = "viewunite package has 0 descriptors on 7.4.0 (audit A5); RelatesFeedReply/RelateCard/CM all absent")
    }

    // ---- site 8：播放器上方广告视图折叠（bind 完成后 GONE + 压高度） ------------------

    private fun site8UpperAdViews(xp: IHookBridge, cl: ClassLoader) {
        val sig = "upper-ad-views"
        // ★ 9.20.0 适配（dexsql dataset-2 实测）：
        //   旧门控 AdAbsView.M() 在新版不存在（AdAbsView 已 Kotlin 化，没有任何无参方法）；
        //   替代：类在位即通过，根 View 用同形状的 getAdRoot()Landroid/view/View;。
        //   holder 的绑定完成回调在 9.20 是 A()V（旧 a0()V）。
        val adAbsCls = runCatching { Class.forName(AD_ABS_VIEW, false, cl) }.getOrNull()
        if (adAbsCls == null) {
            HookRegistry.register(F, 8, sig, resolved = false, armed = false,
                reason = "9.20: $AD_ABS_VIEW not found")
            return
        }
        val rootGetter = runCatching { adAbsCls.getMethod("getAdRoot") }.getOrNull()
        if (rootGetter == null) {
            HookRegistry.register(F, 8, sig, resolved = false, armed = false,
                reason = "9.20: AdAbsView#getAdRoot() not found")
            return
        }
        var armed = 0
        for ((cls, name) in listOf(UPPER_HOLDER to "A", NESTED_HOLDER to "A")) {
            val ok = runCatching {
                val holder = Class.forName(cls, false, cl)
                val m = holder.getDeclaredMethod(name)
                val id = HookRegistry.makeId(F, 8, "$cls#$name")
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            // ★★ 2026-12-04 修：`getAdRoot` 声明在 `AdAbsView` 上，而
                            //   `chain.thisObject` 是 **holder**（`VideoUpperAdViewHolder` /
                            //   `AdNestedUpperHolder`），两者没有继承关系 ⇒ 原来
                            //   `rootGetter.invoke(chain.thisObject)` 必抛
                            //   `IllegalArgumentException` 被 runCatching 吞掉，
                            //   site8「折叠广告位」**一次都没真正执行过**（只剩两条空钩子）。
                            //   现在从 holder 的 itemView 子树里找真正的 AdAbsView 实例再调。
                            val adAbs = findAdAbsView(chain.thisObject, adAbsCls)
                            if (adAbs != null) {
                                val root = rootGetter.invoke(adAbs)
                                if (root is View) collapseAdView(root)
                            }
                        }
                        r
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }
        HookRegistry.register(F, 8, sig, resolved = true, armed = armed > 0,
            reason = "holders collapsed: $armed/2 (bind-finish GONE, no global setVisibility hook)")
    }

    /**
     * 在 holder 的 `itemView` 子树里找第一个 `AdAbsView` 实例（找不到返回 null）。
     *
     * site8 的 holder（`VideoUpperAdViewHolder` / `AdNestedUpperHolder`）**本身不是**
     * `AdAbsView` —— 真正的实例是它 itemView 里的某个子 View，所以不能直接对 holder
     * 调 `getAdRoot`（见 [site8UpperAdViews] 的注释）。
     */
    private fun findAdAbsView(holder: Any?, adAbsCls: Class<*>): Any? {
        val itemView = runCatching {
            com.bilipnp.app.feature.compat.CompatReflect.getField(holder, "itemView") as? View
        }.getOrNull() ?: return null
        val queue = ArrayDeque<View>()
        queue.add(itemView)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 256) {
            val v = queue.removeFirst()
            if (adAbsCls.isInstance(v)) return v
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return null
    }

    // ---- site 9：Pegasus 解析器原始 JSON 入参过滤 -----------------------------------

    private fun site9PegasusParser(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$PEGASUS_PARSER#json-input"
        val ok = runCatching blk@{
            // ★ 2026-11-26 9.20：旧 `com.bilibili.pegasus.api.BaseTMApiParser` 整类消失
            //   （只剩 `$doHandleData$1` 内部类），实际 JSON→BasicIndexItem 解析器是
            //   默认包里的 `rgf`：`rgf#a(JSONArray)ArrayList`（`lso2#b(ResponseBody)` 里调用）。
            //   先认 9.20 的 rgf，再回退旧类名（旧宿主仍可用）。
            val parser = runCatching { Class.forName("rgf", false, cl) }.getOrNull()
                ?: Class.forName(PEGASUS_PARSER, false, cl)
            val arrCls = Class.forName(FASTJSON_ARRAY, false, cl)
            val ctor: Constructor<*> = arrCls.getDeclaredConstructor()
            ctor.isAccessible = true
            var hit = false
            for (m in parser.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size == 1 && pts[0] == arrCls && List::class.java.isAssignableFrom(m.returnType)) {
                    val id = HookRegistry.makeId(F, 9, "${parser.name}#${m.name}(jsonArray)")
                    xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val src = chain.getArg(0) as? List<*>
                            val filtered = src?.let { filterList(it) { item -> item != null && isJsonAd(item) } }
                            if (filtered != null) {
                                val replacement = ctor.newInstance()
                                @Suppress("UNCHECKED_CAST")
                                (replacement as MutableList<Any?>).addAll(filtered)
                                chain.proceed(arrayOf(replacement))
                            } else {
                                chain.proceed()
                            }
                        }
                    hit = true
                    break // 只钩第一个匹配签名的方法
                }
            }
            hit
        }.getOrElse { false }
        HookRegistry.register(F, 9, sig, resolved = true, armed = ok,
            reason = if (ok) "pegasus raw-json ads filtered on parser input (rgf#a / legacy BaseTMApiParser)" else "no (JSONArray)->List method on parser")
    }

    // ---- site 10：Pegasus brpc 转换器（入参过滤 + 输出过滤） ------------------------



    private data class CommentSite(
        val site: Int,
        val methodName: String,
        val reqType: String,
        val replyType: String,
        val alsoTop: Boolean,
    )

    private val COMMENT_SITES = listOf(
        CommentSite(14, "mainList", "${REPLY_PKG}MainListReq", "${REPLY_PKG}MainListReply", true),
        CommentSite(15, "dialogList", "${REPLY_PKG}DialogListReq", "${REPLY_PKG}DialogListReply", false),
        CommentSite(16, "previewList", "${REPLY_PKG}PreviewListReq", "${REPLY_PKG}PreviewListReply", false),
    )

    private fun siteComments(xp: IHookBridge, cl: ClassLoader) {
        // 只保留 onlyAt / goods / feedback 三项评论过滤。
        val onlyAt = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_ONLYAT, false)
        val goods = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_GOODS, false)
        val commentFeedback = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_FEEDBACK, false)
        val configured = onlyAt || goods || commentFeedback

        if (!configured) {
            for (p in COMMENT_SITES) {
                HookRegistry.register(F, p.site, p.methodName, resolved = true, armed = false,
                    reason = "no filter configured")
            }
            HookRegistry.register(F, 17, "replyMoss-async", resolved = true, armed = false,
                reason = "(Req,MossResponseHandler) overloads unhooked; delivery path unverified (§5.1.3)")
            return
        }

        var asyncArmed = 0
        val ok = runCatching blk@{
            val moss = Class.forName(REPLY_MOSS, false, cl)
            val replyInfoCls = Class.forName("${REPLY_PKG}ReplyInfo", false, cl)
            val contentCls = Class.forName("${REPLY_PKG}Content", false, cl)
            val getContent = replyInfoCls.getDeclaredMethod("getContent")
            val getMessage = contentCls.getDeclaredMethod("getMessage")

            // goodsPrefetchedCache）与 appUrlSchema。宿主 7.4.0 上这些字段名未经 dex 证实，
            // 故**每一环都 runCatching**：拿不到就退化成「只按正文里的带货短链判定」，
            // 绝不因为反射失败而误杀（fail-open）。
            val urlsGetter = runCatching { contentCls.getDeclaredMethod("getUrlsMap") }.getOrNull()

            fun probeOf(url: Any?): CommentFilter.UrlProbe {
                if (url == null) return CommentFilter.UrlProbe(null, false, 0L, 0L, true)
                val cls = url.javaClass
                val schema = runCatching { cls.getMethod("getAppUrlSchema").invoke(url) as? String }.getOrNull()
                val hasExtra = runCatching { cls.getMethod("hasExtra").invoke(url) as? Boolean }.getOrNull() ?: false
                val extra = if (hasExtra) runCatching { cls.getMethod("getExtra").invoke(url) }.getOrNull() else null

                fun longOf(name: String): Long =
                    if (extra == null) 0L
                    else runCatching { (extra.javaClass.getMethod(name).invoke(extra) as? Number)?.toLong() }
                        .getOrNull() ?: 0L

                val cacheEmpty = if (extra == null) true else
                    runCatching { (extra.javaClass.getMethod("getGoodsPrefetchedCache").invoke(extra) as? String)?.isEmpty() }
                        .getOrNull() ?: true

                return CommentFilter.UrlProbe(
                    appUrlSchema = schema,
                    hasExtra = hasExtra,
                    goodsCmControl = longOf("getGoodsCmControl"),
                    goodsItemId = longOf("getGoodsItemId"),
                    goodsPrefetchedCacheEmpty = cacheEmpty,
                )
            }

            fun goodsProbes(item: Any?): List<CommentFilter.UrlProbe> {
                if (urlsGetter == null) return emptyList()
                val map = runCatching { urlsGetter.invoke(getContent.invoke(item)) as? Map<*, *> }
                    .getOrNull() ?: return emptyList()
                return runCatching { map.values.map { probeOf(it) } }.getOrDefault(emptyList())
            }

            fun clearFeedbackQoe(reply: Any?) {
                if (reply == null) return
                runCatching {
                    val qoe = reply.javaClass.getMethod("getQoe").invoke(reply) ?: return
                    val v = runCatching { (qoe.javaClass.getMethod("getTypeValue").invoke(qoe) as? Number)?.toInt() }
                        .getOrNull()
                        ?: runCatching { (qoe.javaClass.getMethod("getType").invoke(qoe) as? Enum<*>)?.ordinal }
                            .getOrNull() ?: -1
                    if (!CommentFilter.isFeedbackQoe(v)) return
                    reply.javaClass.getMethod("clearQoe").invoke(reply)
                }
            }

            val pred: (Any?) -> Boolean = { item ->
                runCatching {
                    val text = getMessage.invoke(getContent.invoke(item)) as? String
                    if (onlyAt && CommentFilter.isOnlyAtMessage(text)) return@runCatching true
                    if (goods && CommentFilter.isGoodsComment(text, goodsProbes(item))) return@runCatching true
                    false
                }.getOrDefault(false)
            }

            for (p in COMMENT_SITES) {
                val req = Class.forName(p.reqType, false, cl)
                val replyCls = Class.forName(p.replyType, false, cl)
                // ★ 2026-11-26 9.20：Moss 同步重载统一改名 `xxx` → `executeXxx`
                //   （和 playView → executePlayView 同源）；旧名只剩 (Req,Handler)V 异步重载。
                //   先找 executeXxx，再回退旧名（旧宿主仍用原名）。
                val execName = "execute" + p.methodName.replaceFirstChar { it.uppercaseChar() }
                val m = runCatching { moss.getDeclaredMethod(execName, req) }
                    .getOrElse { moss.getDeclaredMethod(p.methodName, req) }
                val getReplies = replyCls.getDeclaredMethod("getRepliesList")
                val sig = "${p.methodName}(${p.reqType.substringAfterLast('.')})->${p.replyType.substringAfterLast('.')}"
                val diag = java.util.concurrent.atomic.AtomicInteger(0)
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, p.site, sig))
                    .intercept { chain ->
                        if (diag.get() < 3) Logger.d("ui", "replySync enter site=" + p.site)
                        val r = chain.proceed() ?: return@intercept null
                        val before = runCatching { (getReplies.invoke(r) as? List<*>)?.size ?: -1 }
                            .getOrDefault(-1)
                        var msg: Any = refilterProtoList(r, getReplies, "clearReplies", "addAllReplies", pred) ?: r
                        if (p.alsoTop) {
                            val getTop = runCatching { msg.javaClass.getDeclaredMethod("getTopRepliesList") }.getOrNull()
                            if (getTop != null) {
                                msg = refilterProtoList(msg, getTop, "clearTopReplies", "addAllTopReplies", pred) ?: msg
                            }
                        }
                        if (commentFeedback && p.alsoTop) clearFeedbackQoe(msg)
                        if (diag.getAndIncrement() < 6) {
                            val after = runCatching { (getReplies.invoke(msg) as? List<*>)?.size ?: -1 }
                                .getOrDefault(-1)
                            val atCount = runCatching {
                                (getReplies.invoke(msg) as? List<*>)?.count { item ->
                                    val t = runCatching {
                                        getMessage.invoke(getContent.invoke(item)) as? String
                                    }.getOrNull()
                                    t != null && t.trimStart().startsWith("@")
                                } ?: 0
                            }.getOrDefault(0)
                            Logger.d("ui", "comment site=" + p.site + " before=" + before + " after=" + after +
                                    " atLeft=" + atCount + " onlyAt=" + onlyAt,
                            )
                        }
                        msg
                    }
                HookRegistry.register(F, p.site, sig, resolved = true, armed = true,
                    reason = "comment list filtered (onlyAt=$onlyAt" +
                        (if (goods) ", goods=true(urlsMap=${urlsGetter != null})" else "") +
                        (if (commentFeedback) ", comment_feedback=true" else "") + ")")
            }
            // ---- site 17：三个 (Req, MossResponseHandler) 异步重载（handler 代理过滤） --------
            // 诊断（9.24）：确认评论列表到底走哪条入口。KReplyMoss.mainList 是协程包装，
            // 若宿主改走它，sync/async 两条钩子都看不到 —— 先打点再决定落点。
            runCatching {
                val k = Class.forName("${REPLY_PKG}KReplyMoss", false, cl)
                for (km in k.declaredMethods.filter {
                    it.name in setOf("mainList", "dialogList", "previewList") &&
                        it.parameterCount in setOf(2, 5)
                }) {
                    val label = "kmoss.${km.name}/${km.parameterCount}"
                    runCatching {
                        xp.hook(km).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, 17, label))
                            .intercept { chain ->
                                Logger.d("ui", "KReplyMoss hit " + label)
                                chain.proceed()
                            }
                    }.onFailure { Logger.d("adblock", "$label hook failed: ${it.javaClass.simpleName}") }
                }
            }.onFailure { Logger.d("adblock", "KReplyMoss probe: ${it.javaClass.simpleName}") }
            // ---- 9.24：评论列表改走 KReplyMoss（kotlinx 协程封装，内部用 kf01 回调） ----
            // 真机探针：`KReplyMoss hit kmoss.mainList/2|/5`，而 proto 的 executeMainList /
            // mainList(Req,Handler) 一次都没进 —— 所以旧的两条链在 9.24 全是死钩子。
            // 这里在 K 模型的回调边界过滤：KMainListReply.getReplies()/getTopReplies() 是可变 List，
            // 直接原地删除命中项，不动其它字段（不重建 29 参数的 data class）。
            var kArmed = 0
            val kGetProbe = java.util.concurrent.atomic.AtomicInteger(0)
            val kCbProbe = java.util.concurrent.atomic.AtomicInteger(0)
            val kDiagProbe = java.util.concurrent.atomic.AtomicInteger(0)
            runCatching {
                fun textOfK(item: Any?): String? = runCatching {
                    val content = item!!.javaClass.getMethod("getContent").invoke(item)
                    content?.javaClass?.getMethod("getMessage")?.invoke(content) as? String
                }.getOrNull()

                // ---- 2026-12-27：K 模型（9.24+）带货评论判定 ----------------------------
                // 旧实现这里只做了 onlyAt，注释写「K 模型的带货字段与 proto 不同」—— 实测 9.25
                // dexdump（classes39.dex）KReplyInfo.getContent() -> KContent：
                //   - getCardInfo() -> KGoodsCardInfo?（评论挂的商品卡，没挂卡时为 null）
                //   - getUrls() -> Map<String, KUrl>；KUrl.getAppUrlSchema() 同 proto；
                //     KUrl.getExtra() -> KUrl$KExtra?（可空），字段 goodsItemId(1) /
                //     goodsPrefetchedCache(2) / goodsShowType(3) / goodsCmControl(5) 与 proto 同构。
                // 所以 K 模型可以直接复用 CommentFilter.isGoodsComment，再补上 proto 没有处理的 cardInfo。
                fun probeOfK(url: Any?): CommentFilter.UrlProbe {
                    if (url == null) return CommentFilter.UrlProbe(null, false, 0L, 0L, true)
                    val cls = url.javaClass
                    val schema = runCatching { cls.getMethod("getAppUrlSchema").invoke(url) as? String }.getOrNull()
                    val extra = runCatching { cls.getMethod("getExtra").invoke(url) }.getOrNull()
                    fun longOf(name: String): Long =
                        if (extra == null) 0L
                        else runCatching { (extra.javaClass.getMethod(name).invoke(extra) as? Number)?.toLong() }
                            .getOrNull() ?: 0L
                    val cacheEmpty = if (extra == null) true else
                        runCatching { (extra.javaClass.getMethod("getGoodsPrefetchedCache").invoke(extra) as? String)?.isEmpty() }
                            .getOrNull() ?: true
                    return CommentFilter.UrlProbe(
                        appUrlSchema = schema,
                        hasExtra = extra != null,
                        goodsCmControl = longOf("getGoodsCmControl"),
                        goodsItemId = longOf("getGoodsItemId"),
                        goodsPrefetchedCacheEmpty = cacheEmpty,
                    )
                }

                fun goodsK(item: Any?): Boolean {
                    if (item == null) return false
                    val content = runCatching {
                        item.javaClass.getMethod("getContent").invoke(item)
                    }.getOrNull() ?: return false
                    val text = runCatching {
                        content.javaClass.getMethod("getMessage").invoke(content) as? String
                    }.getOrNull()
                    // 商品卡：cardInfo 非空且带任一有效字段（name/jumpLink/schemaUrl/cardType）才算，
                    // 避免把服务端下发的空壳 KGoodsCardInfo() 误判成带货。
                    val card = runCatching {
                        content.javaClass.getMethod("getCardInfo").invoke(content)
                    }.getOrNull()
                    if (card != null) {
                        val meaningful = runCatching {
                            val name = card.javaClass.getMethod("getName").invoke(card) as? String
                            val jump = card.javaClass.getMethod("getJumpLink").invoke(card) as? String
                            val schema = card.javaClass.getMethod("getSchemaUrl").invoke(card) as? String
                            val type = (card.javaClass.getMethod("getCardType").invoke(card) as? Number)?.toInt() ?: 0
                            !name.isNullOrEmpty() || !jump.isNullOrEmpty() || !schema.isNullOrEmpty() || type != 0
                        }.getOrDefault(false)
                        if (meaningful) return true
                    }
                    val urls = runCatching {
                        content.javaClass.getMethod("getUrls").invoke(content) as? Map<*, *>
                    }.getOrNull()
                    val probes = urls?.values?.mapNotNull { u -> runCatching { probeOfK(u) }.getOrNull() }
                        ?: emptyList()
                    return CommentFilter.isGoodsComment(text, probes)
                }

                // 诊断：前 24 条打印 K 模型字段摘要（正文长度 / 商品卡 / 链接 / extra），
                // 只输出长度、布尔与非敏感前缀，避免评论正文与长 id 落明文日志。
                fun kdiag(item: Any?, where: String) {
                    if (kDiagProbe.getAndIncrement() >= 24) return
                    runCatching {
                        val content = item!!.javaClass.getMethod("getContent").invoke(item) ?: return@runCatching
                        val text = content.javaClass.getMethod("getMessage").invoke(content) as? String
                        val card = content.javaClass.getMethod("getCardInfo").invoke(content)
                        val cardDesc = if (card == null) "none" else {
                            val name = runCatching { card.javaClass.getMethod("getName").invoke(card) as? String }.getOrNull()
                            val type = runCatching { (card.javaClass.getMethod("getCardType").invoke(card) as? Number)?.toInt() }.getOrNull()
                            val jump = runCatching { card.javaClass.getMethod("getJumpLink").invoke(card) as? String }.getOrNull()
                            "type=" + type + ",nameLen=" + (name?.length ?: -1) + ",jumpLen=" + (jump?.length ?: -1)
                        }
                        val urls = runCatching { content.javaClass.getMethod("getUrls").invoke(content) as? Map<*, *> }.getOrNull()
                        val sb = StringBuilder()
                        sb.append("Kdiag ").append(where)
                            .append(" textLen=").append(text?.length ?: -1)
                            .append(" card=").append(cardDesc)
                            .append(" links=").append(urls?.size ?: -1)
                        urls?.values?.forEachIndexed { i, u ->
                            if (i >= 4) return@forEachIndexed
                            val schema = runCatching { u?.javaClass?.getMethod("getAppUrlSchema")?.invoke(u) as? String }.getOrNull() ?: ""
                            val extra = runCatching { u?.javaClass?.getMethod("getExtra")?.invoke(u) }.getOrNull()
                            sb.append(" L").append(i).append("[schema=").append(schema.substringBefore('?').take(48)).append(" extra=")
                            if (extra == null) sb.append("none")
                            else {
                                val cm = runCatching { (extra.javaClass.getMethod("getGoodsCmControl").invoke(extra) as? Number)?.toLong() }.getOrNull() ?: 0L
                                val itemId = runCatching { (extra.javaClass.getMethod("getGoodsItemId").invoke(extra) as? Number)?.toLong() }.getOrNull() ?: 0L
                                val cache = runCatching { extra.javaClass.getMethod("getGoodsPrefetchedCache").invoke(extra) as? String }.getOrNull()
                                sb.append("cm=").append(cm)
                                    .append(",itemNz=").append(itemId != 0L)
                                    .append(",cacheLen=").append(cache?.length ?: -1)
                            }
                            sb.append("]")
                        }
                        Logger.d("ui", sb.toString())
                    }
                }

                fun hitK(item: Any?): Boolean {
                    val text = textOfK(item)
                    if (onlyAt && CommentFilter.isOnlyAtMessage(text)) return true
                    return goods && runCatching { goodsK(item) }.getOrDefault(false)
                }

                fun filterK(reply: Any?): Int {
                    if (reply == null) return 0
                    var dropped = 0
                    for (getter in listOf("getReplies", "getTopReplies")) {
                        val list = runCatching {
                            reply.javaClass.getMethod(getter).invoke(reply) as? MutableList<Any?>
                        }.getOrNull() ?: continue
                        if (list.isEmpty()) continue
                        val before = list.size
                        val it = list.iterator()
                        while (it.hasNext()) {
                            val item = it.next()
                            val hit = (onlyAt && CommentFilter.isOnlyAtMessage(textOfK(item))) ||
                                (goods && runCatching { goodsK(item) }.getOrDefault(false))
                            if (hit) {
                                it.remove()
                                dropped++
                            }
                        }
                        if (dropped > 0) {
                            Logger.d("ui", "Kfilter $getter before=$before after=${list.size}",)
                        }
                    }
                    return dropped
                }

                // ★ 兜底铁律：不管走 /2 直连回调还是 /5 协程回调，UI 最终都要调
                //   `KMainListReply#getReplies()` / `getTopReplies()` 取列表 —— 在这两个 getter 上
                //   返回**过滤后的新列表**，覆盖所有入口（含缓存重放），且不改宿主对象。
                for (replyName in listOf("KMainListReply", "KDialogListReply", "KPreviewListReply")) {
                    val rc = runCatching { Class.forName(REPLY_PKG + replyName, false, cl) }.getOrNull() ?: continue
                    for (getter in listOf("getReplies", "getTopReplies")) {
                        val gm = runCatching { rc.getDeclaredMethod(getter) }.getOrNull() ?: continue
                        runCatching {
                            gm.isAccessible = true
                            xp.hook(gm).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                                .setId(HookRegistry.makeId(F, 17, "kget.$replyName.$getter"))
                                .intercept { chain ->
                                    val original = chain.proceed() as? List<*> ?: return@intercept chain.proceed()
                                    if (kGetProbe.getAndIncrement() < 3) {
                                        Logger.d("ui", "Kgetter call $replyName.$getter size=${original.size} onlyAt=$onlyAt goods=$goods",
                                        )
                                    }
                                    if (original.isEmpty()) return@intercept original
                                    // 诊断：前 24 条打印 K 模型字段摘要（不受开关门控，开关关闭时也能看出字段形态）
                                    original.forEachIndexed { idx, item ->
                                        runCatching { kdiag(item, "$replyName.$getter#$idx") }
                                    }
                                    if (!onlyAt && !goods) return@intercept original
                                    val kept = ArrayList<Any?>(original.size)
                                    var dropped = 0
                                    for (item in original) {
                                        if (hitK(item)) dropped++ else kept.add(item)
                                    }
                                    if (dropped == 0) original else {
                                        Logger.d("ui", "Kgetter $replyName.$getter before=${original.size} after=${kept.size}",
                                        )
                                        kept
                                    }
                                }
                            kArmed++
                        }.onFailure { Logger.d("adblock", "kgetter $replyName.$getter: ${it.javaClass.simpleName}") }
                    }
                    // 单条置顶：KMainListReply / KPreviewListReply 的 getUpTop（UP主置顶）/
                    // getAdminTop（管理员置顶）/ getVoteTop（投票置顶）返回 KReplyInfo?，命中时返回 null。
                    for (getter in listOf("getUpTop", "getAdminTop", "getVoteTop")) {
                        val gm = runCatching { rc.getDeclaredMethod(getter) }.getOrNull() ?: continue
                        runCatching {
                            gm.isAccessible = true
                            xp.hook(gm).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                                .setId(HookRegistry.makeId(F, 17, "ktop.$replyName.$getter"))
                                .intercept { chain ->
                                    val original = chain.proceed()
                                    if (original == null) return@intercept null
                                    runCatching { kdiag(original, "$replyName.$getter") }
                                    if ((!onlyAt && !goods) || !hitK(original)) return@intercept original
                                    Logger.d("ui", "Ktop dropped $replyName.$getter",)
                                    null
                                }
                            kArmed++
                        }.onFailure { Logger.d("adblock", "ktop $replyName.$getter: ${it.javaClass.simpleName}") }
                    }
                }

                // 协程封装把回包交给这些内部匿名回调（`KReplyMoss$<method>$$inlined$suspendCall$N`），
                // 它们的 `onNext(Object)` 就是唯一能同时看到「回包 + 后续消费」的位置。
                for (method in listOf("mainList", "dialogList", "previewList")) {
                    val d = '$'
                    val variants = listOf(
                        d + "inlined" + d + "suspendCall" + d + "1",
                        d + "inlined" + d + "suspendCall" + d + "default" + d + "1",
                    )
                    for (variant in variants) {
                        val name = REPLY_PKG + "KReplyMoss" + d + method + d + variant
                        val cls = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
                        val m = cls.declaredMethods.firstOrNull {
                            it.name == "onNext" && it.parameterCount == 1
                        } ?: continue
                        runCatching {
                            m.isAccessible = true
                            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                                .setId(HookRegistry.makeId(F, 17, "kmoss.onNext.$method"))
                                .intercept { chain ->
                                    if (kCbProbe.getAndIncrement() < 6) {
                                        Logger.d("ui", "Kcallback $method payload=" +
                                                (chain.getArg(0)?.javaClass?.simpleName ?: "null"),
                                        )
                                    }
                                    runCatching { filterK(chain.getArg(0)) }
                                    chain.proceed()
                                }
                            kArmed++
                        }.onFailure { Logger.d("adblock", "kmoss.$method onNext hook failed: ${it.javaClass.simpleName}") }
                    }
                }
            }.onFailure { Logger.d("adblock", "KReplyMoss filter install: ${it.javaClass.simpleName}") }
            if (kArmed > 0) {
                HookRegistry.register(
                    F, 17, "kReplyMoss-filter", resolved = true, armed = true,
                    reason = "K-model reply filter on $kArmed entry(s); onlyAt=$onlyAt goods=$goods",
                )
                Logger.i("adblock", "kReplyMoss filter armed=$kArmed")
            }
            // 9.20 的同步入口改名 executeXxx 之后，宿主实际可能走异步重载（moss 流式回调）。
            // 这里按 [COMMENT_SITES] 逐个代理 handler：onNext 的载荷先过同一套 pred 再转发。
            runCatching {
                val handlerCls = Class.forName("com.bilibili.lib.moss.api.MossResponseHandler", false, cl)
                for (p in COMMENT_SITES) {
                    val req = Class.forName(p.reqType, false, cl)
                    val replyCls = Class.forName(p.replyType, false, cl)
                    val getReplies = replyCls.getDeclaredMethod("getRepliesList")
                    val m = runCatching { moss.getDeclaredMethod(p.methodName, req, handlerCls) }.getOrNull()
                        ?: continue
                    val sig = "replyMoss-async.${p.methodName}"
                    xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, 17, sig))
                        .intercept { chain ->
                            val delegate = chain.args.getOrNull(1)
                            val proxy = runCatching {
                                if (delegate == null) null else java.lang.reflect.Proxy.newProxyInstance(
                                    handlerCls.classLoader ?: AdblockFeature::class.java.classLoader,
                                    arrayOf(handlerCls),
                                ) { _, method, args ->
                                    when (method.name) {
                                        "onNext", "onNextForAck" -> {
                                            val payload = args?.firstOrNull()
                                            val filtered = if (payload != null) {
                                                refilterProtoList(payload, getReplies, "clearReplies", "addAllReplies", pred)
                                                    ?: payload
                                            } else payload
                                            runCatching { method.invoke(delegate, filtered) }.getOrNull()
                                        }
                                        else -> runCatching { method.invoke(delegate, *(args ?: emptyArray())) }.getOrNull()
                                    }
                                }
                            }.getOrNull()
                            if (proxy == null) chain.proceed() else chain.proceed(arrayOf(chain.args.getOrNull(0), proxy))
                        }
                    asyncArmed++
                }
            }
            true
        }.getOrElse { false }

        if (!ok) {
            for (p in COMMENT_SITES) {
                HookRegistry.register(F, p.site, p.methodName, resolved = true, armed = false,
                    reason = "reply anchor not found")
            }
        }
        HookRegistry.register(F, 17, "replyMoss-async", resolved = true, armed = asyncArmed > 0,
            reason = if (asyncArmed > 0) "async reply handler proxied on $asyncArmed/3 overload(s)"
            else "(Req,MossResponseHandler) overloads unhooked; delivery path unverified (§5.1.3)")
    }

    // ---- site 12：移除视频下方的获得荣誉（2026-10-13） ------------
    // 锚点实测：ViewReply.hasHonor() 存在于 classes12（dex12_dump.txt 行 968643 起）。
    // 只钩 hasHonor —— proto3 语义下渲染层先判 has 再取 get；把 get 置 null 反而有 NPE 风险。

    private fun site12Honor(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#hasHonor"
        if (!Prefs.bool(Prefs.K_ADBLOCK_HONOR, true)) {
            HookRegistry.register(F, 12, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val m = Class.forName(VIEW_REPLY, false, cl).getDeclaredMethod("hasHonor")
            replace(xp, F, 12, sig, m) { false }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 12, sig, resolved = true, armed = ok,
            reason = if (ok) "honor hidden (hasHonor -> false)" else "hasHonor() not found")
    }

    // ---- site 13：屏蔽直播预约（2026-10-13） ----------------------
    // 锚点实测：ViewReply.hasLiveOrderInfo() + LiveOrderInfo 在 view/v1（classes12）。

    private fun site13LiveOrder(xp: IHookBridge, cl: ClassLoader) {
        val sig = "$VIEW_REPLY#hasLiveOrderInfo"
        if (!Prefs.bool(Prefs.K_ADBLOCK_LIVE_ORDER, true)) {
            HookRegistry.register(F, 13, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val m = Class.forName(VIEW_REPLY, false, cl).getDeclaredMethod("hasLiveOrderInfo")
            replace(xp, F, 13, sig, m) { false }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 13, sig, resolved = true, armed = ok,
            reason = if (ok) "live order hidden (hasLiveOrderInfo -> false)" else "hasLiveOrderInfo() not found")
    }

    // ---- site 18：ViewReply 扩展净化（批1，2026-10-14） -----------------------------
    // 三维度：
    //   - 屏蔽评论引导：getLikeCustom().clearLikeComment() + getReplyPreface().clearBadgeType()
    //     （ViewReply 自身字段；反射缺失即跳过该维度）
    //   - 移除视频下方的分集列表：hasUgcSeason -> false（site12 同款 proto3 has+get 语义）
    //   - 移除UP大会员标识：getOwnerExt().getVip().clearLabel()

    private fun site18ViewReplyExtras(xp: IHookBridge, cl: ClassLoader) {
        val guideOn = Prefs.bool(Prefs.K_ADBLOCK_COMMENT_GUIDE, false)
        // 「移除视频下方的分集列表」已删除。
        val seasonRaw = false
        val vipLabelRaw = Prefs.bool(Prefs.K_ADBLOCK_RM_UP_VIP_LABEL, false)
        // 分集列表与UP大会员标识都在 `hidden && 该项开关` 的门控里，
        // 见 HiddenGatePolicy.GATED。评论引导不受此门控。
        val seasonOn = HiddenGateFeature.gate(seasonRaw)
        val vipLabelOn = HiddenGateFeature.gate(vipLabelRaw)
        val gateBlocked = buildList {
            if (seasonRaw && !seasonOn) add("rm_ugc_season")
            if (vipLabelRaw && !vipLabelOn) add("rm_up_vip_label")
        }.joinToString(",")
        val sig = "$VIEW_REPLY#extras"
        if (!guideOn && !seasonOn && !vipLabelOn) {
            HookRegistry.register(F, 18, sig, resolved = true, armed = false,
                reason = if (gateBlocked.isEmpty()) "disabled by config"
                else "blocked by hidden gate: $gateBlocked (hidden && 该项)")
            return
        }
        val done = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        runCatching {
            val reply = Class.forName(VIEW_REPLY, false, cl)

            if (guideOn) {
                // 评论引导：点赞引导 + 头像badge（方法缺失=7.4.0 无此字段，如实 skip）
                var g = 0
                runCatching {
                    val likeCustom = reply.getDeclaredMethod("getLikeCustom")
                    val clearLike = runCatching {
                        Class.forName(likeCustom.returnType.name, false, cl).getDeclaredMethod("clearLikeComment")
                    }.getOrNull()
                    val id = HookRegistry.makeId(F, 18, "$sig#likeCustom")
                    xp.hook(likeCustom).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val r = chain.proceed()
                            if (clearLike != null) runCatching { clearLike.invoke(r) }
                            r
                        }
                    g++
                }
                runCatching {
                    val preface = reply.getDeclaredMethod("getReplyPreface")
                    val clearBadge = runCatching {
                        Class.forName(preface.returnType.name, false, cl).getDeclaredMethod("clearBadgeType")
                    }.getOrNull()
                    val id = HookRegistry.makeId(F, 18, "$sig#replyPreface")
                    xp.hook(preface).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val r = chain.proceed()
                            if (clearBadge != null) runCatching { clearBadge.invoke(r) }
                            r
                        }
                    g++
                }
                if (g > 0) done += "comment_guide($g/2)" else skipped += "comment_guide"
            }

            if (seasonOn) {
                val ok = runCatching vip@{
                    replace(xp, F, 18, "$sig#hasUgcSeason", reply.getDeclaredMethod("hasUgcSeason")) { false }
                    true
                }.getOrDefault(false)
                if (ok) done += "ugc_season" else skipped += "ugc_season"
            }

            if (vipLabelOn) {
                val ok = runCatching vip@{
                    val getOwnerExt = reply.getDeclaredMethod("getOwnerExt")
                    val vipGetter = runCatching {
                        getOwnerExt.returnType.let { Class.forName(it.name, false, cl).getDeclaredMethod("getVip") }
                    }.getOrNull() ?: return@vip false
                    val clearLabel = runCatching {
                        vipGetter.returnType.let { Class.forName(it.name, false, cl).getDeclaredMethod("clearLabel") }
                    }.getOrNull() ?: return@vip false
                    val id = HookRegistry.makeId(F, 18, "$sig#upVipLabel")
                    xp.hook(getOwnerExt).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val ext = chain.proceed()
                            val vip = runCatching { vipGetter.invoke(ext) }.getOrNull()
                            if (vip != null) runCatching { clearLabel.invoke(vip) }
                            ext
                        }
                    true
                }.getOrDefault(false)
                if (ok) done += "up_vip_label" else skipped += "up_vip_label"
            }
        }

        HookRegistry.register(F, 18, sig, resolved = true, armed = done.isNotEmpty(),
            reason = when {
                done.isEmpty() -> "all dims skipped/missing: ${skipped.joinToString(",")}"
                skipped.isEmpty() -> "armed: ${done.joinToString(",")}"
                else -> "armed: ${done.joinToString(",")}; skipped: ${skipped.joinToString(",")}"
            })
    }

    // ---- site 19：评论关键词搜索行内链接（批1，2026-10-14） -------------------------
    // reply.v1.Content.internalGetUrls 的 Map 结果里删掉
    // getAppUrlSchema().startsWith("bilibili://search?from=appcommentline_search") 的项。
    // 7.4.0 内部 Map 就是普通 Map，直接按键值前缀删（proto MapField 可变底层表）。

    private fun site19CommentWordSearch(xp: IHookBridge, cl: ClassLoader) {
        val sig = "reply.v1.Content#internalGetUrls"
        if (!Prefs.bool(Prefs.K_ADBLOCK_WORD_SEARCH, false)) {
            HookRegistry.register(F, 19, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val content = Class.forName("${REPLY_PKG}Content", false, cl)
            val m = content.getDeclaredMethod("internalGetUrls")
            val id = HookRegistry.makeId(F, 19, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        val map = r as? MutableMap<Any?, Any?> ?: return@intercept r
                        val drop = map.entries.mapNotNull { e ->
                            if ((e.value as? String)?.startsWith("bilibili://search?from=appcommentline_search") == true)
                                e.key else null
                        }
                        drop.forEach { runCatching { map.remove(it) } }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 19, sig, resolved = true, armed = ok,
            reason = if (ok) "comment inline search links stripped" else "Content.internalGetUrls not found")
    }

    // ---- site 20：移除视频浮窗（批1，2026-10-14） -----------------------------------
    // ViewMoss.viewProgress 之后 result.clearDm() +
    // result.getVideoGuide().clearContractCard()。7.4.0 ViewMoss.viewProgress 引用实测在
    // （dump c2/c4/c11/c13）；DmMoss(dm.v1) 7.4.0 无 → 只做 viewProgress 通道。

    private fun site20RemoveCmdDms(xp: IHookBridge, cl: ClassLoader) {
        val viewMoss = "com.bapis.bilibili.app.view.v1.ViewMoss"
        val sig = "$viewMoss#viewProgress"
        val cmdDmsRaw = Prefs.bool(Prefs.K_ADBLOCK_RM_CMD_DMS, false)
        if (!HiddenGateFeature.gate(cmdDmsRaw)) {
            HookRegistry.register(F, 20, sig, resolved = true, armed = false,
                reason = if (cmdDmsRaw) "blocked by hidden gate: rm_cmd_dms (hidden && 该项)"
                else "disabled by config")
            return
        }
        val ok = runCatching blk@{
            val moss = Class.forName(viewMoss, false, cl)
            val req = Class.forName("com.bapis.bilibili.app.view.v1.ViewProgressReq", false, cl)
            val m = moss.getDeclaredMethod("viewProgress", req)
            val replyCls = m.returnType.let { Class.forName(it.name, false, cl) }
            val getVideoGuide = runCatching { replyCls.getDeclaredMethod("getVideoGuide") }.getOrNull()
            val clearDm = runCatching { replyCls.getDeclaredMethod("clearDm") }.getOrNull()
            val clearContractCard = getVideoGuide?.let { vg ->
                runCatching {
                    Class.forName(vg.returnType.name, false, cl).getDeclaredMethod("clearContractCard")
                }.getOrNull()
            }
            if (clearDm == null && clearContractCard == null) return@blk false
            val id = HookRegistry.makeId(F, 20, sig)
            xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed() ?: return@intercept null
                    if (clearDm != null) runCatching { clearDm.invoke(r) }
                    if (clearContractCard != null) {
                        val guide = runCatching { getVideoGuide.invoke(r) }.getOrNull()
                        if (guide != null) runCatching { clearContractCard.invoke(guide) }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(F, 20, sig, resolved = true, armed = ok,
            reason = if (ok) "video floating cmd-dm/contract card cleared" else "ViewMoss.viewProgress anchor not found")
    }

    // ---- site 21：禁止App检查更新（批1，2026-10-14；2026-12-03 补 9.21 锚点） --------
    // 9.21 实测（_scratch/host921/dex/classes30.dex）：
    // `tv.danmaku.bili.update.utils.RuntimeHelper` 仍有
    //   addInstallCheckDialog(Context,Runnable): Unit
    //   addUpdateDialog(Context,Runnable): Unit
    //   showInstallCheckNextDialog(Z,Context): Unit
    //   showUpdateNextDialog(Z,Context): Unit
    // 前两个是入口，后两个是真正弹窗的下一层；四条都 before 跳过，返回 Unit（不是 null，
    // 因为 9.21 的返回类型是 kotlin.Unit，而不是 void）。开关每次调用现查，改完免重启。

    private fun site21BlockUpdate(xp: IHookBridge, cl: ClassLoader) {
        val helper = "tv.danmaku.bili.update.utils.RuntimeHelper"
        val sig = "$helper#add{InstallCheck,Update}Dialog+show*NextDialog"
        val context = android.content.Context::class.java
        val targets: List<Pair<String, Array<Class<*>>>> = listOf(
            "addInstallCheckDialog" to arrayOf(context, Runnable::class.java),
            "addUpdateDialog" to arrayOf(context, Runnable::class.java),
            "showInstallCheckNextDialog" to arrayOf(java.lang.Boolean.TYPE, context),
            "showUpdateNextDialog" to arrayOf(java.lang.Boolean.TYPE, context),
        )
        var armed = 0
        val errors = mutableListOf<String>()
        for ((name, params) in targets) {
            val ok = runCatching {
                val cls = Class.forName(helper, false, cl)
                val m = cls.getDeclaredMethod(name, *params)
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 21, "$helper#$name"))
                    .intercept { chain ->
                        if (!Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UPDATE, false)) {
                            chain.proceed()
                        } else if (m.returnType == Void.TYPE) {
                            null
                        } else {
                            Unit // 9.21 的 Kotlin Unit 返回类型
                        }
                    }
                true
            }.getOrElse { false }
            if (ok) armed++ else errors += name
        }
        HookRegistry.register(
            F, 21, sig, resolved = armed > 0, armed = armed > 0,
            reason = if (armed == targets.size) {
                "update dialogs suppressed (all ${targets.size} entry points; switch read per call)"
            } else if (armed > 0) {
                "suppressed $armed/${targets.size}, missing=${errors.joinToString(",")}"
            } else {
                "RuntimeHelper update-dialog anchors not found"
            },
        )
    }

    // ---- 工具 -----------------------------------------------------------------

    private inline fun replace(
        xp: IHookBridge,
        feature: String,
        site: Int,
        sig: String,
        m: Method,
        crossinline value: () -> Any?,
    ) {
        xp.hook(m)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(feature, site, sig))
            .intercept { value() } // 不调用 proceed：直接替换返回值
    }

    /** 新建列表过滤；无广告项时返回 null（表示"无需替换"）。语义原样共享至 [com.bilipnp.app.core.util.ProtoListFilter]。 */
    private inline fun filterList(source: List<*>, crossinline isAd: (Any?) -> Boolean): List<Any?>? =
        ProtoListFilter.filterList(source, isAd)

    /**
     * protobuf-lite 消息的列表字段过滤（评论链路专用）：
     * `msg.listGetter()` 过滤后如有变化，经
     * `msg.toBuilder().clearX().addAllX(filtered).build()` 重建（lite 契约）。
     * 任何一步失败返回 null =「无需替换 / 回退原结果」，绝不动宿主原集合。
     */
    private inline fun refilterProtoList(
        msg: Any,
        listGetter: Method,
        clearName: String,
        addAllName: String,
        crossinline isAd: (Any?) -> Boolean,
    ): Any? = ProtoListFilter.refilterProtoList(msg, listGetter, clearName, addAllName, isAd)


    /** after 过滤：结果列表里有广告项时替换为新列表。 */
    private inline fun filterAfter(result: Any?, crossinline isAd: (Any?) -> Boolean): Any? {
        if (result !is List<*>) return result
        val filtered = filterList(result, isAd) ?: return result
        return filtered
    }

    private fun runIsLegacyAd(item: Any?, hasCm: Method): Boolean = runCatching {
        hasCm.invoke(item) == true
    }.getOrDefault(false)

    private fun isJsonAd(item: Any): Boolean = runCatching {
        item is Map<*, *> && AdFilter.isPegasusRawJsonAd(item)
    }.getOrDefault(false)

    private fun isBrpcAd(item: Any, getItemCase: Method): Boolean = runCatching {
        val case = getItemCase.invoke(item)
        case is Enum<*> && AdFilter.isAdCaseName(case.name)
    }.getOrDefault(false)

    private fun isSearchAd(item: Any, getCase: Method): Boolean = runCatching {
        val case = getCase.invoke(item)
        case is Enum<*> && AdFilter.isCmName(case.name)
    }.getOrDefault(false)

    private fun clearAdFields(detail: Any?) {
        if (detail == null) return
        for (f in listOf("cmUnderPlayer", "cms")) {
            runCatching {
                detail.javaClass.getField(f).set(detail, null)
            }
        }
    }

    /** GONE + 高度/上下边距清零，防止广告位留下空白。 */
    private fun collapseAdView(view: View) {
        view.visibility = View.GONE
        val params = view.layoutParams ?: return
        params.height = 0
        if (params is ViewGroup.MarginLayoutParams) {
            params.topMargin = 0
            params.bottomMargin = 0
        }
        view.layoutParams = params
    }
}
