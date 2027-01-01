package com.bilipnp.app

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.widget.Toast
import com.bilipnp.app.core.config.ConfigCommandFile
import com.bilipnp.app.core.config.ConfigReceiver
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.framework.FeatureCapability
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.HostSignature
import com.bilipnp.app.core.framework.HostVersion
import com.bilipnp.app.core.framework.ProcessPolicy
import com.bilipnp.app.core.framework.RunInfo
import com.bilipnp.app.core.resolve.AnchorResolver
import com.bilipnp.app.core.resolve.DexWarmUp
import com.bilipnp.app.core.resolve.GeneratedAnchors
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.AbConfigFeature
import com.bilipnp.app.feature.adblock.AdblockFeature
import com.bilipnp.app.feature.adblock.JsonHookFeature
import com.bilipnp.app.feature.adblock.VipTipFeature
import com.bilipnp.app.feature.compat.CompatFeature
import com.bilipnp.app.feature.entry.HostSettingsEntry
import com.bilipnp.app.feature.home.HomeSearchTextFeature
import com.bilipnp.app.feature.roam.HomeFeedConvertFeature
import com.bilipnp.app.feature.roam.HomeFeedFilterFeature
import com.bilipnp.app.feature.roam.HomeFilterFeature
import com.bilipnp.app.feature.roam.MinePurifyFeature
import com.bilipnp.app.feature.roam.MineStyleFeature
import com.bilipnp.app.feature.roam.RoamFeature
import com.bilipnp.app.feature.sponsor.SponsorFeature
import com.bilipnp.app.core.hook.IHookBridge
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
class ModuleCore(
    private val xp: IHookBridge,
) {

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

    fun onModuleLoaded(processName: String) {
        // 2026-12-16：HookMeter 改由「调试模式」总闸控制（Prefs.syncDebugSwitch 里同步），
        // 这里不再按 BuildConfig.DEBUG 无条件开启。
        proc = ProcessPolicy.classify(processName, com.bilipnp.app.zygisk.RuntimeEnv.hostPackage)
        procKnown = true
        // 框架信息：`this` 就是 IHookBridge，直接问它，不写死常量。
        runCatching {
            com.bilipnp.app.core.framework.FrameworkInfo.bind(
                xp.frameworkName, xp.frameworkVersion, xp.apiVersion,
            )
            Logger.i(
                "lifecycle",
                "framework=${xp.frameworkName} ${xp.frameworkVersion} api=${xp.apiVersion}",
            )
        }.onFailure {
            Logger.w("lifecycle", "framework info unavailable: ${it.javaClass.simpleName}")
        }
        Logger.i("lifecycle", "onModuleLoaded proc=${proc.name}")
    }

    fun onPackageReady(first: Boolean) {
        Logger.i("lifecycle", "onPackageReady first=$first")
    }

    fun onPackageLoaded(packageName: String, appInfo: ApplicationInfo, defaultClassLoader: ClassLoader) {
        if (packageName != com.bilipnp.app.zygisk.RuntimeEnv.hostPackage) return
        // 宿主的插件化框架会重复触发 Application.onCreate（实测最多 13 次），
        // 因此初始化必须幂等。
        if (!initGuard.compareAndSet(false, true)) return

        val cl = runCatching { defaultClassLoader }.getOrNull() ?: return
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
            // 9.21 入口先行的早装块同样受进程策略约束：:web 只允许 compat/entry，
            // 不能因为这里没加 gate 就把底栏/搜索/主题/空间等主进程钩子装进 :web。
            // proc 未知时保持旧行为（全装），避免 onModuleLoaded 未回调时误关主进程。
            if (!procKnown || proc == ProcessPolicy.Proc.MAIN) {
            // 9.21 首页 tab 数据在 Application.onCreate 前装配完；顶部标签/游戏中心
            // 必须走 BottomBarFeature 的早期解析出口，搜索框文字同理走 installEarly。
            runCatching { com.bilipnp.app.feature.roam.BottomBarFeature.installEarly(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only bottom early failed: ${it.javaClass.simpleName}") }
            runCatching { HomeSearchTextFeature.installEarly(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only search early failed: ${it.javaClass.simpleName}") }
            // 首页首屏/缓存数据在 onHostReady 前就可能装配，过滤钩必须早挂。
            runCatching { HomeFeedFilterFeature.installEarly(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only home filter early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-05：开屏净化必须**早于** onHostReady —— 9.21 的冷启动选片
            //   `MainActivitySplashComponentExtKt.e() → SplashManager.a(false, COLD)`
            //   可能在 entry-only 主线（真机实测 400~1100ms）跑完之前就发生。
            //   installSplash 只用 Class.forName + 反射、零 DexKit 依赖；开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.adblock.AdblockFeature.installSplash(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only splash early failed: ${it.javaClass.simpleName}") }
            // 底栏 badge/cover 同属「首帧前就可能派发」：action 构造器钩也提前到这里装。
            //   Prefs 此刻还没 init ⇒ install 只做反射预解析，开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.roam.BottomTabLiveAvatarFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only bottom clean early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-06：液态底栏的 Compose 钩必须早于底栏首帧 —— 主题应用后底栏会重建，
            //   晚装会错过 setContent/row 的首次组合，表现就是「主题把液态底栏顶掉」。
            runCatching { com.bilipnp.app.feature.roam.HostLiquidDockFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only liquid dock early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-06：主题应用适配（9.21 entry-only 之前漏装这两条）。
            //   - SkinJsonFeature：改写 `/x/resource/show/skin` + `/x/garb/` 响应里的
            //     `data.user_equip`，这是「导入/应用主题后重启又被服务端覆盖」的根因修复；
            //   - GarbHookFeature：9.21 的取装扮汇聚点已迁到 `GarbManager`（com.bilibili.lib.ui.garb），
            //     旧 `ui.garb.core.g` / `ui.garb.j` 锚点已消失；feature 内部会补钩 GarbManager。
            //   两者都只用 Class.forName + 反射，开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.roam.SkinJsonFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only skin_json early failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.GarbHookFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only garb_hook early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-06：**启动图替换在 9.21 上从来没装过** ——
            //   旧路径只在 `RoamFeature.install()` 里调 SplashFeature / SplashOverlayFeature，
            //   而 entry-only 宿主不跑 RoamFeature.install（真机 hook 报告里 site 54 / 150
            //   一条都没有，`BrandSplashHelper` 类在 9.21 也已删除）。
            //   这里补装；两条都零 DexKit 依赖、开关在拦截器里现查。
            //   ⚠️ 此刻 Prefs 还没 init（onPackageLoaded 阶段拿不到 Context），
            //   所以 SplashFeature 的开关判定被设计成「Prefs 未就绪就一律先挂上」。
            runCatching { com.bilipnp.app.feature.roam.SplashFeature.install(xp, cl, null) }
                .onFailure { Logger.w("lifecycle", "entry-only splash early failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.SplashOverlayFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only splash overlay early failed: ${it.javaClass.simpleName}") }
            // **根因**：
            //   `PendantFeature.install()` 只被 `RoamFeature.install()` 调用，而 entry-only
            //   宿主（9.21）根本不跑 RoamFeature.install ⇒ site 151 两条钩子从来没装过，
            //   写进配置的挂件 URL 没有任何代码去读。
            //   它只用 Class.forName + 反射（零 DexKit 依赖），符合早装标准；
            //   开关在拦截器里逐次现查（此刻 Prefs 还没 init）。
            runCatching { com.bilipnp.app.feature.roam.PendantFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only pendant early failed: ${it.javaClass.simpleName}") }
            // 同挂件的根因：
            //   9.21 的空间页是 H5（`LocalAuthorSpaceActivity` + `HiloWebView`），
            //   头图替换走 `HiloClient#shouldInterceptRequest` + `onPageFinished` 注入 JS；
            //   而这条只挂在 `RoamFeature.install()` 里，entry-only 宿主不跑它 ⇒ 从来没装过。
            //   只用 Class.forName + 反射（零 DexKit 依赖），开关在拦截器里现查。
            runCatching { com.bilipnp.app.feature.roam.SpaceHeaderWebHook.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only space header web early failed: ${it.javaClass.simpleName}") }
            //   `CommentBgLocalHook` / `LocalGarbImageHook` / `SvgaLocalHook` / `LocalGarbAssets`
            //   已整体删除；这四项只保留「本地装扮库筛选 + 保存到本地」。
            //   评论区只剩头像挂件还需要联动，单独拆成 `CommentPendantLocalHook`。
            runCatching { com.bilipnp.app.feature.roam.CommentPendantLocalHook.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only comment pendant early failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-11：空间页动态卡的 H5 覆盖层（`SpaceCardJs`）与 Sentinel 服务
            //   随动态卡片功能一并删除；空间头图/挂件链路不受影响。

            // ★★ 2026-12-07 评论头像挂件：评论列表是 Compose 渲染，所有 View/getter 钩子
            //   实测零命中 ⇒ 改在 **okhttp 响应 JSON** 层（与空间头图同一条通道）。
            runCatching { com.bilipnp.app.feature.roam.CommentPendantJson.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "entry-only comment pendant early failed: ${it.javaClass.simpleName}") }
            // ★★ 2026-12-07：空间 JSON 改写必须**早装且强制挂上** ——
            //   早装时 Prefs 还没 init，`needSpaceRewrite()` 恒 false 会导致钩子不装；
            //   而这条通道还负责「记下你自己那份官方挂件 URL」
            //   （评论区 Compose 渲染只能按该 URL 精确替换，见 PendantFeature）。
            runCatching { com.bilipnp.app.feature.roam.SpaceJsonFeature.install(xp, cl, forceOn = true) }
                .onFailure { Logger.w("lifecycle", "entry-only space json early failed: ${it.javaClass.simpleName}") }
            // ★★★ 2026-12-09 **表情功能整体删除**（代码已删）。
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
        }
        val earlyAllowed: Set<String> =
            if (entryOnlyHost) emptySet()
            else if (procKnown) ProcessPolicy.allowedFeatures(proc)
            else HookRegistry.ALL_FEATURES

        if (HookRegistry.FEATURE_ROAM in earlyAllowed) {
            // ★ 2026-10-19 时序定论之后：底栏的**捕获 + 解析出口过滤**必须是早装的 ——
            // 真机实测 tab 数据在 Application.onCreate 之前约 3 秒就装配完，晚装的钩子必然零命中。
            // 配置与签名闸门在钩子内部延迟判定（见 BottomBarFeature.gateOpen）。
            runCatching { com.bilipnp.app.feature.roam.BottomBarFeature.installEarly(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early bottom install failed: ${it.javaClass.simpleName}") }
            // 「点击头像跳转我的页」已删除（功能下线）。
            //   「我的」页三个渲染点钩子（样式 / 入口 / 过滤+净化）原来要等 `DexWarmUp.awaitReady`
            //   （实测 +3.2s）之后才装，而页面首帧可能在那之前就用**未过滤**数据渲染过，
            //   之后重绑才滤掉 ⇒ 用户看到闪一下。这三处全靠 `Class.forName` + 反射、**不依赖 DexKit**，
            //   所以提前到这里装；各 feature 内部有幂等守卫，`registerFeatures` 再装一次安全。
            runCatching { com.bilipnp.app.feature.roam.MineStyleFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_style failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.MinePurifyFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_purify failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.MineV2Purify.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_v2_purify failed: ${it.javaClass.simpleName}") }
            runCatching { com.bilipnp.app.feature.roam.MineEntryFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early mine_entry failed: ${it.javaClass.simpleName}") }
            // 真机截图证实冷启动
            //   看到的是 Android 12+ **系统 SplashScreen**（白底+图标，system_server 在
            //   App 代码前绘制），品牌启动页 Activity 不启动，`BrandSplashHelper#j` 无从触发。
            //   SplashOverlayFeature 在 MainActivityV2#onCreate 后盖自绘启动页；
            //   必须早装 —— registerFeatures 要等 DexWarmUp（实测 +0.4~3.2s），
            //   会错过 onCreate。零 DexKit 依赖（Class.forName + 反射），符合早装标准；
            //   开关在 onMainCreated 里现查（此刻 Prefs 可能还没 init）。
            runCatching { com.bilipnp.app.feature.roam.SplashOverlayFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early splash_overlay failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-25：默认倍速 / 长按加速倍速。只用 Class.forName + 反射、零 DexKit 依赖；
            //   提前到 onPackageLoaded 早装，避免冷启动首个播放页在 registerFeatures 的 DexWarmUp
            //   等待期内创建而漏套默认倍速（2026-12-25 实测：冷启动直接 deep link 进播放页时，
            //   该页的 PlaySpeedManagerImpl 构造早于晚装时刻，没吃到默认值）。
            //   档位在拦截器里现查（此刻 Prefs 可能还没 init，读不到 = 不改）；feature 内有幂等守卫。
            runCatching { com.bilipnp.app.feature.roam.PlaybackSpeedFeature.install(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early playback_speed failed: ${it.javaClass.simpleName}") }
        }

        if (HookRegistry.FEATURE_ADBLOCK in earlyAllowed) {
            // 首次进首页不生效 → 装晚竞态修复。
            //   旧路径 registerFeatures 要等 DexWarmUp.awaitReady（真机实测 +0.4~3.2s），
            //   而首页搜索词的**第一轮**下发（gp → eu → du）早于它 ⇒ 首次写入落在未装钩窗口。
            //   HomeSearchTextFeature 只用 Class.forName + getDeclaredMethod、零 DexKit 依赖，
            //   提前到 onPackageLoaded 装（此刻在任何 UI/网络之前）；开关 home.rm_search_text
            //   在拦截器里现查（此刻 Prefs 还没 init，判不了）。
            runCatching { HomeSearchTextFeature.installEarly(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early home_search_text failed: ${it.javaClass.simpleName}") }
            // 两个根因：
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
            runCatching { com.bilipnp.app.feature.adblock.SearchPurifyHost.installEarly(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early search_purify failed: ${it.javaClass.simpleName}") }
            //   → 根因之一就是**装晚了**：旧路径在 registerFeatures（要等 DexWarmUp.awaitReady，
            //     真机日志实测 +0.4~3.2s），而 7.4.0 的开屏选片在 MainActivityV2/StartupFragmentV2
            //     首帧之前就跑完了（`ad/z.s → Splash$isValid`），冷启动第一次必然漏。
            //   开屏净化只用 Class.forName + 反射、零 DexKit/Context 依赖，所以提到这里早装；
            //   开关 `roam.purify_splash` 在拦截器里现查（此刻 Prefs 还没 init，判不了）。
            runCatching { AdblockFeature.installSplash(xp, cl) }
                .onFailure { Logger.w("lifecycle", "early splash install failed: ${it.javaClass.simpleName}") }
        }
    }

    // ---- 装钩 ----------------------------------------------------------------

    /**
     * 基础设施钩子。业务 Hook 全部在它内部、拿到 `Context` 之后才注册。
     *
     * ★ 2026-10-13 加固：从**一条**入口扩成两条。
     * 主路径 `Application.onCreate` 有个隐藏前提 —— 宿主的 Application 子类必须
     * `super.onCreate()`；B站用自定义 `TribeAppComponentFactory`，这个前提不能假设。
     * 因此再加一条**框架保证一定被调用**的兜底：
     * `Instrumentation.callApplicationOnCreate(Application)`。
     * 两条都只做同一件事，由 CAS 保证只执行一次。
     */
    private fun installEntryHook(cl: ClassLoader) {
        runCatching {
            val appCls = Class.forName("android.app.Application", false, cl)
            xp.hook(appCls.getDeclaredMethod("onCreate"))
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
            .onFailure {
                Logger.e("lifecycle", "onHostReady failed", it)
                writeZygiskStatus(ctx, false, "启动异常：" + it.javaClass.simpleName)
            }
    }

    /** 单个 feature 安装耗时超过该阈值（ms）才记一行，避免启动日志膨胀。 */
    private val SLOW_INSTALL_MS = 20L

    /**
     * 2026-12-22 启动基线诊断：给延迟装配线程里的每个 `install(xp, cl)` 计时。
     *
     * 背景：真机冷启动日志里 `dexkit ready` 之后有一段 ~1.75s 无日志区间（`live_json921 arm failed`
     * → `live_chrome921 installed`），不知道花在哪个 feature 上。这里只对 ≥[SLOW_INSTALL_MS]
     * 的记一行 `install <name> <ms>ms`，正常快的 feature 不产生任何日志。
     */
    private inline fun <T> timed(name: String, block: () -> T): T {
        val t0 = System.currentTimeMillis()
        try {
            return block()
        } finally {
            val ms = System.currentTimeMillis() - t0
            if (ms >= SLOW_INSTALL_MS) {
                Logger.i("hook", "install " + name + " " + ms + "ms")
            }
        }
    }

    /**
     * Zygisk 运行状态心跳（2026-12-16）：写到宿主内部 files/bilipnp/status.txt，
     * 供 Root 侧 service.sh 轮询并 `ksud module config set override.description` 更新
     * 管理器模块页的绿勾/红叉。只在 Zygisk 模式 + 主进程写。
     * 格式：`OK <epochSeconds> 运行正常` 或 `ERR <epochSeconds> <原因>`。
     */
    private fun writeZygiskStatus(ctx: Context, ok: Boolean, detail: String) {
        if (!com.bilipnp.app.zygisk.RuntimeEnv.active) return
        if (proc != ProcessPolicy.Proc.MAIN) return
        runCatching {
            val dir = File(ctx.filesDir, "bilipnp").apply { mkdirs() }
            val ts = System.currentTimeMillis() / 1000L
            val line = (if (ok) "OK" else "ERR") + " " + ts + " " + detail.replace('\n', ' ')
            File(dir, "status.txt").writeText(line)
        }
    }

    /**
     * Zygisk 入口专用（2026-12-16）：ZygiskEntry 是在 `Instrumentation.callApplicationOnCreate`
     * 钩子里才拿到宿主 CL 并调用 onPackageLoaded 的；此时再挂的
     * `callApplicationOnCreate` 兜底钩不会在当前这次调用里执行，而 B 站 Application.onCreate
     * 又不一定调用 super —— 两条入口钩都不触发 ⇒ onHostReady 从不执行 ⇒ 我的页入口/液态底栏
     * 等 onHostReady 才装的功能全丢（但 onPackageLoaded 早装的主题类钩还在）。
     * 所以 ZygiskEntry 在 onPackageReady 之后直接调这里（CAS 幂等，后续 Application.onCreate
     * 钩再触发也是 no-op）。
     */
    fun onHostReadyFromZygisk(ctx: Context) = onHostReadyOnce(ctx)

    // ---- 三道门 --------------------------------------------------------------

    private fun onHostReady(ctx: Context) {
        // ★ 2026-12-14 审核 M-6（第一步：**先量化**）。
        //   这里整段跑在宿主的 `Application.onCreate` 关键路径上（主线程）。之前只有
        //   entry 一步有计时，没法回答"该把哪一步挪到后台"。先逐步计时，
        //   真机看一条 `startup(ok) log=.. prefs=.. …` 再决定外移顺序 —— 见审核报告 §8。
        // ★ 2026-12-14 卡顿取证：装主线程探针（阈值 120ms）。
        //   "切底栏很卡"查了四轮都靠猜（GXInfo 掉帧但 GPU 只占 3~5ms、trace p50 正常），
        //   必须先抓住**是哪一次消息分发卡住的**。探针只在超时时打栈，常态零开销。
        // ★ 2026-12-30 审核修复：探针并非零成本 —— `Looper.setMessageLogging` 让主线程
        //   对**每条消息**拼 `">>>>> Dispatching to …"` 字符串，另有 50ms 轮询线程常驻。
        //   改为 Prefs.init 之后按「调试模式」总闸安装（见下），默认关闭。
        writeZygiskStatus(ctx, false, "注入中")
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

        // 运行日志与崩溃日志只写宿主内部 filesDir：外部 filesDir 在 Android 10 及以下
        // 可被持存储权限的其他应用读取，而日志里可能有用户内容。需要留档时由日志页的
        // “保存”动作显式复制到外部目录，日常落盘不暴露。
        // 2026-12-30 审核修复：删掉未使用的 `val dir = getExternalFilesDir(...)`（主线程无用 I/O）。
        val logDir = File(ctx.filesDir, "bilipnp").apply { mkdirs() }
        Logger.init(logDir)
        installCrashHandler(logDir)
        if (proc == ProcessPolicy.Proc.MAIN) {
            runCatching { com.bilipnp.app.core.util.CrashExitCollector.collectAsync(ctx, ctx.packageName) }
                .onFailure { Logger.w("crash", "exit-info start failed: ${it.javaClass.simpleName}") }
        }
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
            writeZygiskStatus(ctx, false, "宿主版本不支持（$name）")
            dumpStartup("reject-version")
            return
        }

        // 门 2：签名
        if (!HostSignature.verify(ctx)) {
            note("gate-sign")
            writeZygiskStatus(ctx, false, "宿主签名校验失败")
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
            // 2026-12-16：子进程（:download / :pushservice 等）不初始化 Prefs、不注册
            // ConfigReceiver，但「调试模式」总闸应同样生效 —— 轻量读一次宿主 SP 的
            // maint.debug（默认 false）。只读一次：子进程常驻期间不再追踪开关变化。
            runCatching { com.bilipnp.app.core.util.DebugMode.set(Prefs.readDebugModeDirect(ctx)) }
            return
        }

        // ---- 以下初始化只在**真要装业务钩子**的进程里做（主进程 / :web）----
        //   顺序调整见上面的注释：子进程在门 3 就退出了，没必要付这些 IPC/磁盘开销。
        // 再试一次远端（onPackageLoaded 时服务可能还未就绪）。
        Prefs.init(ctx)
        note("prefs")
        // 2026-12-31：预置索引落盘 —— 三份索引（np-skin-index / np-mall-index / dcard-index）随 APK
        // assets 打包，缺失时后台复制到各 Store 的读取位置（已有文件不动）。用户无需 adb push 或联网。
        runCatching { com.bilipnp.app.core.config.PresetSeed.seedAsync(ctx) }
            .onFailure { Logger.w("lifecycle", "preset seed: ${it.javaClass.simpleName}") }
        // 2026-12-30 审核修复：卡顿探针按调试模式（maint.debug）准入 —— Prefs.init 已同步 DebugMode。
        // 默认关闭，不再让每条主线程消息都付拼串成本；打开调试后仍可按原方式抓栈。
        if (com.bilipnp.app.core.util.DebugMode.on) {
            runCatching { com.bilipnp.app.core.util.MainThreadWatchdog.install(120L) }
                .onFailure { Logger.w("lifecycle", "stall watchdog install failed: ${it.javaClass.simpleName}") }
        }
        // ★ 2026-12-20：启动图预热（Prefs 就绪后立刻在后台解码一次），
        //   避免冷启动首帧宿主原启动图闪现（见 SplashFeature.warmSplashBitmap）。
        //   启动图只在主进程，:web 进程预热没有意义。
        if (proc == ProcessPolicy.Proc.MAIN) {
            runCatching { com.bilipnp.app.feature.roam.SplashFeature.warmSplashBitmap() }
        }

        // ★ 2026-12-13：锚点解析器绑定宿主元信息 + 加载上次的解析缓存。
        //   必须在任何 feature 装钩之前：缓存键是 hostCode + 宿主签名，
        //   而签名读取是 PackageManager IPC，不能在每条装钩路径上重复做。
        //   失败只记日志 —— 解析器退化为「每次走候选链」，功能不受影响。
        runCatching {
            AnchorResolver.bind(
                ctx = ctx,
                hostCode = code,
                hostSig = HostSignature.digest(ctx)?.take(16) ?: "nosig",
                moduleCode = BuildConfig.VERSION_CODE,
                specVersion = GeneratedAnchors.SPEC_VERSION,
            )
        }.onFailure { Logger.w("anchor", "bind failed: ${it.javaClass.simpleName}") }
        note("anchor")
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
        // 入口先独立成一层，
        // 其余功能在后续轮次按 9.21 锚点逐个复核后再放开（HostVersion.entryOnly）。
        if (version.entryOnly) {
            // ★ 2026-12-21：DexKit 预热必须在 entryOnly 分支内启动。
            //   9.21 / 9.24 都是 entryOnly 宿主，本分支末尾必定 return，下面「非 entryOnly
            //   主路径」的 DexWarmUp.warmUp(ctx) 永远不可达 ⇒ bridge 恒为 null，依赖
            //   DexWarmUp.bridgeOrNull() 的锚点解析（底栏 JSON 类等）全部静默 MISS。
            //   warmUp 只起后台线程、立即返回，不占主线程；真正要查 DexKit 的地方 awaitReady。
            if (proc == ProcessPolicy.Proc.MAIN) {
                runCatching { DexWarmUp.warmUp(ctx) }
                    .onFailure { Logger.w("resolve", "dexkit warmup failed: ${it.javaClass.simpleName}") }
            }
            val cl = hostCl
            if (cl != null && HookRegistry.FEATURE_ENTRY in allowed) {
                val t0 = System.currentTimeMillis()
                if (proc == ProcessPolicy.Proc.MAIN) {
                    // 搜索净化数据面：首帧搜索框/热搜就会读，保留在主线程。
                        if (HookRegistry.FEATURE_ADBLOCK in allowed) {
                            // 搜索页「移除bilibili热搜榜单 / 移除搜索发现」：okhttp 面 + 宿主数据面。
                            // ★ 2026-12-04：**不要**在这里单独调 `SearchPurifyPageFeature.install` ——
                            //   下面 `AdblockFeature.install` 内部的 site45SearchPurifyPage 已经装了它，
                            //   重复调用会让同一批 ArtMethod 挂两次，触发
                            //   `DUPLICATE hook id=adblock.45`（真机每次启动 1 条）。
                            runCatching { com.bilipnp.app.feature.adblock.SearchPurifyHost.installEarly(xp, cl) }
                                .onFailure { Logger.e("hook", "search hide blocks host install failed", it) }
                    }
                }

                // ---- 首帧必需（主线程） ----------------------------------------------
                // 入口 / 我的页 / 首页 tab 与过滤 / 底栏 / 首页卡片标签 / 动态过滤：
                // 这些在首帧或首屏数据里就会被读到。
                runCatching { HostSettingsEntry.install(xp, cl, ctx) }
                    .onFailure { Logger.e("hook", "entry install failed", it) }
                // 2026-12-17：宿主内公告 / 版本更新弹窗（打开 B 站时检查一次，每条只弹一次）。
                if (proc == ProcessPolicy.Proc.MAIN) {
                    runCatching { com.bilipnp.app.feature.notice.NoticePopupFeature.install(xp, cl) }
                        .onFailure { Logger.e("hook", "notice popup install failed", it) }
                }
                // 以下全部是主进程功能（我的页 / 首页过滤 / 底栏 / 动态过滤）。
                // :web 的 allowed 只有 compat/entry，不能仅凭 FEATURE_ENTRY 就继续往下装。
                if (proc == ProcessPolicy.Proc.MAIN) {
                // ★ 2026-12-30 审核修复（P0-1）：AB 配置覆盖层（AVIF 禁用 / P2P 上传下载 / 旧收藏 / 稳定 CDN）。
                //   原先唯一调用点在「非 entryOnly 主路径」（return 之后的死代码，已删除），
                //   而三个支持版本全部 entryOnly ⇒ 该层从未装钩，相关开关点了没反应。
                //   放首帧段最前：宿主启动 ~1.2s 就会读 blconfig，晚装则覆盖表形同虚设。
                //   准入 = 总闸开 且 adblock/roam 任一面开（见 AbConfigFeature.enabled()）。
                if (AbConfigFeature.enabled()) {
                    runCatching { AbConfigFeature.install(xp, cl) }
                        .onFailure { Logger.e("hook", "adblock.ab_config install failed", it) }
                }
                runCatching { com.bilipnp.app.feature.roam.MineEntryFeature.install(xp, cl, ctx) }
                    .onFailure { Logger.e("hook", "mine_entry install failed", it) }
                // ★ 2026-11-29 目标「先适配我的页」：入口之后先接我的页样式/净化/隐藏。
                //   MinePurifyFeature 内部会连锁安装 MineV2Compat + MineV2Purify；
                //   MineStyleFeature 负责旧页 MenuGroup.style 的渲染点强制。
                runCatching { MineStyleFeature.install(xp, cl) }
                    .onFailure { Logger.e("hook", "mine_style install failed", it) }
                runCatching { com.bilipnp.app.feature.roam.MineChrome921.install(xp, cl, ctx) }
                    .onFailure { Logger.e("hook", "mine chrome install failed", it) }
                // ★ 2026-12-15 惰性装钩：开关关着就不装（省掉 LSPlant 隧道成本）。
                if (MinePurifyFeature.enabled()) {
                    runCatching { MinePurifyFeature.install(xp, cl) }
                        .onFailure { Logger.e("hook", "mine_purify install failed", it) }
                }
                // ★ 2026-11-29 目标：首页顶部标签/游戏中心图标/搜索框文字。
                //   JsonHookFeature 负责 TabResponse（隐藏顶部标签 + 游戏中心 tab）；
                //   HomeSearchTextFeature 负责搜索胶囊文字；两者都只按开关生效。
                runCatching { JsonHookFeature.install(xp, cl) }
                    .onFailure { Logger.e("hook", "home json install failed", it) }
                // ★ 2026-12-15 惰性装钩：开关关着就不装。
                if (HomeSearchTextFeature.enabled()) {
                    runCatching { HomeSearchTextFeature.installEarly(xp, cl) }
                        .onFailure { Logger.e("hook", "home search text install failed", it) }
                }
                // ★ 2026-11-30：底栏「隐藏关注直播头像」（HomeFrameViewModel 状态动作）。
                //   2026-12-05：已提前到 `onPackageLoaded` 的 entry-only 早装块（首帧前就可能派发），
                //   这里不再重复调用（feature 内部有 guard，重复调用也安全）。
                if (HookRegistry.FEATURE_ROAM in allowed) {
                    runCatching { com.bilipnp.app.feature.roam.NativeHostLiquidDock.install(xp, cl) }
                        .onFailure { Logger.e("hook", "native bottom liquid dock install failed", it) }
                    runCatching { com.bilipnp.app.feature.roam.HostLiquidDockFeature.install(xp, cl) }
                        .onFailure { Logger.e("hook", "Compose bottom liquid dock install failed", it) }
                }
                // ★ 2026-12-15 惰性装钩：赞助总开关关着就不装。
                if (HookRegistry.FEATURE_SPONSOR in allowed && SponsorFeature.enabled()) {
                    runCatching { SponsorFeature.install921(xp, cl, ctx) }
                        .onFailure { Logger.e("hook", "sponsor 9.21 install failed", it) }
                }
                // ★ 2026-11-29 目标：过滤推荐内容（类型/关键词/时长/播放/评论/点赞）。
                //   三条链路都接：JSON 面、brpc 转换器、pegasus convert。
                runCatching { HomeFilterFeature.install(xp, cl) }
                    .onFailure { Logger.e("hook", "home filter json install failed", it) }
                runCatching { HomeFeedFilterFeature.install(xp, cl, ctx) }
                    .onFailure { Logger.e("hook", "home feed brpc install failed", it) }
                runCatching { HomeFeedConvertFeature.install(xp, cl, ctx) }
                    .onFailure { Logger.e("hook", "home feed convert install failed", it) }
                // ★ 2026-11-29 目标：动态页按类型/关键词/时长/播放/评论/点赞过滤。
                //   只装 DynFilter（DynamicMoss.dynAll/dynVideo），不放开其它 roam 功能。
                runCatching { com.bilipnp.app.feature.roam.RoamFeature.installDynFilterOnly(xp, cl) }
                    .onFailure { Logger.e("hook", "dyn filter install failed", it) }
                // ★ 2026-12-03：杂项保留项（青少年弹窗 / 长按自由复制）也要在 9.21 entryOnly 装上。
                runCatching { com.bilipnp.app.feature.roam.RoamFeature.installMiscOnly(xp, cl) }
                    .onFailure { Logger.e("hook", "misc install failed", it) }
                // ★ 2027-01-01：沉浸小白条（美化页开关）——所有页面导航条透明 + 内容延伸到导航条后面。
                runCatching { com.bilipnp.app.feature.roam.ImmersiveNavFeature.install(xp, cl) }
                    .onFailure { Logger.e("hook", "immersive_nav install failed", it) }
                // ★ 2026-12-25：默认倍速 / 长按加速倍速。只用 Class.forName + 反射、零 DexKit 依赖，
                //   放在首帧前的主线程装（比后台 deferred 线程早 ~1.5s），避免冷启动直接进播放页时
                //   PlaySpeedManagerImpl 先于钩子构造而漏套默认倍速。feature 内有幂等守卫，deferred 再调安全。
                runCatching { com.bilipnp.app.feature.roam.PlaybackSpeedFeature.install(xp, cl) }
                    .onFailure { Logger.w("lifecycle", "early playback_speed failed: ${it.javaClass.simpleName}") }
                }
                note("entry-first")
                val firstMs = System.currentTimeMillis() - t0

                // ---- 非首帧（后台线程） ----------------------------------------------
                // 直播 / 播放器 / 空间页 / 视频详情 / 搜索界面：只在进入对应页面时才被读到。
                // 真机实测 entry-only 分支原来在主线程花 1473ms，这里把非首帧面移出。
                if (proc == ProcessPolicy.Proc.MAIN) {
                Thread(Runnable {
                    val d0 = System.currentTimeMillis()
                    // ★ 2026-12-21：依赖 DexKit 的 feature 在下面装钩，先等 bridge 就绪
                    //   （只允许后台线程等，最多 8s；超时按未就绪继续装，不阻塞主线程）。
                    // ★ 2026-12-22 启动优化：下列直播/播放器 feature 只用「类名反射 + xp.hook」，
                    //   不依赖 DexKit；原来排在 awaitReady(8000) 之后，白白等 DexKit 预热完（真机
                    //   2–3.5s）才开始装（其中 LiveJson921Feature 自己就要 430–650ms）。现在提前到
                    //   awaitReady 之前，与 DexKit 预热并行，装完这些再等 dexkit ready。
                    if (HookRegistry.FEATURE_ROAM in allowed) {
                                runCatching { timed("P2pUpload921") { com.bilipnp.app.feature.adblock.P2pUpload921.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "player p2p upload 9.21 install failed", it) }
                                runCatching { timed("MiniNext921Feature") { com.bilipnp.app.feature.roam.MiniNext921Feature.install(xp, cl, version) } }
                                    .onFailure { Logger.e("hook", "player mini next 9.21 install failed", it) }
                                runCatching { timed("PlayerChrome921") { com.bilipnp.app.feature.roam.PlayerChrome921.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "player chrome 9.21 install failed", it) }
                                // 2027-01-02：竖屏播放器底部「购物 | 视频同款 立即购买」胶囊（StoryDiversionEntryWidget）移除开关。
                                runCatching { timed("PlayerShopEntry") { com.bilipnp.app.feature.roam.PlayerShopEntryFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "player shop entry install failed", it) }
                                // 直播间：手势（禁滑动/双击）、默认原画、禁止自动小窗。
                                runCatching { com.bilipnp.app.feature.roam.PlayerExperience.installLiveGestures921(xp, cl) }
                                    .onFailure { Logger.e("hook", "live gestures 9.21 install failed", it) }
                                runCatching { timed("LiveRoomQnFeature") { com.bilipnp.app.feature.roam.LiveRoomQnFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live qn 9.21 install failed", it) }
                                runCatching { timed("LiveQn921Feature") { com.bilipnp.app.feature.roam.LiveQn921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live qn 9.21 (ktor) install failed", it) }
                                runCatching { timed("LiveFloatFeature") { com.bilipnp.app.feature.roam.LiveFloatFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live float 9.21 install failed", it) }
                                runCatching { timed("LiveJson921Feature") { com.bilipnp.app.feature.roam.LiveJson921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live json 9.21 install failed", it) }
                                runCatching { timed("LiveWatermark921Feature") { com.bilipnp.app.feature.roam.LiveWatermark921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live watermark 9.21 install failed", it) }
                                runCatching { timed("LiveChrome921") { com.bilipnp.app.feature.roam.LiveChrome921.install(xp, cl, ctx) } }
                                    .onFailure { Logger.e("hook", "live chrome 9.21 install failed", it) }
                                runCatching { timed("LiveOperating921Feature") { com.bilipnp.app.feature.roam.LiveOperating921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live operating 9.21 install failed", it) }
                                runCatching { timed("LiveOuterPanel921Feature") { com.bilipnp.app.feature.roam.LiveOuterPanel921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live outer panel 9.21 install failed", it) }
                                runCatching { timed("KtorLiveQn921Feature") { com.bilipnp.app.feature.roam.KtorLiveQn921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "ktor live qn 9.21 install failed", it) }
                                runCatching { timed("LiveQnField921Feature") { com.bilipnp.app.feature.roam.LiveQnField921Feature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "live qn field 9.21 install failed", it) }
                                runCatching { timed("DynGoodsViewFeature") { com.bilipnp.app.feature.roam.DynGoodsViewFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "dyn goods view install failed", it) }
                                // ★ 2026-12-20：动态页「最常访问」UP 主更新红点（读时归零，开关现查）。
                                runCatching { timed("DynFrequentRedDotFeature") { com.bilipnp.app.feature.roam.DynFrequentRedDotFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "dyn frequent reddot install failed", it) }
                                // ★ 2026-12-20：离线缓存并发上限（覆盖宿主 c_max_concurrent 的读取值）。
                                runCatching { timed("OfflineMaxConcurrentFeature") { com.bilipnp.app.feature.roam.OfflineMaxConcurrentFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "offline max concurrent install failed", it) }
                                // ★ 2026-12-09：视频补帧（IJKPlayerExternalRender.drawFrame 后置帧混合）。
                                //   常装钩、开关在拦截器里现查，所以这里不判 Prefs（装钩期它还没 init）。
                                // ★ 2026-12-21：先装超分、后装补帧 —— 后装者在外层。补帧在外层时它自己
                                //   swap 的中间帧来自「已经过超分的 prev/cur 快照」，中间帧和真帧画质一致；
                                //   反过来（补帧在内层）时中间帧绕过超分，会交替出现清晰度差（闪）。
                                // ★ 2027-01-02：场景闸门的生命周期钩子（直播/竖屏播放器在前台时立刻跳过 sr/memc，
                                //   不再有 1.2 秒缓存窗口 —— 进/出竖屏全屏时画面不再闪一下）。
                                runCatching { timed("LiveSceneGate") { com.bilipnp.app.feature.video.LiveSceneGate.install(xp) } }
                                    .onFailure { Logger.e("hook", "fx gate install failed", it) }
                                // ★ 2026-12-09：视频超分（同一锚点 drawFrame 的后置重采样）。
                                runCatching { timed("FxSrFeature") { com.bilipnp.app.feature.video.FxSrFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "fx sr install failed", it) }
                                runCatching { timed("FxMemcFeature") { com.bilipnp.app.feature.video.FxMemcFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "fx memc install failed", it) }
                                // ★ 2026-12-24：默认倍速 + 长按加速倍速。
                                //   默认倍速钩 PlaySpeedManagerImpl.<init>()（写常驻 StateFlow a）；
                                //   长按加速钩 PlaySpeedManagerImpl.b(F,Continuation)（retainTemporarySpeed）。
                                //   两项都是「开关在菜单、装钩常驻、拦截器现查配置」，装钩期 Prefs 还没 init 也不影响。
                                runCatching { timed("PlaybackSpeedFeature") { com.bilipnp.app.feature.roam.PlaybackSpeedFeature.install(xp, cl) } }
                                    .onFailure { Logger.e("hook", "playback speed install failed", it) }
                    }

                    val dexReady = DexWarmUp.awaitReady(DEX_READY_TIMEOUT_MS)
                    Logger.i("resolve", "entry-only deferred dexkit ready=$dexReady")
                    if (proc == ProcessPolicy.Proc.MAIN) {
                            if (HookRegistry.FEATURE_COMPAT in allowed) {
                                runCatching { CompatFeature.installDecoder921(xp, cl) }
                                    .onFailure { Logger.e("hook", "player decoder 9.21 install failed", it) }
                            }
                                runCatching { timed("SearchChrome921") { com.bilipnp.app.feature.adblock.SearchChrome921.install(xp, cl, ctx) } }
                                    .onFailure { Logger.e("hook", "search chrome install failed", it) }
                    }
                    // ★ 2026-11-30：用户空间页两项（9.21 入口面补装）。
                    runCatching { timed("SpaceJsonFeature") { com.bilipnp.app.feature.roam.SpaceJsonFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "space json install failed", it) }
                    runCatching { timed("SpaceFixFeature") { com.bilipnp.app.feature.roam.SpaceFixFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "space fix install failed", it) }
                    runCatching { timed("SpaceOkRetroHook") { com.bilipnp.app.feature.roam.SpaceOkRetroHook.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "space okretro install failed", it) }
                    // 2026-12-12：音乐播放器探针已移除（不做；备份见
                    // docs/回退/20261212-music-probe/，结论见 docs/2026-12-12_音乐播放器可行性验证.md）。
                    // ★ 2026-11-29 目标：视频详情页剩余项。
                    runCatching { timed("AdblockFeature") { AdblockFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "video adblock install failed", it) }
                    runCatching { timed("PlayerAdBlockFeature") { com.bilipnp.app.feature.adblock.PlayerAdBlockFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "player ad block install failed", it) }
                    runCatching { timed("VipTipFeature") { com.bilipnp.app.feature.adblock.VipTipFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "video vip tip install failed", it) }
                    // ★ 2026-12-04：**不要**在这里再单独调 BangumiAdsFeature / DmFeedbackFeature ——
                    //   `AdblockFeature.install()`（上一行）内部的 site41DmFeedback / site45SearchPurifyPage /
                    //   site46BangumiAds 已经把它们装过了。重复调用会让同一批 ArtMethod 被挂第二次，
                    //   触发 `DUPLICATE hook id=adblock.41/45/46`（真机每次启动 3 条），登记被丢弃。
                    runCatching { timed("CommentCheckFeature") { com.bilipnp.app.feature.roam.CommentCheckFeature.install(xp, cl, ctx) } }
                        .onFailure { Logger.e("hook", "video comment check install failed", it) }
                    runCatching { timed("GifReplyFeature") { com.bilipnp.app.feature.roam.GifReplyFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "video gif reply install failed", it) }
                    runCatching { timed("ImageSaveFeature") { com.bilipnp.app.feature.roam.ImageSaveFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "video image save install failed", it) }
                    runCatching { timed("VideoJsonFeature") { com.bilipnp.app.feature.roam.VideoJsonFeature.install(xp, cl) } }
                        .onFailure { Logger.e("hook", "video json install failed", it) }
                    runCatching { timed("DmPlayerFeature") { com.bilipnp.app.feature.roam.DmPlayerFeature.install(xp, cl, legacyAutoNext = false) } }
                        .onFailure { Logger.e("hook", "video dm player install failed", it) }
                    runCatching { timed("VideoSpaceControls921") { com.bilipnp.app.feature.adblock.VideoSpaceControls921.install(xp, cl, ctx) } }
                        .onFailure { Logger.e("hook", "video and space controls install failed", it) }
                    Logger.i(
                        "hook",
                        "install done: entry-only first=${firstMs}ms " +
                            "deferred=${System.currentTimeMillis() - d0}ms",
                    )
                    // 能力矩阵：后台装完后统计一次（首帧段已在同步段装完）
                    FeatureCapability.log()
                    // ★ 2026-12-14：entry-only 宿主（9.21）**不跑 DexWarmUp**，
                    //   依赖 DexKit 的 critical 锚点必然未命中 —— 那是版本策略，不是故障。
                    //   再弹「核心锚点未命中」只会让用户以为模块坏了（真机反馈过）。
                    notifyCapabilityWarnings(ctx, entryOnly = true)
                }, "bilipnp-deferred").start()
                }
            }
            if (Prefs.bool(Prefs.K_MAINT_DEBUG)) {
                toastRunInfo(ctx, code, name)
            }
            note("entry-only")
            dumpStartup("entry-only")
            writeZygiskStatus(ctx, true, "运行正常")
            return
        }

        // 2026-12-30 审核修复：这里原有一段「非 entryOnly 主路径」的 AB 配置面提前装钩代码，
        //   位于 entryOnly 分支 return 之后，而 V1_SUPPORTED 全部 entryOnly=true ⇒ 永远不可达。
        //   AbConfigFeature.install 已移入 entryOnly 分支的主进程首帧段（见上），此处整段删除。
        //   将来若新增非 entryOnly 宿主，需要另补「warmUp → 后台 awaitReady → registerFeatures」装配链。
    }

    /**
     * 注册业务 Hook。逐 feature × 逐锚点可见，避免聚合计数掩盖缺失（架构评审 A5）。
     */

    // ---- 工具 ----------------------------------------------------------------

    /**
     * 核心锚点缺失时的提示。
     *
     * 不阻断装钩 —— 拦掉整个 feature 的代价比「部分功能失效」更大，
     * 而且用户能自己决定要不要降级宿主。只在主进程弹一次，其余进程只留日志。
     */
    private fun notifyCapabilityWarnings(ctx: Context, entryOnly: Boolean = false) {
        val missing = FeatureCapability.warnings()
        if (missing.isEmpty()) return
        // entry-only：锚点缺失是「9.21 只放了入口层」的必然结果，只记日志不打扰用户。
        if (entryOnly) {
            Logger.i("capability", "entry-only host: critical anchors pending (${missing.joinToString(",")})")
            return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(
                    ctx,
                    "哔哩NP：${missing.joinToString("、")} 核心锚点未命中，相关功能可能失效",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun toastRunInfo(ctx: Context, code: Long, name: String) {
        runCatching {
            val msg = RunInfo.text(
                hostVersionName = name,
                hostVersionCode = code,
                master = Prefs.bool(Prefs.K_MASTER),
                enabled = RunInfo.enabledLabels(
                    adblock = Prefs.bool(Prefs.K_FEAT_ADBLOCK),
                    // 画质只看模块总开关，不再有单独的功能闸。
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
        val pi = ctx.packageManager.getPackageInfo(com.bilipnp.app.zygisk.RuntimeEnv.hostPackage, 0)
        @Suppress("DEPRECATION")
        val code = pi.versionCode.toLong()
        val name = pi.versionName ?: ""
        code to name
    }.getOrDefault(-1L to "")

    /**
     * 崩溃兜底：把未捕获异常写进 `crash.log`（2026-10-29 日志页分成运行日志 / 崩溃日志）。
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
                if (Logger.appendCrash(sb.toString())) {
                    runCatching {
                        java.io.File(dir, "last_java_crash")
                            .writeText("${android.os.Process.myPid()} ${System.currentTimeMillis()}")
                    }
                }
            }
            if (previous != null) previous.uncaughtException(thread, error)
        }
        Logger.i("lifecycle", "crash handler installed dir=${dir.name}")
    }
}
