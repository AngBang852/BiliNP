package com.bilipnp.app.feature.quality

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.TrialVipPolicy
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 画质解锁（源自 bili-hook 语义，独立重写）。
 *
 * 锚点（7.4.0 已逐个核验，见 `docs/阶段记录-2026-10-13.md`）：
 * - `PlayerQualityService.q2(int, String)` / `a(Z, I, I, Z)` —— 在位（classes4.dex 实测）
 * - `j2(int, String)` —— **7.4.0 无**（7.42.0 变体）⇒ 如实登记 MISSED
 * - `quality.j$d`（画质列表回调）/ `quality.p`（列表项）—— 在位
 * - `VipUserInfo` / `VipExtraUserInfo` —— 在位（方法存在性运行期判定）
 * - `tv.danmaku.video.resolver.c` —— **7.4.0 已更名** ⇒ MISSED，不得猜名（§5.1.2）
 *
 * 行为红线（INV-3 / INV-4，比上游 7.4.0 路径**更严**）：
 * 1. VIP 谓词伪造**只发生在画质决策帧内**（q2 切档 / 画质列表渲染 / 请求改写），
 *    帧外一律返回真实值。上游 7.4.0 路径是**全局伪造**（BiliHook.java:217-224
 *    登录即真），那会让宿主里所有 VIP 门控 UI 读到假 true —— 按安全评审 B6 判定为
 *    真实付费墙绕过，本模块不予移植。
 * 2. 只改写**请求参数**（qn / fourk），从不触碰服务端响应与宿主回调 ——
 *    上游 1.4.1 教训（BiliHook.java:740-746 注释）：改回调会让画质状态错乱。
 *    服务端没给所选档位时保持实际画质（INV-4，由"不改响应"构造性成立）。
 * 3. 决策门 [QualityDecisionScope]：登录 **且** 所选档位本身是会员档才生效。
 */
object QualityFeature {

    private const val SVC = "com.bilibili.playerbizcommon.features.quality.PlayerQualityService"
    private const val LIST_CB = "com.bilibili.playerbizcommon.widget.function.quality.j\$d"
    private const val LIST_ITEM = "com.bilibili.playerbizcommon.widget.function.quality.p"
    private const val VIP_USER = "com.bilibili.lib.accountinfo.model.VipUserInfo"
    private const val VIP_EXTRA = "com.bilibili.lib.accountinfo.model.VipExtraUserInfo"
    private const val ACCOUNTS = "com.bilibili.lib.accounts.BiliAccounts"

    // ---- 9.20.0 新画质链路（playerbizcommonv2 / theseus2 / tangram） -----------
    // 9.20 把 View 版 PlayerQualityService 整类删掉，画质面板改成
    // Theseus2 的 Compose 组件 + playerbizcommonv2 的 RecyclerView 组件两套。
    // 下面四个锚点是 dexsql 对 9.20.0 APK 实测出来的继任者（见 docs/适配报告-9.20.0.md §3.5）：
    //   - TheseusPlayerQualityService#k(Loaz2;Z)V = switchQualityByUser（用户点档）
    //   - Lixw1#E(ILjava/lang/String;)V        = PGCPlayerQualityService 点档（混淆名，9.20 限定）
    //   - QualityListWidget#a()V               = onWidgetShow（构建画质列表数据）
    //   - VideoQualityStrategy$1#invoke-DkVobPw = 自动起播画质决策（VIP 过滤 + 上限）
    private const val THESEUS2_QUALITY_SVC =
        "com.bilibili.ship.theseus2.united.page.videoquality.TheseusPlayerQualityService"
    private const val PGC_QUALITY_SVC_920 = "ixw1"
    private const val QUALITY_LIST_WIDGET_920 =
        "com.bilibili.playerbizcommonv2.widget.quality.QualityListWidget"
    private const val SIMPLE_QUALITY_LIST_WIDGET_920 =
        "com.bilibili.playerbizcommonv2.widget.quality.SimpleQualityListWidget"
    private const val VIDEO_QUALITY_STRATEGY_LAMBDA_920 =
        "com.bilibili.player.tangram.playercore.VideoQualityStrategy\$1"

    /** 会员档位下限（对齐上游 PREMIUM_QUALITY_MIN = 112）。 */
    private const val PREMIUM_MIN = 112

    /** 4K 需要显式 fourk=true 的档位阈值（对齐上游 120）。 */
    private const val FOURK_MIN = 120

    private const val LOGIN_TTL_MS = 750L

    /** 批次18：网络类型判定缓存 5s（切 Wi-Fi → 移动网络后最多慢 5s 生效）。 */
    private const val NET_TTL_MS = 5_000L

    private const val F = HookRegistry.FEATURE_QUALITY

    /**
     * 本次会话里用户**在画质面板选过**的档位（0 = 没选/自动）。
     *
     * ★ 2026-10-30 用户：「选择了画质并没有生效」。
     *   旧实现让 site2 的完成回调把它清 0（把 desired 当成一次性标志），
     *   而完成回调与「新请求构造」的先后顺序并不保证 —— 一旦完成回调先跑，
     *   紧接着构造的 playurl 请求就再也拿不到这个值，用户看到的就是「选了没反应」。
     *   现在**不清零**：它一直保留到用户改选别的档（或选「自动」写回 0），
     *   与宿主自己「选过的清晰度在本次会话里持续生效」的行为一致。
     */
    private val desired = AtomicInteger(0)

    /**
     * 上一次「记住选档」的来源，便于日志判读（面板 q2 / 列表项）。
     *
     * ★ 2026-12-04：`setQn` 的手选档改写分支随「解锁会员画质」一起删除后，
     *   本字段暂时**没有读取点**（只在 `remember()` 里写）。保留是因为它是
     *   排查"用户到底在哪个入口选的档"的唯一线索，将来接回诊断时直接可用。
     */
    @Volatile private var desiredSource: String = "none"

    /**
     * 供其他功能读取「用户当前选中的会员档」（0 = 没选）。
     *
     * ★ 2026-10-30：「无限试用会员画质」按 bili-hook 的路线要读这个值
     * （`TrialVipFeature` 的解析器侧），而 desired 本身是私有运行期状态，
     * 所以只开一个只读访问器，不给写入口 —— 写入路径仍然只有面板选档。
     */
    internal fun desiredQuality(): Int = desired.get()

    /** 服务端最近一次实际下发的档位（site 11 探针写入；-1 = 还没观测到）。 */
    internal fun servedQuality(): Int = lastServedQn

    /** 是否观测到真实大会员身份（VIP 谓词写入）。 */
    internal fun realVipState(): Pair<Boolean, Boolean> = realVipObserved to realVipEffective

