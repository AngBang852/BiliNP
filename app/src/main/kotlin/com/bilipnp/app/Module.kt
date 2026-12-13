package com.bilipnp.app

import android.app.Application
import android.content.Context
import android.widget.Toast
import com.bilipnp.app.core.config.ConfigCommandFile
import com.bilipnp.app.core.config.ConfigReceiver
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.HostSignature
import com.bilipnp.app.core.framework.HostVersion
import com.bilipnp.app.core.framework.ProcessPolicy
import com.bilipnp.app.core.framework.RunInfo
import com.bilipnp.app.core.resolve.DexWarmUp
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.AbConfigFeature
import com.bilipnp.app.feature.adblock.AdblockFeature
import com.bilipnp.app.feature.adblock.JsonHookFeature
import com.bilipnp.app.feature.adblock.VipTipFeature
import com.bilipnp.app.feature.compat.CompatFeature
import com.bilipnp.app.feature.entry.HostSettingsEntry
import com.bilipnp.app.feature.home.HomeSearchTextFeature
import com.bilipnp.app.feature.quality.QualityFeature
import com.bilipnp.app.feature.roam.FestivalThemeFeature
import com.bilipnp.app.feature.roam.HomeFeedConvertFeature
import com.bilipnp.app.feature.roam.HomeFeedFilterFeature
import com.bilipnp.app.feature.roam.HomeFilterFeature
import com.bilipnp.app.feature.roam.MinePurifyFeature
import com.bilipnp.app.feature.roam.MineStyleFeature
import com.bilipnp.app.feature.picker.HostResultBridge
import com.bilipnp.app.feature.roam.RoamFeature
import com.bilipnp.app.feature.sponsor.SponsorFeature
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 哔哩NP 入口（libxposed Modern API 102）。
 *
 * 装载顺序（顺序即安全边界，不可调换）：
 * 1. 进程判定 —— 用 `ModuleLoadedParam.processName`（权威），
 *    **不用** `applicationInfo.processName`（子进程里会错报主包名）。
 * 2. 只装一个 `Application.onCreate` 钩子（基础设施，非业务钩子）。
 * 3. `onCreate` 内取到 `Context` 后，按 **版本闸门 → 签名校验 → 进程策略**
 *    三道门依次判定，全部通过才注册业务 Hook。
 * 4. 版本/签名不过 ⇒ **不装任何业务 Hook**，但**不调用 `detach()`** ——
 *    `detach()` 是模块级操作，会连带关掉整个合并模块（技术方案 §3.2.2）。
 */
class Module : XposedModule() {

    private val initGuard = AtomicBoolean(false)
    private val onCreateDone = AtomicBoolean(false)

    /** 崩溃兜底只装一次（见 [installCrashHandler]）。 */
    private val crashGuard = AtomicBoolean(false)

    /** 等待 DexKit bridge 就绪的上限；超时即按「未就绪」装钩（站点如实记 MISSED）。 */
    private val DEX_READY_TIMEOUT_MS = 8000L


    @Volatile
    private var proc: ProcessPolicy.Proc = ProcessPolicy.Proc.OTHER

    /**
     * `onModuleLoaded` 是否真的回调过。
     *
     * 用途：[onPackageLoaded] 的早期装钩要靠它决定用哪份允许清单 ——
     * 没拿到进程名时不能当成 OTHER（那样会把主进程的早装钩子一并关掉）。
     */
    @Volatile
    private var procKnown = false

    /** 宿主 ClassLoader，供业务 feature 装钩使用（onPackageLoaded 拿到后存下）。 */
    @Volatile
    private var hostCl: ClassLoader? = null