    /**
     * 用户本次会话**是否手动在面板选过档**（任何档，含低档与「自动」）。
     *
     * ★ 2026-10-30 用户：「选择了画质并没有生效」的第三个面。
     *   批次18 的默认清晰度是「只提升不降低」，但它拿 `userPicked = false` 硬写死 ——
     *   于是用户在面板**手动降档**（比如 1080P→360P）时，下一次请求又被默认档顶回去，
     *   表现就是「我选的没生效」。上游 `getMatchedHalfScreenQuality()` 只在**起播**时用默认档，
     *   用户手选之后就不再介入；这里用这个标志复刻同样的语义。
     */
    @Volatile private var userPickedThisSession: Boolean = false

    private val vipInstalled = AtomicBoolean(false)

    @Volatile private var realVipObserved = false
    @Volatile private var realVipEffective = false

    /** site 11 探针写入的「服务端实际下发档位」（-1 = 还没观测到）。 */
    @Volatile private var lastServedQn: Int = -1

    /**
     * 「抬到某档会被服务端降回」的记录：`请求档 → 实际下发档`。
     *
     * ★★ 2026-11-01 死循环缓冲修复。
     * logcat 实证（BV1rCxe6wEN9）：
     * ```
     * qn rewrite: default 112 -> 127
     * served qn=112 target=127 streams=5 scene=PlayURLMoss -> server downgraded
     * （2 秒后完全重复）
     * ```
     * 每次请求都被抬到 127、服务端每次降回 112 ⇒ 播放器认为「拿到的不是我请求的档」
     * ⇒ 无限重试请求播放地址 ⇒ 主线程与网络线程被打满 ⇒ 表现就是「播一点就一直缓冲」。
     *
     * 记下不可达的档后，[shouldRaiseFor] 不再往那些档硬抬。
     */
    private val unreachable = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    // ---- 登录态（BiliAccounts 反射，750ms TTL，对齐上游） ----------------------

    @Volatile private var accountsCtx: Context? = null
    @Volatile private var accountsGet: Method? = null
    @Volatile private var accountsIsLogin: Method? = null
    @Volatile private var accountsInstance: Any? = null
    @Volatile private var cachedLogin = false
    @Volatile private var cachedAt = 0L

    // ---- 批次18：默认清晰度（网络判定，5s TTL） --------------------------------
    @Volatile private var qnCtx: Context? = null
    @Volatile private var netIsWifi: Boolean? = null
    @Volatile private var netAt = 0L

    /**
     * 是否启用画质功能。
     *
     * ★ 2026-10-30 用户：「删掉不需要总闸」。
     *   原先还要 && Prefs.bool(K_FEAT_QUALITY) —— 但菜单里那一行「画质增强」用户看不出
     *   它是总闸，关掉会让下面四个清晰度选项全部失效，等于埋了个坑。
     *   现在**只看模块总开关**（master），eat.quality 这个键不再参与判定。
     */
    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER)

    fun install(xp: XposedInterface, cl: ClassLoader, appContext: Context) {
        initAccounts(appContext)
        qnCtx = appContext.applicationContext

        val svc = runCatching { Class.forName(SVC, false, cl) }.getOrNull()
        if (svc == null) {
            // ★ 2026-11-24 9.20.0：旧的 View 版画质服务已整包移除（新实现是
            //   `playerbizcommonv2.widget.quality.*` 的 Compose 组件）。
            //   这里不再整体 return —— 请求改写 / VIP 谓词 / 响应观测与它无关，必须继续装，
            //   否则 9.20.0 上「默认档位提升」也会一起失效。
            // ★ 2026-11-25 动态适配：site0（记住用户选档）改挂 9.20 的两条点档链路。
            val pickArmed = installQualityPick920(xp, cl)
            HookRegistry.register(
                F, 0, "quality.pick.920", resolved = pickArmed, armed = pickArmed,
                reason = if (pickArmed) {
                    "9.20 quality pick armed (Theseus2 switchQualityByUser / PGC PlayerQualityService.E)"
                } else {
                    "class absent on this host and no 9.20 pick anchor found"
                },
            )
        }

        if (svc != null) {
        // ---- site 0：q2(int, String) —— 用户选档 --------------------------------
        hookOneArgRemember(xp, cl, svc, site = 0, name = "q2", sig = "$SVC#q2(I)Ljava/lang/String;") {
            "q2 quality switch remembered"
        }

        // ---- site 1：j2(int, String) —— 7.4.0 不存在 ----------------------------
        HookRegistry.register(
            F, 1, "$SVC#j2(I)Ljava/lang/String;", resolved = false, armed = false,
            reason = "j2 absent on 7.4.0 (7.42.0-only variant), verified against classes4.dex",
        )

        // ---- site 2：a(Z, I, I, Z) —— 完成观测，desired 归零 ---------------------
        runCatching {
            val m = svc.getDeclaredMethod(
                "a",
                java.lang.Boolean.TYPE, Integer.TYPE, Integer.TYPE, java.lang.Boolean.TYPE,
            )
            val id = HookRegistry.makeId(F, 2, "$SVC#a(ZII)Z")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    // 只观测完成，不改任何字段（上游 1.4.1 教训）。
                    // ★ 2026-10-30：不再在这里把 desired 清 0 —— 见 [desired] 的说明。
                    Logger.d("quality", "switch completed, desired=${desired.get()} (kept)")
                    r
                }
            HookRegistry.register(F, 2, "$SVC#a(ZII)Z", true, true, "completion observer armed")
        }.onFailure {
            HookRegistry.register(F, 2, "$SVC#a(ZII)Z", false, false, "a(Z,I,I,Z) not found: ${it.javaClass.simpleName}")
        }

        // ---- site 3：画质列表回调 j$d.a(p, Z) —— 记忆菜单选档 + 决策帧 -----------
        runCatching {
            val cb = Class.forName(LIST_CB, false, cl)
            val item = Class.forName(LIST_ITEM, false, cl)
            val m = cb.getDeclaredMethod("a", item, java.lang.Boolean.TYPE)
            val id = HookRegistry.makeId(F, 3, "$LIST_CB#a(p,Z)")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(id)
                .intercept { chain ->
                    // ★ 2026-10-30 用户：「清晰度选择了默认的清晰度，但是进视频页没有自动选择，
                    //   还是手动选择」。根因就在这个回调里：
                    //   它是**渲染**画质列表用的（宿主进播放器就会建一遍列表），里面每一项都会回调一次，
                    //   以前这里调 `remember(...)` ⇒ 一进视频页 `userPickedThisSession` 就变 true、
                    //   `desired` 还被写成列表最后一项的档位 ⇒ 默认清晰度从第一帧起就再也不介入。
                    //   而「用户真的点档」根本不需要这里记：`q2(I,String)` 的调用方全是点击处理器
                    //   （dexsql：`quality.l$c#onClick` / `quality.e#l0` / `quality.n$a#a`），
                    //   site0 已经把它们全接了。⇒ 本回调**只开决策帧，不记任何状态**。
                    //
                    // 菜单渲染期间开帧：这是"解锁高画质选项"的窗口（INV-3 有界伪造）
                    logListItem(chain.getArg(0))
                    VipWindow.withFrame { chain.proceed() }
                }
            HookRegistry.register(F, 3, "$LIST_CB#a(p,Z)", true, true, "quality list callback armed (decision frame)")
        }.onFailure {
            HookRegistry.register(F, 3, "$LIST_CB#a(p,Z)", false, false, "j\$d.a(p,Z) not found: ${it.javaClass.simpleName}")
        }

        }  // end if (svc != null)

        // 账号会员状态由宿主保留；旧版本的默认清晰度和拨档观察不依赖替换会员判定。

        // ---- site 6/7/10：请求改写（qn / fourk / fnval） --------------------------
        rewriteRequests(xp, cl)

        // ---- site 11/12：**响应观测**（不改写）------------------------------------
        // ★ 2026-10-30 用户：「选择了最高画质，但视频最高没有这个画质，是不是应该自动降级？」
        //   上游 BiliRoamingX 没有降级补丁：它只是把 fnval/fourk 拉满让服务端把可用档位全发出来，
        //   真要降级是**服务端**做的（下发时剔除不可用档位）。为了能验证这件事，
        //   这里挂一条只读探针，把「请求的目标档」与「服务端实际下发的 VideoInfo.quality」都写进日志。
        probeServedQuality(xp, cl)

        // ---- site 13：**默认选档决策帧**（本模块的关键缺口，2026-10-30 补） --------
        if (svc != null) {
            armQualityDecision(xp, svc)
        } else {
            // ★ 2026-11-25 9.20：PlayerQualityService.I0(Z)I 已随整类消失。
            //   9.20 的起播画质决策在 `VideoQualityStrategy$1#invoke-DkVobPw(Lfww1;I)I`：
            //   它按 mNeedVip / mNeedLogin 过滤 PlayIndex，再取不超过 maxQuality 的最高档。
            //   hook 这个 lambda = 同时拿到「VIP 过滤」和「默认档上限」两个决策面。
            val armed920 = armQualityDecision920(xp, cl)
            HookRegistry.register(
                F, 13, "quality decision frame 920", resolved = armed920, armed = armed920,
                reason = if (armed920) {
                    "9.20 VideoQualityStrategy auto-quality frame armed (VIP filter + default-qn ceiling)"
                } else {
                    "svc absent and VideoQualityStrategy$1#invoke-DkVobPw not found"
                },
            )
        }

        // ---- site 3（9.20）：画质列表面板帧 --------------------------------------
        // 旧 `quality.j$d#a(p,Z)` 在 9.20 整类消失。9.20 的 UGC 面板是
        // `QualityListWidget`（RecyclerView 版），列表数据在 onWidgetShow（a()V）里构建，
        // 每个条目的 VIP 标识在 adapter#onBindViewHolder 里判定。
        // 两处都开决策帧，保证 mNeedVip 的档位不会被当成不可用而隐藏/上锁。
        if (svc == null) {
            val listArmed = installQualityListFrame920(xp, cl)
            HookRegistry.register(
                F, 3, "quality list frame 920", resolved = listArmed, armed = listArmed,
                reason = if (listArmed) {
                    "9.20 quality list frame armed (widget onWidgetShow + adapter onBindViewHolder)"
                } else {
                    "9.20 quality list widgets not found"
                },
            )
        }

        // ---- site 8：UGC 解码器档位 —— 7.4.0 整包不存在（round 20 定义级扫描） ----------
        HookRegistry.register(
            F, 8, "tv.danmaku.video.resolver.c", resolved = false, armed = false,
            reason = "package NOT DEFINED anywhere in 7.4.0 (round-20 dexdump definition scan over all 7 dexes containing the string, ~47k class defs); bili-hook's own anchor silently no-ops there too",
        )

        Logger.i("quality", HookRegistry.report())
    }

    // ---- 各 site 实现 ---------------------------------------------------------

    private fun hookOneArgRemember(
        xp: XposedInterface,
        cl: ClassLoader,
        svc: Class<*>,
        site: Int,
        name: String,
        sig: String,
        armedReason: () -> String,
    ) {
        val ok = runCatching {
            val m = svc.getDeclaredMethod(name, Integer.TYPE, String::class.java)
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(id)
                .intercept { chain ->
                    val q = (chain.getArg(0) as? Number)?.toInt() ?: 0
                    remember(q, "q2")
                    // 切档决策期间开帧：宿主在 q2 里可能调用 VIP 谓词（INV-3 有界）
                    VipWindow.withFrame { chain.proceed() }
                }
            true
        }.getOrElse {
            Logger.d("quality", "$name not found: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, site, sig,
            resolved = true, armed = ok,
            reason = if (ok) armedReason() else "method $name(I,String) not found on $SVC",
        )
    }

    /**
     * 窗口化 VIP 谓词（INV-3）。
     *
     * ★ 2026-12-04 审计结论（**不是漏接线**）：
     *
     * `install()` 里**有意不调用**本函数。用户 2026-12-02 决定删除「解锁会员画质」三项
     * （`docs/2026-12-02_移除会员画质与播放器净化.md`：解锁会员画质 / 解析器 Cookie /
     * 去除免费试看提示），本模块不再改写任何会员身份判定，所以 `vipInstalled` 恒为 false，
     * 六处 `VipWindow.withFrame` 只做「帧内标记」、不产生任何伪造效果 —— 这是设计结果。
     *
     * 保留本函数与 `VipWindow` 的理由：
     * 1. 决策帧的有界语义（INV-3）仍是画质/字幕等功能的回归基线；
     * 2. 若将来恢复该功能，只需在 `install()` 里补两行调用。
     *
     * ⚠️ 真要重新启用时的正确做法：对 [VIP_USER] / [VIP_EXTRA] 各调一次本函数（site 4/5），
     * 并把 `vipInstalled` 纳入 `HookRegistry` 报告 —— 否则报告会显示「画质已装好」而谓词是空的。
     */
    private fun installVipPredicate(xp: XposedInterface, cl: ClassLoader, cls: String, site: Int, sig: String) {
        val ok = runCatching {
            val c = Class.forName(cls, false, cl)
            val m = c.getDeclaredMethod("isEffectiveVip")
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(id)
                .intercept { chain ->
                    val real = chain.proceed()
                    // ★ 窗口外一律真实值。帧内且已登录才允许 true（INV-3）。
                    if (VipWindow.isActive() && enabled() && isLoggedIn()) {
                        realVipObserved = true
                        realVipEffective = real == true
                        true
                    } else {
                        real
                    }
                }
            vipInstalled.set(true)
            true
        }.getOrElse {
            Logger.d("quality", "$cls.isEffectiveVip not found: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, site, sig,
            resolved = true, armed = ok,
            reason = if (ok) "window-limited VIP predicate armed" else "isEffectiveVip() not found on $cls",
        )
    }

    private fun rewriteRequests(xp: XposedInterface, cl: ClassLoader) {
        val reqClasses = listOf(
            "com.bapis.bilibili.app.playurl.v1.PlayViewReq",
            "com.bapis.bilibili.app.playurl.v1.PlayViewReq\$Builder",
            "com.bapis.bilibili.app.playurl.v1.PlayURLReq",
            "com.bapis.bilibili.app.playurl.v1.PlayURLReq\$Builder",
            "com.bapis.bilibili.pgc.gateway.player.v1.PlayViewReq",
            "com.bapis.bilibili.pgc.gateway.player.v1.PlayViewReq\$Builder",
            "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq",
            "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq\$Builder",
            // ★ 2026-10-30：上游 `VideoQualityPatch.unlockLimit(PlayViewUniteReq)` 走新版合一播放器
            //   （`getVod().setFnval/setFourk`）。把这两个类也纳入候选：类不在就跳过（不影响其它面）。
            "com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReq",
            "com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReq\$Builder",
            "com.bapis.bilibili.playershared.VideoVod",
            "com.bapis.bilibili.playershared.VideoVod\$Builder",
        )
        var qnArmed = 0
        var fourkArmed = 0
        var fnvalArmed = 0
        var classFound = 0
        for (name in reqClasses) {
            val c = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
            classFound++
            for (m in c.declaredMethods) {
                val pts = m.parameterTypes
                when {
                    m.name == "setQn" && pts.size == 1 -> {
                        val isLong = pts[0] == java.lang.Long.TYPE || pts[0] == java.lang.Long::class.java
                        val hooked = runCatching {
                            val id = HookRegistry.makeId(F, 6, "$name#setQn")
                            xp.hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId(id)
                                .intercept { chain ->
                                    // ★★ 2026-12-04：**删除「面板手选会员档 → 直接改写请求」整条分支**。
                                    //
                                    //   那是「解锁会员画质」的残留：非大会员在面板选 4K/8K 时，
                                    //   模块会把 qn 抬到会员档再发出去（服务端虽然会降级，但请求侧
                                    //   已经在冒充会员档位了）。用户 2026-12-02 已决定删除该项，
                                    //   见 `docs/2026-12-02_移除会员画质与播放器净化.md`。
                                    //
                                    //   现在请求档位完全交给宿主：大会员手选 4K，宿主自己就会请求 4K；
                                    //   非大会员手选 4K，宿主自己降级或提示 —— 模块不介入。
                                    //
                                    //   默认清晰度（起播自动提升）**保留**，这是 2026-12-02 明确留下的。
                                    val current = (chain.args.getOrNull(0) as? Number)?.toInt()
                                    val target = DefaultQnPolicy.defaultShouldApply(
                                        switchEnabled = enabled(),
                                        userPicked = userPickedThisSession,
                                        target = defaultQnTarget(),
                                    )
                                    if (current != null && DefaultQnPolicy.shouldRaise(current, target, userPicked = false)) {
                                        // ★ 2026-11-01：跳过已知够不到的档（否则会死循环请求）
                                        val realTarget = reachableTarget(target!!)
                                        if (realTarget <= current) {
                                            chain.proceed()
                                        } else {
                                            Logger.i("quality", "qn rewrite: default $current -> $realTarget on $name")
                                            chain.proceed(arrayOf(boxQn(realTarget, isLong)))
                                        }
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            true
                        }.getOrElse { false }
                        if (hooked) qnArmed++
                    }
                    m.name == "setFourk" && pts.size == 1 && pts[0] == java.lang.Boolean.TYPE -> {
                        val hooked = runCatching {
                            val id = HookRegistry.makeId(F, 7, "$name#setFourk")
                            xp.hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId(id)
                                .intercept { chain ->
                                    if (desired.get() >= FOURK_MIN && enabled() && isLoggedIn()) {
                                        VipWindow.withFrame { chain.proceed(arrayOf(true)) }
                                    } else {
                                        // ★ 2026-10-30：默认清晰度选到 4K 及以上时也要 fourk=true，
                                        //   否则服务端根本不下发 4K 档（上游 unlockLimit 同样无条件 setFourk(true)）。
                                        //   用户已在面板手选过档时同样不介入（见 userPickedThisSession）。
                                        val target = DefaultQnPolicy.defaultShouldApply(
                                            switchEnabled = enabled(),
                                            userPicked = userPickedThisSession,
                                            target = defaultQnTarget(),
                                        )
                                        if (DefaultQnPolicy.needsFourk(target)) {
                                            chain.proceed(arrayOf(true))
                                        } else {
                                            chain.proceed()
                                        }
                                    }
                                }
                            true
                        }.getOrElse { false }
                        if (hooked) fourkArmed++
                    }
                    // ★ 2026-10-30 用户「选项数量不全」的**功能侧**配套：
                    //   8K(127)/杜比(126)/HDR(125)/4K(120) 只改 qn 拿不到 —— 请求的 fnval
                    //   必须带对应位（上游 `Constants.MAX_FNVAL` 全拉满 + fourk=true）。
                    //   这里把 fnval 按目标档位 OR 上去（幂等，已有位不丢）。
                    m.name == "setFnval" && pts.size == 1 && (pts[0] == Integer.TYPE || pts[0] == java.lang.Long.TYPE) -> {
                        val isLong = pts[0] == java.lang.Long.TYPE
                        val hooked = runCatching {
                            val id = HookRegistry.makeId(F, 10, "$name#setFnval")
                            xp.hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId(id)
                                .intercept { chain ->
                                    // 目标档：面板手选优先（≥112 时 desired 有值），否则用默认档。
                                    // ★ 用户手选过档后 fnval 也只听手选的那个档，不再被默认档顶。
                                    val target = when {
                                        desired.get() > 0 -> desired.get()
                                        else -> DefaultQnPolicy.defaultShouldApply(
                                            switchEnabled = enabled(),
                                            userPicked = userPickedThisSession,
                                            target = defaultQnTarget(),
                                        )
                                    }
                                    val cur = (chain.args.getOrNull(0) as? Number)?.toInt() ?: 0
                                    // ★★ 2026-11-01 死循环缓冲修复（第二处）：`fnval` 也要收敛到可达档。
                                    //   logcat 实证：`fnval rewrite: 464 -> 4048 (target=127)` 每次都执行，
                                    //   而服务端永远只给 112 ⇒ 播放器反复重请求。
                                    //   target 已知够不到时，退到真实上限再算 fnval。
                                    val effTarget = target?.let { reachableTarget(it) }
                                    val merged = DefaultQnPolicy.fnvalFor(cur, effTarget)
                                    if (merged != cur) {
                                        Logger.i("quality", "fnval rewrite: $cur -> $merged (target=$effTarget) on $name")
                                        chain.proceed(arrayOf(boxQn(merged, isLong)))
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            true
                        }.getOrElse { false }
                        if (hooked) fnvalArmed++
                    }
                }
            }
        }
        HookRegistry.register(
            F, 6, "playurl.request.setQn",
            resolved = classFound > 0, armed = qnArmed > 0,
            reason = "qn rewrite armed on $qnArmed setter(s) across $classFound request class(es)",
        )
        HookRegistry.register(
            F, 7, "playurl.request.setFourk",
            resolved = classFound > 0, armed = fourkArmed > 0,
            reason = "fourk rewrite armed on $fourkArmed setter(s) across $classFound request class(es)",
        )
        // site 10：fnval 拉满（8K / 杜比视界 / HDR 真彩 需要对应位，见 DefaultQnPolicy.needsFnval）
        HookRegistry.register(
            F, 10, "playurl.request.setFnval",
            resolved = classFound > 0, armed = fnvalArmed > 0,
            reason = if (fnvalArmed > 0) {
                "fnval bits raised to ${DefaultQnPolicy.MAX_FNVAL} when target >= ${DefaultQnPolicy.FNVAL_MIN}"
            } else {
                "setFnval not found on $classFound request class(es)"
            },
        )

        // ---- site 9：默认清晰度（批次18；复用上面的 setQn 钩，不重复挂方法） -------------
        val qnConfigured = DefaultQnPolicy.isConfigured(
            Prefs.string(Prefs.K_ROAM_QN_HALF),
            Prefs.string(Prefs.K_ROAM_QN_FULL_WIFI),
            Prefs.string(Prefs.K_ROAM_QN_FULL_MOBILE),
            Prefs.string(Prefs.K_ROAM_QN_MINI),
        )
        HookRegistry.register(
            F, 9, "playurl.request.defaultQn",
            resolved = classFound > 0,
            armed = qnArmed > 0 && qnConfigured,
            reason = if (!qnConfigured) {
                "三项默认清晰度全为「关闭」（未提升任何请求）"
            } else {
                "raise-only qn rewrite on $qnArmed setter(s); 半屏/全屏在请求层不可分（见 DefaultQnPolicy.versionNote）"
            },
        )
        Logger.i(
            "quality",
            // ★ 2026-10-30 修：原来写成 `"…9=" + if (c) "ARMED" else "MISSED" + " [site9…]"`，
            //   而 `+` 的结合让后缀只挂在 else 分支上 —— cond 为真时后缀整段丢失，
            //   日志永远是「9=ARMED」不带 configured 明细，真机无法判断到底配没配。
            //   现在把条件整体括起来，两个分支都带后缀。
            "default_qn batch18: 9=" +
                (if (qnArmed > 0 && qnConfigured) "ARMED" else "MISSED") +
                "  [site9 setQn raise-only, armed=$qnArmed configured=$qnConfigured " +
                "fnval=$fnvalArmed fourk=$fourkArmed " +
                "half=${Prefs.string(Prefs.K_ROAM_QN_HALF)} " +
                "wifi=${Prefs.string(Prefs.K_ROAM_QN_FULL_WIFI)} " +
                "mobile=${Prefs.string(Prefs.K_ROAM_QN_FULL_MOBILE)} " +
                "mini=${Prefs.string(Prefs.K_ROAM_QN_MINI)}]",
        )
    }

    /**
     * site 13：**默认选档决策** —— 用户 2026-10-30「没有自动选择视频画质」的真正根因。
     *
     * ## 事故（两轮日志实证）
     *
     * 第一轮：`qn rewrite: default 64 -> 127` + `served qn=125`，但面板停在 **80**。
     * ⇒ 请求提上去了，播放器自己没选。
     *
     * 第二轮（加了这个钩子之后）：面板变成 **116（1080P 60帧）**，而服务端下发的是 **125**。
     * ⇒ 钩子生效了（不再停在 80），但**选错档**：`I0` 返回 116 而不是 125。
     *
     * ## `I0(Z)I` 到底怎么选（smali 132 行，dexsql 实证）
     *
     * ```
     * cur = L0()?.o()                        // 当前档
     * if (this.w) return cur                 // 用户锁定档位
     * if (cur.a == "downloaded") return cur
     * expected = this.h > 0 ? this.h : k.f() // k.f() 读宿主偏好 pref_player_mediaSource_quality_wifi_key
     * vip = BiliAccountInfo.isEffectiveVip()
     * for (pi in mediaResource.b.a) {        // VodIndex.a = 全部档位
     *     diff = E1(pi.b, expected)          // ← 只认 |pi.b - expected| <= 1
     *     if (pi.u /*needLogin*/ && !login) continue
     *     if (pi.t /*needVip*/ && !vip && !g1()) continue
     *     best = pi.b                         // 最后一个「接近 expected」的可用档
     *     if (diff > 0) break
     * }
     * ```
     *
     * **关键**：`E1`（→ `F1`）要求档位与 `expected` 相差 ≤ 1，而 `expected` 是**宿主自己的偏好**
     * （`this.h`，由 `R1`/`Y0` 写入；没有时回落到 `k.f()` 读 `pref_player_mediaSource_quality_wifi_key`）。
     * 用户从没在宿主面板里选过 → `expected` 是个低档 → 遍历时**高会员档全被 `diff > 0` 提前 break 掉**，
     * 所以拿到 116 而不是 125。
     *
     * ## 做法：**直接改返回值**
     *
     * 与其和宿主的偏好掰扯，不如在 `I0` 返回后按「目标档是否在服务端实际下发的档位里」直接纠正：
     * - 目标档（默认清晰度）在 `VodIndex.a` 里存在 → 返回目标档；
     * - 不存在 → 返回「不超过目标的最高可用档」（这就是用户要的**自动降级**）。
     *
     * 仍然只在「配了会员默认档 && 本次会话没手选过」时介入；`VipWindow` 保留（让 `pi.t` 那一关也过）。
     */
    private fun armQualityDecision(xp: XposedInterface, svc: Class<*>) {
        val method = runCatching {
            svc.getDeclaredMethod("I0", java.lang.Boolean.TYPE)
        }.getOrNull()
        if (method == null) {
            HookRegistry.register(
                F, 13, "$SVC#I0(Z)I", resolved = false, armed = false,
                reason = "I0(Z)I not found (expected-quality decision entry)",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 13, "$SVC#I0(Z)I"))
                .intercept { chain ->
                    val target = DefaultQnPolicy.defaultShouldApply(
                        switchEnabled = enabled(),
                        userPicked = userPickedThisSession,
                        target = defaultQnTarget(),
                    )
                    if (target == null || target < PREMIUM_MIN) {
                        chain.proceed()
                    } else {
                        // 帧内让 isEffectiveVip() 返回 true，会员档才不会被 pi.t 那一关跳过
                        val original = VipWindow.withFrame { chain.proceed() } as? Int ?: 0
                        val picked = pickBestAvailable(chain.thisObject, target, original)
                        if (picked != original) {
                            Logger.i("quality", "expected quality: original=$original -> $picked (target=$target)")
                        }
                        picked
                    }
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 13, "$SVC#I0(Z)I", resolved = true, armed = armed,
            reason = if (armed) {
                "expected-quality result corrected to the configured default " +
                    "(or the highest available tier not above it) when a premium default is set"
            } else {
                "hook() rejected by framework"
            },
        )
    }

    // ---- 9.20 新画质链路 -------------------------------------------------------

    /**
     * 9.20 的「记住用户选档」两条链路。
     *
     * - UGC/Theseus2：`TheseusPlayerQualityService#k(Loaz2;Z)V` 就是
     *   `switchQualityByUser(item, boolean)`（内嵌类名直接叫 switchQualityByUser$1）。
     *   档位从 item 反查：`qi52.c(Loaz2;)Lo8j` → `Lo8j.a:I`。
     * - PGC：`Lixw1#E(ILjava/lang/String;)V` 是 PGCPlayerQualityService 的点档入口
     *   （smali 里日志 tag 写死 "PGCPlayerQualityService"，被 zxw1/wxw1/qxw1 的 onClick 调用）。
     */
    private fun installQualityPick920(xp: XposedInterface, cl: ClassLoader): Boolean {
        var armed = 0

        runCatching {
            val svc = Class.forName(THESEUS2_QUALITY_SVC, false, cl)
            val m = svc.declaredMethods.firstOrNull {
                it.name == "k" && it.parameterCount == 2 &&
                    it.parameterTypes[1] == java.lang.Boolean.TYPE && it.returnType == Void.TYPE
            } ?: return@runCatching
            val itemCls = m.parameterTypes[0]
            val qnReader = runCatching { Class.forName("Lqi52;", false, cl) }.getOrNull()
                ?.declaredMethods?.firstOrNull {
                    it.name == "c" && it.parameterCount == 1 && it.parameterTypes[0] == itemCls
                }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 0, "$THESEUS2_QUALITY_SVC#k(item,Z)"))
                .intercept { chain ->
                    val qn = runCatching {
                        val info = qnReader?.invoke(null, chain.getArg(0)) ?: return@runCatching 0
                        info.javaClass.getField("a").getInt(info)
                    }.getOrDefault(0)
                    if (qn > 0) remember(qn, "theseus2")
                    chain.proceed()
                }
            armed++
        }.onFailure { Logger.d("quality", "theseus2 pick not found: ${it.javaClass.simpleName}") }

        runCatching {
            val c = Class.forName(PGC_QUALITY_SVC_920, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == "E" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == Integer.TYPE && it.parameterTypes[1] == String::class.java
            } ?: return@runCatching
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 0, "$PGC_QUALITY_SVC_920#E(I,String)"))
                .intercept { chain ->
                    val qn = (chain.getArg(0) as? Number)?.toInt() ?: 0
                    if (qn > 0) remember(qn, "pgc-920")
                    chain.proceed()
                }
            armed++
        }.onFailure { Logger.d("quality", "pgc pick not found: ${it.javaClass.simpleName}") }

        return armed > 0
    }

    /**
     * 9.20 画质列表面板帧。
     *
     * `QualityListWidget#a()V` 是 onWidgetShow：构建 adapter 并把 `mVodList` 灌进去；
     * `adapter#onBindViewHolder` 每绑一个条目读一次 `isEffectiveVip`（决定会员标识/锁）。
     * 两处都开 [VipWindow] 帧，保证会员档在面板里显示为可用。
     */
    private fun installQualityListFrame920(xp: XposedInterface, cl: ClassLoader): Boolean {
        var armed = 0
        for (name in listOf(QUALITY_LIST_WIDGET_920, SIMPLE_QUALITY_LIST_WIDGET_920)) {
            runCatching {
                val c = Class.forName(name, false, cl)
                val m = c.getDeclaredMethod("a")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 3, "$name#a()V"))
                    .intercept { chain -> VipWindow.withFrame { chain.proceed() } }
                armed++
            }.onFailure { Logger.d("quality", "$name#a() not found: ${it.javaClass.simpleName}") }
        }
        runCatching {
            val widget = Class.forName(QUALITY_LIST_WIDGET_920, false, cl)
            val adapter = widget.declaredFields.map { it.type }.firstOrNull { t ->
                t.declaredMethods.any { it.name == "n0" && it.parameterCount == 4 }
            } ?: return@runCatching
            val vh = Class.forName("androidx.recyclerview.widget.RecyclerView\$ViewHolder", false, cl)
            val m = adapter.getDeclaredMethod("onBindViewHolder", vh, Integer.TYPE)
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 3, "${adapter.name}#onBindViewHolder"))
                .intercept { chain -> VipWindow.withFrame { chain.proceed() } }
            armed++
        }.onFailure { Logger.d("quality", "quality adapter not found: ${it.javaClass.simpleName}") }
        return armed > 0
    }

    /**
     * 9.20 起播画质决策：`VideoQualityStrategy$1#invoke-DkVobPw(Lfww1;I)I`。
     *
     * lambda 内部按 `PlayIndex.mNeedVip / mNeedLogin` 过滤，再取不超过 maxQuality 的最高档。
     * - 帧内跑 ⇒ 会员档不会被过滤掉；
     * - 出了结果后按「默认清晰度」上限收敛 ⇒ 复刻原 site13 的 expected-quality 语义。
     */
    private fun armQualityDecision920(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(VIDEO_QUALITY_STRATEGY_LAMBDA_920, false, cl)
        val m = c.declaredMethods.firstOrNull {
            it.name.startsWith("invoke-DkVobPw") && it.parameterCount == 2 && it.returnType == Integer.TYPE
        } ?: return@runCatching false
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, 13, "$VIDEO_QUALITY_STRATEGY_LAMBDA_920#invoke"))
            .intercept { chain ->
                val media = chain.getArg(0)
                val original = VipWindow.withFrame { chain.proceed() } as? Int ?: 0
                val target = DefaultQnPolicy.defaultShouldApply(
                    switchEnabled = enabled(),
                    userPicked = userPickedThisSession,
                    target = defaultQnTarget(),
                )
                if (target == null || target < PREMIUM_MIN) {
                    original
                } else {
                    val picked = pickBestFromMedia(media, target, original)
                    if (picked != original) {
                        Logger.i("quality", "auto quality: original=$original -> $picked (target=$target)")
                    }
                    picked
                }
            }
        true
    }.getOrElse {
        Logger.d("quality", "VideoQualityStrategy lambda not found: ${it.javaClass.simpleName}")
        false
    }

    /**
     * 从 9.20 的 `fww1.c`（MediaResource）里挑最合适的档。
     *
     * `MediaResource.mVodIndex.mVodList` 是全部 `PlayIndex`，档位字段 `mQuality:I`。
     * 目标档存在就用目标档；否则取「不超过目标的最高档」。反射失败返回原值。
     */
    private fun pickBestFromMedia(media: Any?, target: Int, original: Int): Int {
        if (media == null) return original
        val list = runCatching {
            val mr = media.javaClass.getField("c").get(media) ?: return original
            val vod = mr.javaClass.getField("mVodIndex").get(mr) ?: return original
            vod.javaClass.getField("mVodList").get(vod) as? List<*> ?: return original
        }.getOrElse { return original }
        var best = 0
        for (item in list) {
            if (item == null) continue
            val qn = runCatching { item.javaClass.getField("mQuality").getInt(item) }.getOrNull() ?: continue
            if (qn <= 0 || qn > target) continue
            if (qn == target) return target
            if (qn > best) best = qn
        }
        return if (best > 0) best else original
    }

    /**
     * 从 `service.L0().b.a`（`VodIndex.a` = 全部 `PlayIndex`）里挑最合适的档。
     *
     * - 目标档存在 ⇒ 直接用它；
     * - 否则取「不超过目标的最高档」—— 这就是「选了 8K 但视频最高 HDR」时的自动降级。
     *
     * 全程反射；任何一步失败都返回 [original]（绝不把播放搞坏）。
     */
    private fun pickBestAvailable(service: Any?, target: Int, original: Int): Int {
        if (service == null) return original
        val list = runCatching {
            val media = service.javaClass.getDeclaredMethod("L0").apply { isAccessible = true }
                .invoke(service) ?: return original
            val vod = media.javaClass.getField("b").get(media) ?: return original
            vod.javaClass.getField("a").get(vod) as? List<*> ?: return original
        }.getOrElse { return original }

        var bestBelow = 0
        var found = false
        for (item in list) {
            if (item == null) continue
            val qn = runCatching { item.javaClass.getField("b").getInt(item) }.getOrNull() ?: continue
            if (qn <= 0) continue
            if (qn == target) return target
            if (qn < target && qn > bestBelow) bestBelow = qn
        }
        found = bestBelow > 0
        return if (found) bestBelow else original
    }

    // ---- 辅助 -----------------------------------------------------------------

    /**
     * 只读探针：playurl 响应回来后把「目标档 / 服务端实际档 / 流条数」记一行。
     *
     * 用途（用户 2026-10-30 的两问）：
     * - 「选了画质没生效」→ 日志里能看到 `target=` 与 `served=` 是否一致；
     * - 「选了没有的档位会不会降级」→ `served` 就是服务端实际给的档位，
     *   与目标不同即代表**服务端回退**（上游同样不做本地降级）。
     *
     * 只读，一个字段都不改；任何异常都吞掉（探针绝不能影响播放）。
     */
    private fun probeServedQuality(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        var resolved = 0
        val scenes = listOf(
            Triple(TrialVipPolicy.UGC_MOSS, TrialVipPolicy.UGC_REQ, TrialVipPolicy.METHOD_PLAY),
            Triple(TrialVipPolicy.PGC_MOSS, TrialVipPolicy.PGC_REQ, TrialVipPolicy.METHOD_PLAY),
        )
        scenes.forEachIndexed { index: Int, scene: Triple<String, String, String> ->
            val mossName = scene.first
            val reqName = scene.second
            val methodName = scene.third
            val moss = runCatching { Class.forName(mossName, false, cl) }.getOrNull()
            val req = runCatching { Class.forName(reqName, false, cl) }.getOrNull()
            if (moss == null || req == null) return@forEachIndexed
            resolved++
            // ★ 2026-11-25：9.20 把同步版 `playView(Req)Reply` 改名为
            //   `executePlayView(Req)Reply`，旧的 `playView` 只剩 (Req,Handler)V 异步重载。
            //   与 SponsorFeature site0 同源问题；这里按顺序尝试三个候选。
            val candidates = if (methodName == TrialVipPolicy.METHOD_PLAY) {
                listOf(methodName, "executePlayView", "executePlayViewComic")
            } else {
                listOf(methodName)
            }
            val m = candidates.firstNotNullOfOrNull { name ->
                moss.declaredMethods.firstOrNull {
                    it.name == name && it.parameterCount == 1 &&
                        it.parameterTypes[0] == req && it.returnType != Void.TYPE
                }
            } ?: return@forEachIndexed
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 11 + index, "$mossName#probe"))
                    .intercept { chain ->
                        val reply = chain.proceed()
                        runCatching { logServedQuality(reply, mossName.substringAfterLast('.')) }
                        reply
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }

        // ★ 2026-11-25：9.20 的 Theseus2 播放器走 playerunite 协议，
        //   `PlayerMoss#executePlayViewUnite(PlayViewUniteReq)PlayViewUniteReply` 才是
        //   实际回包点。回复里 quality 在 `FragmentVideo.videos[0].vodInfo.quality`。
        runCatching {
            val moss = Class.forName("com.bapis.bilibili.app.playerunite.v1.PlayerMoss", false, cl)
            val req = Class.forName("com.bapis.bilibili.app.playerunite.v1.PlayViewUniteReq", false, cl)
            val m = moss.declaredMethods.firstOrNull {
                it.name == "executePlayViewUnite" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == req && it.returnType != Void.TYPE
            } ?: return@runCatching
            resolved++
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 11, "playerunite#executePlayViewUnite"))
                .intercept { chain ->
                    val reply = chain.proceed()
                    runCatching { logServedQualityUnite(reply, "playerunite") }
                    reply
                }
            armed++
        }.onFailure { Logger.d("quality", "playerunite probe not found: ${it.javaClass.simpleName}") }

        HookRegistry.register(
            F, 11, "playurl.response.probe",
            resolved = resolved > 0, armed = armed > 0,
            reason = "read-only served-quality log on $armed playurl/playerunite return(s)",
        )
    }

    /** 9.20 playerunite 回包：`FragmentVideo.videos[0].vodInfo` 里读 quality / streamList。 */
    private fun logServedQualityUnite(reply: Any?, scene: String) {
        if (reply == null) return
        val vodInfo = runCatching {
            val fv = reply.javaClass.getMethod("getFragmentVideo").invoke(reply) ?: return
            val videos = runCatching { fv.javaClass.getMethod("getVideosList").invoke(fv) as? List<*> }
                .getOrNull()
            val first = videos?.firstOrNull() ?: return
            first.javaClass.getMethod("getVodInfo").invoke(first)
        }.getOrNull() ?: return
        val served = runCatching {
            (vodInfo.javaClass.getMethod("getQuality").invoke(vodInfo) as? Number)?.toInt()
        }.getOrNull() ?: return
        val list = runCatching {
            vodInfo.javaClass.getMethod("getStreamListList").invoke(vodInfo) as? List<*>
        }.getOrNull()
        logServedQualityValues(served, list?.size ?: 0, scene)
    }

    /** 读 `reply.videoInfo.quality` 与流条数，记一行（只读）。 */
    private fun logServedQuality(reply: Any?, scene: String) {
        if (reply == null) return
        val vi = runCatching { reply.javaClass.getMethod("getVideoInfo").invoke(reply) }.getOrNull() ?: return
        val served = runCatching {
            (vi.javaClass.getMethod("getQuality").invoke(vi) as? Number)?.toInt()
        }.getOrNull() ?: return
        val list = runCatching {
            vi.javaClass.getMethod("getStreamListList").invoke(vi) as? List<*>
        }.getOrNull()
        logServedQualityValues(served, list?.size ?: 0, scene)
    }

    /** 服务端实际档 / 目标档 / 流条数 —— 三条 playurl 路径共用的记录与降档判定。 */
    private fun logServedQualityValues(served: Int, streamCount: Int, scene: String) {
        val target = when {
            desired.get() > 0 -> desired.get()
            else -> DefaultQnPolicy.defaultShouldApply(
                switchEnabled = enabled(),
                userPicked = userPickedThisSession,
                target = defaultQnTarget(),
            ) ?: 0
        }
        lastServedQn = served
        // ★★ 2026-11-01 死循环缓冲修复（用户：「视频一直正在缓冲、没有数据流量」）：
        //   logcat 实证 —— 每次请求都被抬到 127，服务端每次都降回 112：
        //     `qn rewrite: default 112 -> 127` / `served qn=112 target=127 -> server downgraded`
        //   播放器拿到 112 后发现「不是我要的 127」→ 立刻重新请求 → 又被抬到 127 → 死循环。
        //   ⇒ 一旦观察到「抬到 target 却被降回 served」，就把该 target 记为**不可达**，
        //     下次不再往那个档硬抬（仍然允许在可达范围内提升）。
        if (target > 0 && served > 0 && served < target) {
            unreachable[target] = served
            if (unreachable.size > 8) unreachable.keys.firstOrNull()?.let { unreachable.remove(it) }
            Logger.i("quality", "target $target unreachable, real max=$served (stop raising)")
        }

        // 2026-12-04：原「把真实 VIP 身份同步给无限试用会员画质」的调用随
        // TrialVipFeature 一起删除（该功能 2026-12-02 已下线）。
        Logger.i(
            "quality",
            "served qn=$served target=$target streams=$streamCount scene=$scene" +
                (if (target > 0 && served != target) " -> server downgraded" else ""),
        )
    }

    private fun boxQn(q: Int, isLong: Boolean): Any =
        if (isLong) java.lang.Long.valueOf(q.toLong()) else Integer.valueOf(q)

    /**
     * 把「想抬到的档」收敛成「实际够得到的档」。
     *
     * 若服务端已明确表示某档够不到（[unreachable] 里有记录），就返回那个真实上限；
     * 否则原样返回。这样既保留「能提升就提升」，又不会陷入「请求 127 → 降回 112 → 再请求」的死循环。
     */
    private fun reachableTarget(target: Int): Int = unreachable[target] ?: target

    /** 批次18：当前生效的默认清晰度目标；null = 不介入。 */
    private fun defaultQnTarget(): Int? = DefaultQnPolicy.resolve(        Prefs.string(Prefs.K_ROAM_QN_HALF),
        Prefs.string(Prefs.K_ROAM_QN_FULL_WIFI),
        Prefs.string(Prefs.K_ROAM_QN_FULL_MOBILE),
        currentIsWifi(),
        Prefs.string(Prefs.K_ROAM_QN_MINI),
    )

    /**
     * 批次18：当前是否 Wi-Fi。取不到（无权限 / 无活动网络）时返回 null，
     * 由 [DefaultQnPolicy.resolve] 按「移动网络」处理 —— 与上游
     * `KtUtils.isWifiConnected()` 失败即 false 的行为一致。
     */
    private fun currentIsWifi(): Boolean? {
        val ctx = qnCtx ?: return null
        val now = SystemClock.elapsedRealtime()
        if (netAt != 0L && now - netAt in 0 until NET_TTL_MS) return netIsWifi
        val v = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            val n = cm.activeNetwork ?: return@runCatching null
            val caps = cm.getNetworkCapabilities(n) ?: return@runCatching null
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }.getOrNull()
        netIsWifi = v
        netAt = now
        return v
    }

    private fun remember(q: Int, source: String) {
        desiredSource = source
        // 面板点档 = 用户自己决定了，此后默认清晰度不再顶回去（见 [userPickedThisSession]）。
        userPickedThisSession = true
        val v = TrialVipPolicy.rememberValue(q)
        desired.set(v)
        runCatching { Prefs.putLocal(Prefs.K_ROAM_TRIAL_VIP_DESIRED, v) }
        Logger.i("quality", "remember q=$q src=$source -> desired=$v")
    }

    /**
     * 读列表项 `p` 的档位（7.4.0 实测口径）。
     *
     * `p.b()` 返回 `PlayIndex`；真正被 `j$d.a(p,Z)` 用的是 **`PlayIndex.b:I`**
     * （dexsql 实证，见 site3 的注释）。老代码读的 `mQuality` 是 8.x 的字段名，7.4.0 不存在。
     */
    private fun readQualityOfItem(itemObj: Any?): Int {
        if (itemObj == null) return 0
        val playIndex = runCatching { itemObj.javaClass.getMethod("b").invoke(itemObj) }.getOrNull()
        if (playIndex == null) {
            // 退路：有的版本把档位直接放在 item 上（`a()I` / `c:I`）。
            return runCatching { (itemObj.javaClass.getMethod("a").invoke(itemObj) as? Number)?.toInt() ?: 0 }
                .getOrDefault(0)
        }
        val f = runCatching { playIndex.javaClass.getField("b") }.getOrNull()
            ?: runCatching { playIndex.javaClass.getField("mQuality") }.getOrNull()
        return runCatching { (f?.get(playIndex) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
    }

    /**
     * 只读日志：把列表项档位打出来（**不写任何状态**）。
     *
     * 保留它是为了真机排查「默认清晰度到底有没有介入」—— 日志里能看到列表被渲染过、
     * 每一项是什么档，配合 `served qn=` / `qn rewrite: default` 一起判读。
     */
    private fun logListItem(itemObj: Any?) {
        runCatching {
            val auto = itemObj?.javaClass?.getMethod("c")?.invoke(itemObj) as? Boolean ?: false
            val q = if (auto) 0 else readQualityOfItem(itemObj)
            Logger.d("quality", "list item qn=$q auto=$auto (render only, no state change)")
        }.onFailure { Logger.d("quality", "list item parse: ${it.javaClass.simpleName}") }
    }

    private fun initAccounts(ctx: Context) {
        accountsCtx = ctx.applicationContext
        runCatching {
            val c = Class.forName(ACCOUNTS, false, ctx.classLoader)
            accountsGet = c.getDeclaredMethod("get", Context::class.java)
            accountsIsLogin = c.getDeclaredMethod("isLogin")
        }.onFailure { Logger.d("quality", "BiliAccounts reflection unavailable: ${it.javaClass.simpleName}") }
    }

    private fun isLoggedIn(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (cachedAt != 0L && now - cachedAt in 0 until LOGIN_TTL_MS) return cachedLogin
        val ok = computeLogin()
        cachedLogin = ok
        cachedAt = now
        return ok
    }

    private fun computeLogin(): Boolean = runCatching {
        var inst = accountsInstance
        if (inst == null) {
            val ctx = accountsCtx ?: return false
            val get = accountsGet ?: return false
            inst = get.invoke(null, ctx) ?: return false
            accountsInstance = inst
        }
        accountsIsLogin?.invoke(inst) == true
    }.getOrDefault(false)
}