    // ---- 生命周期 ------------------------------------------------------------

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        proc = ProcessPolicy.classify(param.processName)
        procKnown = true
        // 框架信息：`this` 就是 XposedInterface，直接问它，不写死常量。
        runCatching {
            com.bilipnp.app.core.framework.FrameworkInfo.bind(
                frameworkName, frameworkVersion, apiVersion,
            )
            Logger.i(
                "lifecycle",
                "framework=$frameworkName $frameworkVersion api=$apiVersion",
            )
        }.onFailure {
            Logger.w("lifecycle", "framework info unavailable: ${it.javaClass.simpleName}")
        }
        Logger.i("lifecycle", "onModuleLoaded proc=${proc.name}")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        Logger.i("lifecycle", "onPackageReady first=${param.isFirstPackage}")
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != HOST_PACKAGE) return
        // 宿主的插件化框架会重复触发 Application.onCreate（参考实现实测 13 次），
        // 因此初始化必须幂等。
        if (!initGuard.compareAndSet(false, true)) return

        val cl = runCatching { param.defaultClassLoader }.getOrNull() ?: return
        hostCl = cl
        installEntryHook(cl)
        // ★ 2026-11-08 真机取证：早期装钩**完全没看进程策略** —— `:web` 进程里同样装了
        //   20+ 个主进程用的钩子（真机 hook report 在 :web 里也打出 `[adblock] armed=12/12`
        //   与 `[roam] armed=5/5`，而进程矩阵规定 `:web` 只该有 compat）。
        //   这里按 ProcessPolicy 的允许清单收敛；**proc 未知时退回"全装"** ——
        //   框架没回调 onModuleLoaded 时，宁可多装，也不能因为拿不到进程名把主进程关掉。
        //
        // ★ 2026-11-28：13.1 入口先行宿主（9.21.0）在 onPackageLoaded 阶段拿不到 Context，
        //   用 MineUserCenterViewModelV2#B1 这个本版独有方法识别；识别到就跳过全部早装，
        //   等 onHostReady 的 entry-only 分支只装入口，避免未适配的 early Hook 先挂上去。
        val entryOnlyHost = HostVersion.isEntryOnlyHostClassLoader(cl)
        if (entryOnlyHost) {
            Logger.i("lifecycle", "entry-only host detected: install home tab/search early hooks only")
            // 9.21 首页 tab 数据在 Application.onCreate 前装配完；顶部标签/游戏中心
            // 必须走 BottomBarFeature 的早期解析出口，搜索框文字同理走 installEarly。
            runCatching { com.bilipnp.app.feature.roam.BottomBarFeature.installEarly(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only bottom early failed: ${it.javaClass.simpleName}") }
            runCatching { HomeSearchTextFeature.installEarly(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only search early failed: ${it.javaClass.simpleName}") }
            // 首页首屏/缓存数据在 onHostReady 前就可能装配，过滤钩必须早挂。
            runCatching { HomeFeedFilterFeature.installEarly(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only home filter early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-05：开屏净化必须**早于** onHostReady —— 9.21 的冷启动选片
            //   `MainActivitySplashComponentExtKt.e() → SplashManager.a(false, COLD)`
            //   可能在 entry-only 主线（真机实测 400~1100ms）跑完之前就发生。
            //   installSplash 只用 Class.forName + 反射、零 DexKit 依赖；开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.adblock.AdblockFeature.installSplash(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only splash early failed: ${it.javaClass.simpleName}") }
            // 底栏 badge/cover 同属「首帧前就可能派发」：action 构造器钩也提前到这里装。
            //   Prefs 此刻还没 init ⇒ install 只做反射预解析，开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.roam.BottomTabLiveAvatarFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only bottom clean early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-06：液态底栏的 Compose 钩必须早于底栏首帧 —— 主题应用后底栏会重建，
            //   晚装会错过 setContent/row 的首次组合，表现就是「主题把液态底栏顶掉」。
            runCatching { com.bilipnp.app.feature.roam.HostLiquidDockFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only liquid dock early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-06：主题应用适配（9.21 entry-only 之前漏装这两条）。
            //   - SkinJsonFeature：改写 `/x/resource/show/skin` + `/x/garb/` 响应里的
            //     `data.user_equip`，这是「导入/应用主题后重启又被服务端覆盖」的根因修复；
            //   - GarbHookFeature：9.21 的取装扮汇聚点已迁到 `GarbManager`（com.bilibili.lib.ui.garb），
            //     旧 `ui.garb.core.g` / `ui.garb.j` 锚点已消失；feature 内部会补钩 GarbManager。
            //   两者都只用 Class.forName + 反射，开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.roam.SkinJsonFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only skin_json early failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.GarbHookFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only garb_hook early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-06：**启动图替换在 9.21 上从来没装过** ——
            //   旧路径只在 `RoamFeature.install()` 里调 SplashFeature / SplashOverlayFeature，
            //   而 entry-only 宿主不跑 RoamFeature.install（真机 hook 报告里 site 54 / 150
            //   一条都没有，`BrandSplashHelper` 类在 9.21 也已删除）。
            //   这里补装；两条都零 DexKit 依赖、开关在拦截器里现查。
            //   ⚠️ 此刻 Prefs 还没 init（onPackageLoaded 阶段拿不到 Context），
            //   所以 SplashFeature 的开关判定被设计成「Prefs 未就绪就一律先挂上」。
            runCatching { com.bilipnp.app.feature.roam.SplashFeature.install(this, cl, null) }
                .onFailure { Logger.w("lifecycle", "entry-only splash early failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.SplashOverlayFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only splash overlay early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-06 用户：「现在应用头像挂件没有生效」——**根因**：
            //   `PendantFeature.install()` 只被 `RoamFeature.install()` 调用，而 entry-only
            //   宿主（9.21）根本不跑 RoamFeature.install ⇒ site 151 两条钩子从来没装过，
            //   写进配置的挂件 URL 没有任何代码去读。
            //   它只用 Class.forName + 反射（零 DexKit 依赖），符合早装标准；
            //   开关在拦截器里逐次现查（此刻 Prefs 还没 init）。
            runCatching { com.bilipnp.app.feature.roam.PendantFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only pendant early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-07 用户：「空间头图应用还未生效」——同挂件的根因：
            //   9.21 的空间页是 H5（`LocalAuthorSpaceActivity` + `HiloWebView`），
            //   头图替换走 `HiloClient#shouldInterceptRequest` + `onPageFinished` 注入 JS；
            //   而这条只挂在 `RoamFeature.install()` 里，entry-only 宿主不跑它 ⇒ 从来没装过。
            //   只用 Class.forName + 反射（零 DexKit 依赖），开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.roam.SpaceHeaderWebHook.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only space header web early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-11 用户：「评论背景、点赞效果、加载动画、进度条全删除包括代码」——
            //   `CommentBgLocalHook` / `LocalGarbImageHook` / `SvgaLocalHook` / `LocalGarbAssets`
            //   已整体删除；这四项只保留「本地装扮库筛选 + 保存到本地」。
            //   评论区只剩头像挂件还需要联动，单独拆成 `CommentPendantLocalHook`。
            runCatching { com.bilipnp.app.feature.roam.CommentPendantLocalHook.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only comment pendant early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-11：空间页动态卡的 H5 覆盖层（`SpaceCardJs`）与 Sentinel 服务
            //   随动态卡片功能一并删除；空间头图/挂件链路不受影响。

            // ★★ 2026-12-07 评论头像挂件：评论列表是 Compose 渲染，所有 View/getter 钩子
            //   实测零命中 ⇒ 改在 **okhttp 响应 JSON** 层（与空间头图同一条通道）。
            runCatching { com.bilipnp.app.feature.roam.CommentPendantJson.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only comment pendant early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-07：空间 JSON 改写必须**早装且强制挂上** ——
            //   早装时 Prefs 还没 init，`needSpaceRewrite()` 恒 false 会导致钩子不装；
            //   而这条通道还负责「记下你自己那份官方挂件 URL」
            //   （评论区 Compose 渲染只能按该 URL 精确替换，见 PendantFeature）。
            runCatching { com.bilipnp.app.feature.roam.SpaceJsonFeature.install(this, cl, forceOn = true) }
                .onFailure { Logger.w("lifecycle", "entry-only space json early failed: ${it.javaClass.simpleName}") }
            // ★★★ 2026-12-09 **表情功能整体删除**（用户决定，代码已删）。
            //   实证链：9.21 私信是纯 Compose ⇒
            //     · `IMInputView` 构造器 / `setImInputViewController` 零触发；
            //     · `EditText` 构造器零记录；
            //     · `ReqSendMsg` / `Msg` protobuf 零触发（blink 长连接）；
            //     · `web_im` HTTP 接口拿不到 cookie（4 条抓包 hook 全空）；
            //     · **DexKit 全 dex 扫描：`IMInputView$k#a(List,boolean,boolean)` 只有接口自身、
            //       零实现类** ⇒ 「点表情直接发出去」客观不可能。
            //   已删除：EmoteFloatButton / LocalEmotePanel / LocalEmotes / EmoteSender /
            //   EmoteCommentHelper / ImWebSender / ImDirectSender / ImSendProbe / ImKScan /
            //   CookieCapture / EmotePanelHook / EmoteSendProbe（12 个文件）。
            //   表情入口（我的主题 → 表情）与「本地表情」页一并移除；
            //   **装扮库里的表情包筛选 / 查看 / 保存到本地保留**。
            //   备份：`_scratch/backup-20261209-emote-remove/`
        }
        val earlyAllowed: Set<String> =
            if (entryOnlyHost) emptySet()
            else if (procKnown) ProcessPolicy.allowedFeatures(proc)
            else HookRegistry.ALL_FEATURES

        if (HookRegistry.FEATURE_ROAM in earlyAllowed) {
            // ★ 2026-10-19 时序定论之后：底栏的**捕获 + 解析出口过滤**必须是早装的 ——
            // 真机实测 tab 数据在 Application.onCreate 之前约 3 秒就装配完，晚装的钩子必然零命中。
            // 配置与签名闸门在钩子内部延迟判定（见 BottomBarFeature.gateOpen）。
            runCatching { com.bilipnp.app.feature.roam.BottomBarFeature.installEarly(this, cl) }
                .onFailure { Logger.w("lifecycle", "early bottom install failed: ${it.javaClass.simpleName}") }
            // 「点击头像跳转我的页」已按用户要求删除，不再早装 AvatarToMineFeature。
            // ★ 2026-10-22 用户：「隐藏的项目会先显示再消失」——
            //   「我的」页三个渲染点钩子（样式 / 入口 / 过滤+净化）原来要等 `DexWarmUp.awaitReady`
            //   （实测 +3.2s）之后才装，而页面首帧可能在那之前就用**未过滤**数据渲染过，
            //   之后重绑才滤掉 ⇒ 用户看到闪一下。这三处全靠 `Class.forName` + 反射、**不依赖 DexKit**，
            //   所以提前到这里装；各 feature 内部有幂等守卫，`registerFeatures` 再装一次安全。
            runCatching { com.bilipnp.app.feature.roam.MineStyleFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_style failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.MinePurifyFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_purify failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.MineV2Purify.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_v2_purify failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.MineEntryFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_entry failed: ${it.javaClass.simpleName}") }
            // ★ 2026-11-08 用户：「启动图/Logo 选本地图片没生效」——真机截图证实冷启动
            //   看到的是 Android 12+ **系统 SplashScreen**（白底+图标，system_server 在
            //   App 代码前绘制），品牌启动页 Activity 不启动，`BrandSplashHelper#j` 无从触发。
            //   SplashOverlayFeature 在 MainActivityV2#onCreate 后盖自绘启动页；
            //   必须早装 —— registerFeatures 要等 DexWarmUp（实测 +0.4~3.2s），
            //   会错过 onCreate。零 DexKit 依赖（Class.forName + 反射），符合早装标准；
            //   开关在 onMainCreated 里现查（此刻 Prefs 可能还没 init）。
            runCatching { com.bilipnp.app.feature.roam.SplashOverlayFeature.install(this, cl) }
                .onFailure { Logger.w("lifecycle", "early splash_overlay failed: ${it.javaClass.simpleName}") }
        }

        if (HookRegistry.FEATURE_ADBLOCK in earlyAllowed) {
            // ★ 2026-11-06 用户：「移除搜索框内文字」首次进首页不生效 → 装晚竞态修复。
            //   旧路径 registerFeatures 要等 DexWarmUp.awaitReady（真机实测 +0.4~3.2s），
            //   而首页搜索词的**第一轮**下发（gp → eu → du）早于它 ⇒ 首次写入落在未装钩窗口。
            //   HomeSearchTextFeature 只用 Class.forName + getDeclaredMethod、零 DexKit 依赖，
            //   提前到 onPackageLoaded 装（此刻在任何 UI/网络之前）；开关 home.rm_search_text
            //   在拦截器里现查（此刻 Prefs 还没 init，判不了）。
            runCatching { HomeSearchTextFeature.installEarly(this, cl) }
                .onFailure { Logger.w("lifecycle", "early home_search_text failed: ${it.javaClass.simpleName}") }
            // ★ 2026-11-06 用户：「搜索页的搜索框里开始进还有文字，重进就没文字了」→ 两个根因：
            //   ① 首页胶囊点进搜索页时，宿主把胶囊词模型序列化进路由参数 search_default_word
            //      （BaseMainFrameFragment#mt / HomeFragmentV2#it），BiliMainSearchActivity#o9
            //      在 stardust-search 路由上把它交给 BiliMainSearchDiscoverDataLoader#f 的
            //      fastjson 分支①直填 P5 —— 完全离线，moss 钩 site57/58 天然看不见；
            //   ② SearchPurifyHost 原在 registerFeatures（要等 DexWarmUp.awaitReady，实测
            //      +0.4~3.2s）才装钩，启动期极快的搜索页数据预取可能落在未装钩窗口。
            //   SearchPurifyHost 五条钩全部只用 Class.forName + 反射、零 DexKit 依赖，
            //   提前到 onPackageLoaded 装（此刻在任何 UI/网络之前）；开关
            //   adblock.search.purify_types 在拦截器里现查（此刻 Prefs 还没 init，判不了）。
            //   新增 site61：置空 b#f 的 extra 入参，让宿主落入已被清空的 LiveData 分支。
            runCatching { com.bilipnp.app.feature.adblock.SearchPurifyHost.installEarly(this, cl) }
                .onFailure { Logger.w("lifecycle", "early search_purify failed: ${it.javaClass.simpleName}") }
            // ★ 2026-11-06 用户：「杂项里的净化开屏页面好像并没有生效，有时开屏还有广告」
            //   → 根因之一就是**装晚了**：旧路径在 registerFeatures（要等 DexWarmUp.awaitReady，
            //     真机日志实测 +0.4~3.2s），而 7.4.0 的开屏选片在 MainActivityV2/StartupFragmentV2
            //     首帧之前就跑完了（`ad/z.s → Splash$isValid`），冷启动第一次必然漏。
            //   开屏净化只用 Class.forName + 反射、零 DexKit/Context 依赖，所以提到这里早装；
            //   开关 `roam.purify_splash` 在拦截器里现查（此刻 Prefs 还没 init，判不了）。
            runCatching { AdblockFeature.installSplash(this, cl) }
                .onFailure { Logger.w("lifecycle", "early splash install failed: ${it.javaClass.simpleName}") }
        }
    }

    // ---- 装钩 ----------------------------------------------------------------

    /**
     * 基础设施钩子。业务 Hook 全部在它内部、拿到 `Context` 之后才注册。
     *
     * ★ 2026-10-13 加固（用户反馈"没有看到入口"）：从**一条**入口扩成两条。
     * 主路径 `Application.onCreate` 有个隐藏前提 —— 宿主的 Application 子类必须
     * `super.onCreate()`；B站用自定义 `TribeAppComponentFactory`，这个前提不能假设。
     * 因此再加一条**框架保证一定被调用**的兜底：
     * `Instrumentation.callApplicationOnCreate(Application)`。
     * 两条都只做同一件事，由 CAS 保证只执行一次。
     */
    private fun installEntryHook(cl: ClassLoader) {
        runCatching {
            val appCls = Class.forName("android.app.Application", false, cl)
            hook(appCls.getDeclaredMethod("onCreate"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("bilipnp.app.onCreate")
                .intercept { chain ->
                    chain.proceed()
                    val ctx = chain.thisObject as? Context
                    if (ctx != null) onHostReadyOnce(ctx)
                    null
                }
            Logger.i("hook", "primary entry hook installed (Application.onCreate)")
        }.onFailure { Logger.e("hook", "primary entry hook failed", it) }

        runCatching {
            val instrCls = Class.forName("android.app.Instrumentation", false, cl)
            val m = instrCls.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
            hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("bilipnp.instr.callApplicationOnCreate")
                .intercept { chain ->
                    val r = chain.proceed()
                    (chain.args.firstOrNull() as? Application)?.let { onHostReadyOnce(it) }
                    r
                }
            Logger.i("hook", "fallback entry hook installed (Instrumentation.callApplicationOnCreate)")
        }.onFailure {
            Logger.w("hook", "fallback entry hook failed: ${it.javaClass.simpleName}")
        }
    }

    /** 入口收敛点：无论哪条入口先到，只执行一次 [onHostReady]。 */
    private fun onHostReadyOnce(ctx: Context) {
        if (!onCreateDone.compareAndSet(false, true)) return
        Logger.i("lifecycle", "host ready via entry hook")
        runCatching { onHostReady(ctx) }
            .onFailure { Logger.e("lifecycle", "onHostReady failed", it) }
    }

    // ---- 三道门 --------------------------------------------------------------

    private fun onHostReady(ctx: Context) {
        // ★ 2026-11-08 审核 M-6（第一步：**先量化**）。
        //   这里整段跑在宿主的 `Application.onCreate` 关键路径上（主线程）。之前只有
        //   entry 一步有计时，没法回答"该把哪一步挪到后台"。先逐步计时，
        //   真机看一条 `startup(ok) log=.. prefs=.. …` 再决定外移顺序 —— 见审核报告 §8。
        val tStart = android.os.SystemClock.elapsedRealtime()
        var tStep = tStart
        val cost = LinkedHashMap<String, Long>()
        fun note(name: String) {
            val now = android.os.SystemClock.elapsedRealtime()
            cost[name] = now - tStep
            tStep = now
        }
        fun dumpStartup(stage: String) {
            Logger.i(
                "lifecycle",
                "startup($stage) " + cost.entries.joinToString(" ") { it.key + "=" + it.value } +
                    " total=" + (android.os.SystemClock.elapsedRealtime() - tStart) + "ms(main)",
            )
        }

        // 落盘目录：getExternalFilesDir(null) = /sdcard/Android/data/<宿主>/files/
        // 选择理由（验收 BLOCKER-1）：内部 filesDir 在非 root 设备上 adb **读不到**，
        // 而 getExternalFilesDir 仍属应用私有（Android 11+ 他应用不可读）且可被 adb 取证。
        val dir = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).let { File(it, "bilipnp") }
        Logger.init(dir)
        installCrashHandler(dir)
        note("log")

        // ★ 2026-11-09 真机取证后的顺序调整（M-6 落地）：
        //   `Prefs.init` / `UiPrefs.init` / `ConfigReceiver.register` / 命令文件 /
        //   维护标志全部**挪到三道门之后**。理由是真机数据：子进程（`:web` 之外的
        //   各种子进程）每次冷启动都要在这套初始化上花 100~140ms（其中
        //   `registerReceiver` 48~61ms、日志目录 20~46ms），而它们过完进程门就
        //   `return` 了 —— 这部分开销是纯浪费。主进程实测 85ms，其中 recv=31ms
        //   仍会保留（它确实需要）。
        //   顺序安全性：三道门只用 `PackageManager` + `Logger`，不读 Prefs。

        // 门 1：版本
        val (code, name) = readHostVersion(ctx)
        val version = HostVersion.resolve(code, name)
        Logger.i("gate", "version code=$code name=$name -> ${version.name}")
        note("gate-version")
        if (version !in HostVersion.V1_SUPPORTED) {
            Logger.w("gate", "reject: unsupported host version")
            dumpStartup("reject-version")
            return
        }

        // 门 2：签名
        if (!HostSignature.verify(ctx)) {
            note("gate-sign")
            dumpStartup("reject-signature")
            return
        }
        note("gate-sign")

        // 门 3：进程
        val allowed = ProcessPolicy.allowedFeatures(proc)
        note("gate-proc")
        if (allowed.isEmpty()) {
            // ★ 注意：这里**不 detach()**。子进程只记诊断，生命周期回调保持存活。
            Logger.i("gate", "proc=${proc.name} no feature allowed, diagnostics only")
            dumpStartup("reject-proc")
            return
        }

        // ---- 以下初始化只在**真要装业务钩子**的进程里做（主进程 / :web）----
        //   顺序调整见上面的注释：子进程在门 3 就退出了，没必要付这些 IPC/磁盘开销。
        // 再试一次远端（onPackageLoaded 时服务可能还未就绪）。
        Prefs.init(ctx)
        note("prefs")
        // ★ 2026-12-13 真机取证：`SelfMid` 的首选路径是
        //   `BiliAccounts.get(ctx).mid()`（9.21 dexdump 实证存在），但它要 `Prefs.appContext`；
        //   而早装（onModuleLoaded → SpaceHeaderWebHook.install → SelfMid.install）阶段
        //   Prefs 还没 init，日志实测 `self_mid via BiliAccounts skipped: appContext=null`。
        //   之后没有任何地方主动重试 ⇒ 首次判定「是不是我自己」时 mid 恒空，
        //   评论挂件 / 空间头图这些「只替换自己」的功能整条静默失效。
        //   ⇒ Prefs 一就绪就主动预热一次（幂等，失败只记日志）。
        runCatching { com.bilipnp.app.feature.roam.SelfMid.prime() }
            .onFailure { Logger.w("roam", "self_mid prime failed: ${it.javaClass.simpleName}") }
        // 外观设置（独立 SP 文件，见 UiPrefs）：必须在任何界面构建之前初始化。
        runCatching { com.bilipnp.app.ui.nativeui.UiPrefs.init(ctx) }
        runCatching { ConfigReceiver.register(ctx) }
            .onFailure { Logger.e("config", "receiver register failed", it) }
        note("recv")

        // ★ 2026-10-19：定点复位命令文件（`bilipnp/bilipnp-reset.txt`，每行一个键名）。
        // 真机自动化/无 UI 场景改一项配置的成本太高，而广播通道被 PREFS_SYNC 权限保护
        // （adb shell 发不进来）；这里给一个**只能删键**的文件通道，执行后立刻删文件。
        runCatching { ConfigCommandFile.applyIfPresent(ctx) }
            .onFailure { Logger.w("config", "reset-file failed: ${it.javaClass.simpleName}") }
        note("cmd")

        // ---- 批次6：一次性维护标志，必须在装钩**之前**消费 ----
        // 用户在菜单点「清除 hook 缓存」时置位（HookCache.clear）；站点解析是每进程
        // 一次性的、不重试，所以"重新扫描"只能靠冷启动 —— 这里就是那个冷启动点。
        if (Prefs.bool(Prefs.K_MAINT_FORCE_RESCAN)) {
            HookRegistry.clear()
            Prefs.putLocal(Prefs.K_MAINT_FORCE_RESCAN, false)
            Logger.i("resolve", "user-requested rescan: registry cleared before install")
        }
        note("maint")

        // ---- 入口先行宿主（9.21.0）：只装入口，不初始化 DexKit、不装任何业务 Hook ----
        // 用户 2026-11-28：「模块适配新版b站，优先适配入口」——入口先独立成一层，
        // 其余功能在后续轮次按 9.21 锚点逐个复核后再放开（HostVersion.entryOnly）。
        if (version.entryOnly) {
            val cl = hostCl
            if (cl != null && HookRegistry.FEATURE_ENTRY in allowed) {
                val t0 = System.currentTimeMillis()
                if (proc == ProcessPolicy.Proc.MAIN) {
                    if (HookRegistry.FEATURE_ROAM in allowed) {
                        runCatching { com.bilipnp.app.feature.adblock.P2pUpload921.install(this, cl) }
                            .onFailure { Logger.e("hook", "player p2p upload 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.MiniNext921Feature.install(this, cl, version) }
                            .onFailure { Logger.e("hook", "player mini next 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.PlayerChrome921.install(this, cl) }
                            .onFailure { Logger.e("hook", "player chrome 9.21 install failed", it) }
                        // 直播间：手势（禁滑动/双击）、默认原画、禁止自动小窗。
                        runCatching { com.bilipnp.app.feature.roam.PlayerExperience.installLiveGestures921(this, cl) }
                            .onFailure { Logger.e("hook", "live gestures 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveRoomQnFeature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live qn 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveQn921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live qn 9.21 (ktor) install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveFloatFeature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live float 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveJson921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live json 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveWatermark921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live watermark 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveChrome921.install(this, cl, ctx) }
                            .onFailure { Logger.e("hook", "live chrome 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveOperating921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live operating 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveOuterPanel921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live outer panel 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.KtorLiveQn921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "ktor live qn 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.LiveQnField921Feature.install(this, cl) }
                            .onFailure { Logger.e("hook", "live qn field 9.21 install failed", it) }
                        runCatching { com.bilipnp.app.feature.roam.DynGoodsViewFeature.install(this, cl) }
                            .onFailure { Logger.e("hook", "dyn goods view install failed", it) }
                        // ★ 2026-12-09：视频补帧（IJKPlayerExternalRender.drawFrame 后置帧混合）。
                        //   常装钩、开关在拦截器里现查，所以这里不判 Prefs（装钩期它还没 init）。
                        runCatching { com.bilipnp.app.feature.video.FxMemcFeature.install(this, cl) }
                            .onFailure { Logger.e("hook", "fx memc install failed", it) }
                        // ★ 2026-12-09：视频超分（同一锚点 drawFrame 的后置重采样）。
                        runCatching { com.bilipnp.app.feature.video.FxSrFeature.install(this, cl) }
                            .onFailure { Logger.e("hook", "fx sr install failed", it) }
                    }
                    if (HookRegistry.FEATURE_COMPAT in allowed) {
                        runCatching { CompatFeature.installDecoder921(this, cl) }
                            .onFailure { Logger.e("hook", "player decoder 9.21 install failed", it) }
                    }
                    if (HookRegistry.FEATURE_ADBLOCK in allowed) {
                        // 搜索页「移除bilibili热搜榜单 / 移除搜索发现」：okhttp 面 + 宿主数据面。
                        // ★ 2026-12-04：**不要**在这里单独调 `SearchPurifyPageFeature.install` ——
                        //   下面 `AdblockFeature.install` 内部的 site45SearchPurifyPage 已经装了它，
                        //   重复调用会让同一批 ArtMethod 挂两次，触发
                        //   `DUPLICATE hook id=adblock.45`（真机每次启动 1 条）。
                        runCatching { com.bilipnp.app.feature.adblock.SearchPurifyHost.installEarly(this, cl) }
                            .onFailure { Logger.e("hook", "search hide blocks host install failed", it) }
                        runCatching { com.bilipnp.app.feature.adblock.SearchChrome921.install(this, cl, ctx) }
                            .onFailure { Logger.e("hook", "search chrome install failed", it) }
                    }
                }
                runCatching { HostSettingsEntry.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "entry install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.MineEntryFeature.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "mine_entry install failed", it) }
                // ★ 2026-11-29 目标「先适配我的页」：入口之后先接我的页样式/净化/隐藏。
                //   MinePurifyFeature 内部会连锁安装 MineV2Compat + MineV2Purify；
                //   MineStyleFeature 负责旧页 MenuGroup.style 的渲染点强制。
                runCatching { MineStyleFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "mine_style install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.MineChrome921.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "mine chrome install failed", it) }
                runCatching { MinePurifyFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "mine_purify install failed", it) }
                // ★ 2026-11-30：用户空间页两项（9.21 入口面补装）。
                runCatching { com.bilipnp.app.feature.roam.SpaceJsonFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "space json install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.SpaceFixFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "space fix install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.SpaceOkRetroHook.install(this, cl) }
                    .onFailure { Logger.e("hook", "space okretro install failed", it) }
                // ★ 2026-11-29 目标：首页顶部标签/游戏中心图标/搜索框文字。
                //   JsonHookFeature 负责 TabResponse（隐藏顶部标签 + 游戏中心 tab）；
                //   HomeSearchTextFeature 负责搜索胶囊文字；两者都只按开关生效。
                runCatching { JsonHookFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "home json install failed", it) }
                runCatching { HomeSearchTextFeature.installEarly(this, cl) }
                    .onFailure { Logger.e("hook", "home search text install failed", it) }
                // ★ 2026-11-30：底栏「隐藏关注直播头像」（HomeFrameViewModel 状态动作）。
                //   2026-12-05：已提前到 `onPackageLoaded` 的 entry-only 早装块（首帧前就可能派发），
                //   这里不再重复调用（feature 内部有 guard，重复调用也安全）。
                if (HookRegistry.FEATURE_ROAM in allowed) {
                    runCatching { com.bilipnp.app.feature.roam.NativeHostLiquidDock.install(this, cl) }
                        .onFailure { Logger.e("hook", "native bottom liquid dock install failed", it) }
                    runCatching { com.bilipnp.app.feature.roam.HostLiquidDockFeature.install(this, cl) }
                        .onFailure { Logger.e("hook", "Compose bottom liquid dock install failed", it) }
                }
                if (HookRegistry.FEATURE_SPONSOR in allowed) {
                    runCatching { SponsorFeature.install921(this, cl, ctx) }
                        .onFailure { Logger.e("hook", "sponsor 9.21 install failed", it) }
                }
                // ★ 2026-11-29 目标：过滤推荐内容（类型/关键词/时长/播放/评论/点赞）。
                //   三条链路都接：JSON 面、brpc 转换器、pegasus convert。
                runCatching { HomeFilterFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "home filter json install failed", it) }
                runCatching { HomeFeedFilterFeature.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "home feed brpc install failed", it) }
                runCatching { HomeFeedConvertFeature.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "home feed convert install failed", it) }
                // ★ 2026-11-29 目标：动态页按类型/关键词/时长/播放/评论/点赞过滤。
                //   只装 DynFilter（DynamicMoss.dynAll/dynVideo），不放开其它 roam 功能。
                runCatching { com.bilipnp.app.feature.roam.RoamFeature.installDynFilterOnly(this, cl) }
                    .onFailure { Logger.e("hook", "dyn filter install failed", it) }
                // ★ 2026-12-03：杂项保留项（青少年弹窗 / 长按自由复制）也要在 9.21 entryOnly 装上。
                runCatching { com.bilipnp.app.feature.roam.RoamFeature.installMiscOnly(this, cl) }
                    .onFailure { Logger.e("hook", "misc install failed", it) }
                // 2026-12-12：音乐播放器探针已移除（用户决定不做；备份见
                // docs/回退/20261212-music-probe/，结论见 docs/2026-12-12_音乐播放器可行性验证.md）。
                // ★ 2026-11-29 目标：视频详情页剩余项。
                runCatching { AdblockFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "video adblock install failed", it) }
                runCatching { com.bilipnp.app.feature.adblock.PlayerAdBlockFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "player ad block install failed", it) }
                runCatching { com.bilipnp.app.feature.adblock.VipTipFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "video vip tip install failed", it) }
                // ★ 2026-12-04：**不要**在这里再单独调 BangumiAdsFeature / DmFeedbackFeature ——
                //   `AdblockFeature.install()`（上一行）内部的 site41DmFeedback / site45SearchPurifyPage /
                //   site46BangumiAds 已经把它们装过了。重复调用会让同一批 ArtMethod 被挂第二次，
                //   触发 `DUPLICATE hook id=adblock.41/45/46`（真机每次启动 3 条），登记被丢弃。
                runCatching { com.bilipnp.app.feature.roam.CommentCheckFeature.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "video comment check install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.GifReplyFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "video gif reply install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.ImageSaveFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "video image save install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.VideoJsonFeature.install(this, cl) }
                    .onFailure { Logger.e("hook", "video json install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.DmPlayerFeature.install(this, cl, legacyAutoNext = false) }
                    .onFailure { Logger.e("hook", "video dm player install failed", it) }
                runCatching { com.bilipnp.app.feature.adblock.VideoSpaceControls921.install(this, cl, ctx) }
                    .onFailure { Logger.e("hook", "video and space controls install failed", it) }
                Logger.i(
                    "hook",
                    "install done: entry-only surface in ${System.currentTimeMillis() - t0}ms",
                )
            }
            if (Prefs.bool(Prefs.K_MAINT_TOAST_RUN_INFO)) {
                toastRunInfo(ctx, code, name)
            }
            note("entry-only")
            dumpStartup("entry-only")
            return
        }

        // ---- AB 配置面：**提前装**（DexKit 之前）------------------------------------
        // 2026-10-16 真机取证：宿主主进程在 `onModuleLoaded` 后约 1.2s 就出现
        //   `com.bilibili.lib.blconfig.internal.h.f(String,String)` 的 monitor contention
        // （blconfig 内部取值 + 加锁缓存），而 `registerFeatures` 要等 `DexWarmUp.awaitReady`
        // （实测 +3.2s 才轮到 adblock）⇒ 启动期那次布尔读取全部落在装钩之前，覆盖表形同虚设。
        // AbConfigFeature 只用 `Class.forName` + `Method#invoke` 反射、零 DexKit 依赖，
        // 因此提到这里装；它自带幂等守卫，重复调用安全。
        val earlyCl = hostCl
        if (earlyCl != null && HookRegistry.FEATURE_ADBLOCK in allowed) {
            val t0 = System.currentTimeMillis()
            runCatching { AbConfigFeature.install(this, earlyCl) }
                .onFailure { Logger.e("hook", "adblock.ab_config install failed", it) }
            Logger.i(
                "hook",
                "install done: adblock.ab_config(early) in ${System.currentTimeMillis() - t0}ms",
            )
        }

        // ★ 2026-10-13 真机修正（必须保留）：装钩必须在 DexKit 就绪**之后**。
        // 原实现是「warmUp() 后立刻 registerFeatures()」，实测日志顺序为
        //   [sponsor] armed=1/3 ... - 1 MISSED : state anchor unresolved by DexKit
        //   [resolve] resolve: dexkit ready            ← 晚于装钩
        // 而站点判定是一次性的、之后不重试，于是 sponsor 的 seek/state、roam 的
        // live_float 等依赖 DexKit 的站点被**永久**记成 MISSED，功能实际不可用。
        // 修法：warmUp 仍在后台启动，但装钩整体挪到后台线程并先 awaitReady。
        // 主线程不再承担 native 装载与结构查询（架构评审 A8 的线程预算要求）。
        DexWarmUp.warmUp(ctx)

        // ★ entry 不依赖 DexKit，且是用户直接可见的功能：**立刻在主线程装**。
        // 实测把 entry 放在 DexKit feature 之后，会被它们的结构解析拖住数十秒，
        // 用户此时点开设置就是「没有入口」。
        val cl = hostCl
        if (cl != null && HookRegistry.FEATURE_ENTRY in allowed) {
            val t0 = System.currentTimeMillis()
            runCatching { HostSettingsEntry.install(this, cl, ctx) }
                .onFailure { Logger.e("hook", "entry install failed", it) }
            Logger.i("hook", "install done: entry in ${System.currentTimeMillis() - t0}ms (main thread)")
        }
        note("entry")

        // ★★ 自动打开宿主设置页（模块菜单入口）：**只由用户开关控制**。
        //
        // 为什么需要它：模块菜单长在**宿主**的设置页里，而
        // `com.bilibili.app.preferences.BiliPreferencesActivity` **不是 exported** ——
        // `adb shell am start` 会被 `SecurityException: not exported from uid …` 拒掉，
        // 只有宿主自己（或模块，因为跑在宿主进程里）能拉起。本机又没有 root、`uiautomator dump`
        // 一律 Killed，没人点进设置页就取不到 `wire: rect` 坐标、也就没法自己驱动点击复验。
        //
        // 历史与用户报告（m00320「还是自动跳模块菜单」）：早期没有开关时靠
        // `files/bilipnp/autoopen` 标志文件 + `adb shell touch` 触发。真机上那个文件一旦
        // touch 过就一直躺着，于是「开关明明是关的，每次启动照样自动跳」。
        // 现在标志文件**不再是触发源**，只做一次性清理。
        val legacyMarker = File(dir, "autoopen")
        if (legacyMarker.exists()) {
            runCatching { legacyMarker.delete() }
                .onSuccess {
                    Logger.i("entry", "removed legacy autoopen marker")
                }
                .onFailure {
                    Logger.w("entry", "legacy autoopen marker delete failed: ${it.javaClass.simpleName}")
                }
        }
        // ★ 2026-11-05 用户：「启动哔哩哔哩时自动打开模块菜单…删掉」
        //   菜单入口删了，这条**运行时触发器一并退休** —— 否则旧配置里是 true 的机器
        //   会永远自动跳菜单、而且再没有地方能关掉它。
        //   键 `maint.auto_open_menu` 保留（备份/还原不炸），值不再被读取。
        if (Prefs.bool(Prefs.K_MAINT_AUTO_OPEN_MENU)) {
            Prefs.putLocal(Prefs.K_MAINT_AUTO_OPEN_MENU, false)
            Logger.i("entry", "auto-open menu retired; cleared stale pref")
        }

        // ---- 批次6：可选的启动运行信息提示（默认关，K_MAINT_TOAST_RUN_INFO）----
        // 位置有讲究：必须在 entry 装好之后 —— 用户此刻已经能点开菜单，提示内容与事实
        // 一致（"模块已加载"）。若放在 entry 之前，弹完提示却发现设置里没有入口，
        // 这条提示就成了谎话。仍然在主线程，Toast 才能弹出来。
        if (Prefs.bool(Prefs.K_MAINT_TOAST_RUN_INFO)) {
            toastRunInfo(ctx, code, name)
        }
        note("toast")
        dumpStartup("ok")

        Thread({
            if (!DexWarmUp.awaitReady(DEX_READY_TIMEOUT_MS)) {
                Logger.w(
                    "resolve",
                    "dexkit not ready within ${DEX_READY_TIMEOUT_MS}ms " +
                        "(lastError=${DexWarmUp.lastError}); dexkit-backed sites will be MISSED",
                )
            }
            runCatching { registerFeatures(allowed - HookRegistry.FEATURE_ENTRY, ctx) }
                .onFailure { Logger.e("hook", "registerFeatures failed", it) }
            Logger.i("hook", HookRegistry.report())
        }, "bilipnp-hooks").apply { isDaemon = true }.start()
    }

    /**
     * 注册业务 Hook。逐 feature × 逐锚点可见，避免聚合计数掩盖缺失（架构评审 A5）。
     */
    private fun registerFeatures(allowed: Set<String>, ctx: Context) {
        val cl = hostCl ?: run {
            Logger.e("hook", "host classloader lost, no feature installed")
            return
        }

        // 每个 feature 前后各记一条：DexKit 查询在 32 位进程里是 concurrentQueries=1，
        // 一旦某个查询卡住，没有这两条日志就无法定位卡在哪一步（实测踩过）。
        fun install(name: String, body: () -> Unit) {
            Logger.i("hook", "install start: $name")
            val t0 = System.currentTimeMillis()
            runCatching(body).onFailure { Logger.e("hook", "$name install failed", it) }
            Logger.i("hook", "install done: $name in ${System.currentTimeMillis() - t0}ms")
        }

        // ★ 顺序有讲究：entry 不依赖 DexKit，且是用户直接可见的功能，
        // 必须排在 DexKit 重的 feature 之前，否则会被它们的解析耗时拖住。
        if (HookRegistry.FEATURE_ENTRY in allowed) {
            install("entry") { HostSettingsEntry.install(this, cl, ctx) }
        }

        if (HookRegistry.FEATURE_SPONSOR in allowed) {
            install("sponsor") { SponsorFeature.install(this, cl, ctx) }
        }

        if (HookRegistry.FEATURE_QUALITY in allowed) {
            install("quality") { QualityFeature.install(this, cl, ctx) }
        }

        // 「净化开屏页面」：**已在 onPackageLoaded 早装**（见那里的注释），这里只兜底。
        // 旧写法 `if (K_ROAM_PURIFY_SPLASH && FEATURE_ADBLOCK !in allowed)` 是死代码 ——
        // `allowed` 来自 ProcessPolicy.allowedFeatures(proc)，主进程恒为 ALL_FEATURES，
        // 条件永远不成立；真正生效的只有 adblock 总装里那句 site0，而它要等 DexKit。
        // 现在 installSplash 自带幂等守卫，重复调用直接返回。
        install("adblock.splash") { AdblockFeature.installSplash(this, cl) }

        if (HookRegistry.FEATURE_ADBLOCK in allowed) {
            install("adblock") { AdblockFeature.install(this, cl) }
            // fastjson JSON 层净化（批1：用户空间/游戏中心/红点/大会员横幅/直播遮罩）
            install("adblock.json") { JsonHookFeature.install(this, cl) }
            // 2026-11-06：屏蔽视频详情页的「开通大会员」提示（ViewReply#getVipActive 置空）
            install("adblock.rm_vip_tip") { VipTipFeature.install(this, cl) }
            // 2026-11-06：移除首页搜索框内的轮播文字（home.rm_search_text）。
            //   主装载点已提前到 onPackageLoaded（installEarly，修复首屏竞态）；
            //   这里只是兜底重试 —— 早装成功时它直接返回，不会重复注册。
            install("home.rm_search_text") { HomeSearchTextFeature.install(this, cl) }
        }

        if (HookRegistry.FEATURE_COMPAT in allowed) {
            install("compat") { CompatFeature.install(this, cl, proc) }
        }

        if (HookRegistry.FEATURE_ROAM in allowed) {
            install("roam") { RoamFeature.install(this, cl, ctx) }
            // 2026-12-09：视频补帧（7.4.0 ~ 9.20 主线）。
            install("roam.memc") { com.bilipnp.app.feature.video.FxMemcFeature.install(this, cl) }
            // 2026-12-09：视频超分（7.4.0 ~ 9.20 主线）。
            install("roam.sr") { com.bilipnp.app.feature.video.FxSrFeature.install(this, cl) }
            // 2026-11-05：节日主题
            install("roam.festival") { FestivalThemeFeature.install(this, cl) }
            // 2026-11-06：宿主内菜单的选图/选字体结果回收（B 站进程没有我们的 Activity）
            install("picker.host_result") { HostResultBridge.install(this, cl) }
        }

        // 以下 feature 尚未落地：如实登记"未装"，不得伪装成已装。
        // ★ 2026-10-13 修正：原式漏减 FEATURE_ENTRY，导致 entry 多出一条
        //   `- 0 MISSED : feature not yet ported`（与真实的 site 0 撞号），
        //   真机报告里 [entry] 因此显示 armed=3/5 而实际只有 4 个站点。
        val pending = allowed - HookRegistry.FEATURE_SPONSOR -
            HookRegistry.FEATURE_QUALITY - HookRegistry.FEATURE_ADBLOCK -
            HookRegistry.FEATURE_COMPAT - HookRegistry.FEATURE_ROAM -
            HookRegistry.FEATURE_ENTRY
        for (feature in pending) {
            HookRegistry.register(
                feature = feature,
                siteIndex = 0,
                targetSig = "not-implemented",
                resolved = false,
                armed = false,
                reason = "feature not yet ported",
            )
        }
    }

    // ---- 工具 ----------------------------------------------------------------

    /**
     * 启动运行信息提示（批次6）。文案由 [RunInfo] 拼装（纯逻辑、有单测），
     * 这里只负责取当前开关状态并弹出去；弹不出只记日志，不影响任何功能。
     */
    private fun toastRunInfo(ctx: Context, code: Long, name: String) {
        runCatching {
            val msg = RunInfo.text(
                hostVersionName = name,
                hostVersionCode = code,
                master = Prefs.bool(Prefs.K_MASTER),
                enabled = RunInfo.enabledLabels(
                    adblock = Prefs.bool(Prefs.K_FEAT_ADBLOCK),
                    // 2026-10-30 用户「删掉不需要总闸」：画质只看模块总开关，不再有单独的功能闸。
                    quality = Prefs.bool(Prefs.K_MASTER),
                    sponsor = Prefs.bool(Prefs.K_FEAT_SPONSOR),
                    compat = Prefs.bool(Prefs.K_FEAT_COMPAT),
                    roam = Prefs.bool(Prefs.K_FEAT_ROAM),
                ),
            )
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }.onFailure { Logger.w("lifecycle", "run info toast failed: ${it.javaClass.simpleName}") }
    }

    @Suppress("DEPRECATION")
    private fun readHostVersion(ctx: Context): Pair<Long, String> = runCatching {
        val pi = ctx.packageManager.getPackageInfo(HOST_PACKAGE, 0)
        @Suppress("DEPRECATION")
        val code = pi.versionCode.toLong()
        val name = pi.versionName ?: ""
        code to name
    }.getOrDefault(-1L to "")

    /**
     * 崩溃兜底：把未捕获异常写进 `crash.log`（2026-10-29 用户：日志页分成运行日志 / 崩溃日志）。
     *
     * 纪律：
     * - **链式转交**：先写自己的文件，再把异常交回原 handler —— 绝不吞掉宿主崩溃
     *   （吞掉会让「宿主崩了但没记录」变成「宿主假死不崩」，比不装更糟）；
     * - 只装一次（`crashGuard`），重复 onCreate 不重复包裹；
     * - 同步 append（不走 [Logger] 的异步队列：崩溃时写线程多半已死）；
     * - 内容只记类名 / 栈帧 / 消息，不额外采集用户数据（与 [Logger] 的脱敏口径一致）。
     */
    private fun installCrashHandler(dir: File) {
        if (!crashGuard.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val sb = StringBuilder()
                sb.append("\n=== ").append(java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
                    .append(" · thread=").append(thread.name).append(" ===\n")
                sb.append(error.javaClass.name).append(": ").append(error.message).append('\n')
                error.stackTrace.take(40).forEach { sb.append("    at ").append(it).append('\n') }
                var cause = error.cause
                var depth = 0
                while (cause != null && depth++ < 3) {
                    sb.append("Caused by: ").append(cause.javaClass.name)
                        .append(": ").append(cause.message).append('\n')
                    cause.stackTrace.take(20).forEach { sb.append("    at ").append(it).append('\n') }
                    cause = cause.cause
                }
                Logger.appendCrash(sb.toString())
            }
            if (previous != null) previous.uncaughtException(thread, error)
        }
        Logger.i("lifecycle", "crash handler installed dir=${dir.name}")
    }
}
