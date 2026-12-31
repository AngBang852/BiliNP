package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import org.json.JSONObject
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

/**
 * **头像挂件（pendant）接管**（2026-11-09 建，2026-11-13 重写）。
 *
 * ## 宿主入口（7.4.0 反编译实证，classes10.dex）
 *
 * ```
 * tv.danmaku.bili.widget.PendantAvatarFrameLayout#w(ShowParam a)
 *   → this.g = a; x(); y(); A(); z(); B();
 * ```
 *
 * `ShowParam`（内部类 `PendantAvatarFrameLayout$a`）的字段：
 *
 * | 字段 | 类型 | 含义 | 渲染方法 |
 * |---|---|---|---|
 * | a | String | 头像 URL | `x()` → `BiliImageLoader.url(a).into(头像)` |
 * | b | String | **挂件图 URL（大）** | `A()`，**只在 `o == 2` 时渲染** |
 * | f | String | **小挂件图 URL** | `y()`，仅当 `g == true` 且 f 非空 |
 * | c/d/e | Integer | 资源 id 兜底 | `x()` / `y()` |
 * | g | Boolean | 小挂件是否显示 | `y()` |
 * | h | Boolean | 动图自动播放（默认 TRUE） | `x()` |
 * | o | int | 形态：1=纯头像；2=头像+挂件；3=直播头像 | 决定 `A()`/`y()`/`z()` |
 *
 * ## 旧实现为什么「应用后没变化」（2026-11-13 ）
 *
 * 旧 `rewrite()` 只把「看起来像 URL 的 String 字段」换成挂件图，**从没碰形态字段 `o`**：
 * `A()` 里 `if (o != 2) { 隐藏挂件; return; }` —— 普通用户（本来没有挂件）拿到的
 * ShowParam 是 `o = 1`，于是我们写进去的 `b` 被宿主直接隐藏，界面当然「还是原来的」。
 *
 * 现在：
 * 1. 写 `b` / `f`（不动头像 `a`）；
 * 2. 把 `o` 拉成 **2**，让 `A()` 真正渲染挂件；
 * 3. 原本就是 2 的，顺手把 `g` 设 true，让小挂件位置也换成本次挂件；
 * 4. 每次命中有节流日志（`pendant: hit ...`），装机能立刻从日志确认钩子是否在跑。
 *
 * 字段用混淆名（a/b/f/o/g）+ 类型兜底定位：名字对不上时按「唯一 primitive int」找形态、
 * 按「Boolean 且当前为 null」找 g，避免版本改名直接失效。
 */
internal object PendantFeature {



    // 2026-12-31 审核修复（P2-2）：评论挂件子系统整体搬到 PendantComment.kt，下面为入边名字的薄委托 / 别名。
    private const val TAG = PendantComment.TAG
    private const val F = PendantComment.F
    private const val SITE = PendantComment.SITE
    private const val SIG_AVATAR = PendantComment.SIG_AVATAR
    const val K_PENDANT_URL = PendantComment.K_PENDANT_URL

    fun enabled(): Boolean = PendantComment.enabled()

    internal fun pendantUrlOrNull(): String? = PendantComment.pendantUrlOrNull()

    private fun installCommentProtoPendant(xp: IHookBridge, cl: ClassLoader) = PendantComment.installCommentProtoPendant(xp, cl)

    private fun installCommentBindHook(xp: IHookBridge, cl: ClassLoader) = PendantComment.installCommentBindHook(xp, cl)

    private fun installCommentStackProbe(xp: IHookBridge, cl: ClassLoader) = PendantComment.installCommentStackProbe(xp, cl)

    private fun installCommentWidget(xp: IHookBridge, cl: ClassLoader) = PendantComment.installCommentWidget(xp, cl)


    const val K_PENDANT_ON = PendantLayer.K_PENDANT_ON

    private val hitCount get() = PendantLayer.hitCount
    private val missCount get() = PendantLayer.missCount
    private var plan: PendantLayer.Plan?
        get() = PendantLayer.plan
        set(v) { PendantLayer.plan = v }

    private fun probeFile(name: String, text: String) = PendantLayer.probeFile(name, text)

    private fun rewrite(param: Any) = PendantLayer.rewrite(param)

    private fun isAvatarUrl(v: String): Boolean = PendantLayer.isAvatarUrl(v)

    private fun installLayerAvatar(xp: IHookBridge, cl: ClassLoader) = PendantLayer.installLayerAvatar(xp, cl)


    private const val SIG = "roam.pendant(PendantAvatarFrameLayout#w)"

    /**
     * **第二个入口**（2026-11-13 真机取证）：
     *
     * 「我的」页与评论区的头像框都不是 `PendantAvatarFrameLayout`，而是
     * ```
     * com.bilibili.lib.avatar.PendantAvatarView#z(com.bilibili.lib.avatar.a)
     *   → setAvatarShowParam(a) → 渲染 s()/o()/q()
     * ```
     * 实测子类：
     * `tv.danmaku.bili.ui.main2.mine.widgets.MineAvatarFrameLayout`（我的页，extends PendantAvatarView）
     * `com.bilibili.app.comm.comment2.phoenix.view.CommentAvatarFrameLayout`（评论区，同上）
     *
     * 参数类 `com.bilibili.lib.avatar.a`（AvatarShowParam）的字段：
     * ```
     * a avatarImgUrl        头像
     * c pendantImgUrl       ★ 挂件图（本次要换的）
     * e officialBadgeImgUrl 官方牌
     * g vipBadgeImgUrl      大会员牌
     * m badgeNFTUrl         NFT 徽章
     * p badgeImgUrl         其它徽章
     * ```
     * `s()` = `c` 非空 || pendantRes != 0 —— 所以只改 `c` 就能让挂件出现/换图。
     */
    private const val AVATAR_VIEW = "com.bilibili.lib.avatar.PendantAvatarView"

    /** 7.4.x 的混淆参数类（`AvatarShowParam` 在 7.4 是 `a`）。 */
    private const val AVATAR_PARAM_OLD = "com.bilibili.lib.avatar.a"

    /** 9.21 的明文参数类（2026-12-06 实证）。 */
    private const val AVATAR_PARAM_921 = "com.bilibili.lib.avatar.AvatarShowParam"

    private const val LAYOUT = "tv.danmaku.bili.widget.PendantAvatarFrameLayout"

    /** 7.4.x 的混淆内部类名（`ShowParam`）。9.21 已改成明文 `ShowParams`。 */
    private const val SHOW_PARAM_OLD = "tv.danmaku.bili.widget.PendantAvatarFrameLayout\$a"

    /**
     * **9.21 的锚点**（2026-12-06 用 `jadx --single-class` 反编译 `host921/base.apk` 实证）。
     *
     * | 项 | 7.4.x | 9.21 |
     * |---|---|---|
     * | 入口方法 | `w(ShowParam)` | **`show(ShowParams)`** |
     * | 参数类 | `PendantAvatarFrameLayout$a` | **`PendantAvatarFrameLayout$ShowParams`** |
     * | 挂件图字段 | `b`（大）/ `f`（小） | **`mPendantImgUrl`**（明文） |
     * | 形态字段 | `o`（1/2/3） | **`e`**（`pendantImgUrl()` 里会设成 2） |
     * | 动图开关 | `h` | **`mAutoPlayPendantAnimation`** |
     *
     * 这就是「应用头像挂件没有生效」的根因：旧实现只认 7.4 的混淆名，
     * `setter not found` 直接 return，钩子根本没装上。
     */
    private const val SHOW_PARAMS_921 = "tv.danmaku.bili.widget.PendantAvatarFrameLayout\$ShowParams"

    /** `com.bilibili.lib.avatar.a` 里的挂件图字段（`c` / pendantImgUrl）。 */
    @Volatile
    private var avatarField: Field? = null

    /** `com.bilibili.lib.avatar.a` 里的挂件动图开关（`i` / autoPlayPendantAnimation）。 */
    @Volatile
    private var avatarAutoPlay: Field? = null

    /** 幂等守卫：早装 / 晚装只装一次（见 [install] 里的说明）。 */
    private val installGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 配置的挂件 URL（归一化后）；无效返回 null。
     *
     * 供 [CommentPendantJson] 等外部通道复用，避免各处重复归一化逻辑。
     */
    /**
     * **「刚刚合成的是我这条评论」时间戳**（2026-12-08）。
     *
     * 评论区的卡片背景（1080×146）和头像挂件在同一次 Compose 合成里加载，
     * 但卡片数据来自 protobuf 且 getter 被 R8 内联，模型层钩不到。
     * 于是用挂件做**身份信号**：挂件一旦换成本地图，说明当前正在合成我那条评论，
     * 紧随其后的卡图请求就是我的卡面（见 `CommentBgLocalHook`）。
     */
    @Volatile
    internal var selfAvatarSignalAt: Long = 0L

    /**
     * **官方挂件 URL（你自己那套）** —— 2026-12-07 新增。
     *
     * 为什么需要它：评论区是 **Compose** 渲染（`allviews.txt` 只有 ComposeView），
     * `LayerAvatarView` / `PendantAvatarView` / `BiliComment` 全部零命中，
     * 图片由 `kntr.compose.avatar` 的 `BiliImagePainter` 加载（实证：
     * `UtilsKt$getPainter$1$1` 持有 `$biliImagePainter`）。
     *
     * 于是改在**图片请求层**做精确替换：先记下你自己那份官方挂件 URL
     * （从空间接口的 `PENDENT_LAYER` 原始值来，见 [SpaceCoverOverride]），
     * 之后任何指向它的图片请求都换成本地挂件。
     * 该 URL 是**账号唯一**的，只会出现在你自己的头像上 ⇒ 不会影响别人。
     */
    const val K_OFFICIAL = "roam.pendant_official_url"

    /** 记录官方挂件 URL（只记第一次非空值；已是本地图则忽略）。 */
    internal fun recordOfficialPendant(url: String?) {
        if (url.isNullOrBlank()) return
        if (!url.startsWith("http")) return
        if (url.contains("bilipnp_")) return
        if (url.contains("/bfs/face/")) return
        if (Prefs.string(K_OFFICIAL) == url) return
        runCatching { Prefs.putLocal(K_OFFICIAL, url) }
    }

    /** 官方挂件 URL；没记到返回 null。 */
    internal fun officialPendantUrl(): String? =
        Prefs.string(K_OFFICIAL).takeIf { it.startsWith("http") }

    /**
     * **Compose 图片层**（2026-12-07 评论区结论）。
     *
     * 反编译实证：
     * ```
     * kntr.compose.avatar.internal.LayerScopeImpl#rememberPainter
     *   → kntr.base.imageloader.BiliImagePainterKt.rememberBiliImagePainter(ImmutableImageRequest,…)
     * kntr.base.imageloader.ImmutableImageRequest#takeImageUrl(): String   ← 最终 URL
     * ```
     * 钩 `takeImageUrl()`：
     * 1. 把所有 `/bfs/garb/` 图片 URL 记到 `garburls.txt`（找出「自己那份官方挂件」）；
     * 2. 命中官方挂件 URL 时返回本地挂件 URL（Compose 头像就换掉了）。
     */
    private fun installComposeImageHook(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("kntr.base.imageloader.ImmutableImageRequest", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: ImmutableImageRequest not found")
            return
        }
        val m = runCatching { cls.getMethod("takeImageUrl") }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: takeImageUrl not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#takeurl"))
                .intercept { chain ->
                    val ret = chain.proceed() as? String
                    if (ret != null && ret.contains("/bfs/garb/") &&
                        probeSeen.add("ct:" + ret)
                    ) {
                        probeFile("garburls.txt", ret + "\n")
                    }
                    if (!enabled() || ret == null) return@intercept ret
                    val official = officialPendantUrl() ?: return@intercept ret
                    // ★ 2026-12-07：图片 URL 会带处理后缀（`@144w_144h_85q_!widget-layer-avatar.avif`），
                    //   所以用**前缀**匹配，不能用全等。
                    val base = official.substringBefore('@')
                    if (!ret.startsWith(base)) return@intercept ret
                    val mine = pendantUrlOrNull() ?: return@intercept ret
                    probeFile("imgwap.txt", "compose swap -> local\n")
                    // ★ 2026-12-08：**「这条评论是我的」信号**。
                    //   评论区的卡片背景和头像在同一次 Compose 里加载，
                    //   这里一旦换掉自己的挂件，就说明当前正在合成「我那条评论」——
                    //   紧随其后请求的 1080×146 卡图就是我的卡面
                    //   （见 CommentBgLocalHook 的 pair 逻辑）。
                    selfAvatarSignalAt = System.currentTimeMillis()
                    mine
                }
        }.isSuccess
        Logger.i(TAG, "pendant: compose image hook armed=" + ok)
    }

    /**
     * **图片层精确替换**（2026-12-07 评论区结论）。
     *
     * 钩 `com.bilibili.lib.image2.ImageRequestBuilder#url(String)` /
     * `#uri(Uri)`：请求的是**你自己那份官方挂件**时，改成本地挂件 URL。
     *
     * 这一层同时覆盖 View 与 Compose（`BiliImagePainter` 内部也走它），
     * 所以评论区、动态、空间页、我的页会一起生效。
     */
    private fun installImageUrlHook(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.lib.image2.ImageRequestBuilder", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: ImageRequestBuilder not found")
            return
        }
        var n = 0
        for (m in cls.declaredMethods) {
            val isUrl = m.name == "url" && m.parameterCount == 1 &&
                m.parameterTypes[0] == String::class.java
            val isUri = m.name == "uri" && m.parameterCount == 1 &&
                m.parameterTypes[0] == android.net.Uri::class.java
            if (!isUrl && !isUri) continue
            runCatching {
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#img" + m.name + m.parameterCount))
                    .intercept { chain ->
                        if (!enabled()) return@intercept chain.proceed()
                        val mine = pendantUrlOrNull()
                        val official = officialPendantUrl()
                        if (mine == null) return@intercept chain.proceed()
                        val arg = chain.getArg(0)
                        val s = if (isUrl) arg as? String else (arg as? android.net.Uri)?.toString()
                        // ★ 诊断：把见过的 `/bfs/garb/item/` 图片 URL 全记下来（去重），
                        //   用来找出「你自己那份官方挂件」到底是哪一条。
                        if (s != null && s.contains("/bfs/garb/") && probeSeen.add("img:" + s)) {
                            probeFile("garburls.txt", s + "\n")
                        }
                        if (official == null) return@intercept chain.proceed()
                        if (s != official) return@intercept chain.proceed()
                        probeFile("imgwap.txt", "swap " + official.take(60) + " -> local\n")
                        if (isUrl) chain.proceed(arrayOf<Any?>(mine))
                        else chain.proceed(arrayOf<Any?>(android.net.Uri.parse(mine)))
                    }
                n++
            }
        }
        Logger.i(TAG, "pendant: image url hook armed=" + n)
    }

    fun install(xp: IHookBridge, cl: ClassLoader) {
        // ★ 2026-12-07：叠画前要判断「是不是自己的头像」，需要 selfMid。
        SelfMid.install(cl)
        // ★ 2026-12-06：早装（entry-only 的 onPackageLoaded）+ 晚装（RoamFeature）会各调一次，
        //   没有守卫就会把同一个 ArtMethod 挂两遍，触发 `DUPLICATE hook id=roam.151…`
        //   并被 HookRegistry 丢弃登记（报告里看不出真实状态）。
        if (!installGuard.compareAndSet(false, true)) {
            Logger.i(TAG, "pendant: install() re-entered, skipped")
            return
        }
        // 挂件叠画不依赖任何宿主模型 Class（见 [installLayerDraw]），安装期无需保留 ClassLoader。

        val cls = runCatching { Class.forName(LAYOUT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $LAYOUT")
            return
        }
        // 先找 9.21 锚点（show + ShowParams），再回落 7.4 的 w + $a ----------------
        // 9.21 的 ShowParams 是**明文嵌套类**，字段名也是明文（mPendantImgUrl / e / mAutoPlayPendantAnimation）；
        // 7.4 才是混淆过的 `$a` + `b`/`f`/`o`/`h`。两代都试，谁先命中用谁。
        val modernParam = runCatching { Class.forName(SHOW_PARAMS_921, false, cl) }.getOrNull()
        val legacyParam = runCatching { Class.forName(SHOW_PARAM_OLD, false, cl) }.getOrNull()
        var paramCls: Class<*>? = modernParam
        var method = modernParam?.let { pcls ->
            cls.declaredMethods.firstOrNull {
                it.name == "show" && it.parameterCount == 1 && it.parameterTypes[0] == pcls
            }
        }
        var methodName = "show"
        if (method == null) {
            paramCls = legacyParam
            method = legacyParam?.let { pcls ->
                cls.declaredMethods.firstOrNull {
                    it.name == "w" && it.parameterCount == 1 && it.parameterTypes[0] == pcls
                }
            }
            methodName = "w"
        }
        if (paramCls == null || method == null) {
            HookRegistry.register(
                F, SITE, SIG, false, false,
                "method not found: show(ShowParams) / w(ShowParam)",
            )
            Logger.w(TAG, "pendant: setter not found")
            return
        }

        val p = buildPlan(paramCls)
        plan = p
        Logger.i(
            TAG,
            "pendant: plan entry=$LAYOUT#$methodName(" + paramCls.simpleName + ")" +
                " fields=" + p.urlFields.joinToString(",") { it.name } +
                " form=" + (p.formField?.name ?: "-") +
                " small=" + (p.smallFlag?.name ?: "-") +
                " autoPlay=" + (p.autoPlay?.name ?: "-"),
        )

        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    // ★★ 2026-12-30：这里**不再改写** ShowParams。
                    //   9.21+ 的 `PendantAvatarFrameLayout` 只用于**别人的头像**：首页信息流卡片
                    //   （单列 `LargeCoverSingleV9Holder` / 双列 / 竖屏卡）的 UP 主头像，由 pegasus
                    //   `AvatarData` → `glw0.e()` → `ShowParams.avatarImgUrl(...)` → 本方法渲染；
                    //   `ShowParams` 里没有 mid/uid，无法判断归属。
                    //   原来无条件 `rewrite(param)` 会把我的头像框套到信息流每个 UP 头像上
                    //   （2026-12-30 真机：单列首页 6 个 UP 头像的 form 1→2、挂件被写成本地图）。
                    //   自己的头像框由带 mid 校验的入口负责：PendantAvatarView(MineAvatarFrameLayout)、
                    //   LayerAvatarView#onDraw(isMyAvatar)、评论区自有钩子、图片 URL 精确替换。
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            if (ok) "pass-through on $LAYOUT#$methodName(" + paramCls.simpleName + "): feed UP avatars are not mine"
            else "hook() failed",
        )
        Logger.i(TAG, "pendant: armed=" + ok + " (frame layout pass-through: other users' avatars)")

        installAvatarView(xp, cl)
        // ★ 2026-12-07：评论区走 `CommentWrapAvatarWidget#t0(ps22)`，它**显式**调用
        //   `AvatarShowParam#setPendantImgUrl(官方URL)` —— 这是评论头像挂件的唯一入口，
        //   而且 `setPendantImgUrl` 是公开 setter，钩它最稳（不依赖 show/z 的混淆名）。
        installPendantUrlSetter(xp, cl)
        // ★★ 2026-12-07：评论区**真正显示**头像的是 `CommentWrapAvatarWidget` 内部的
        //   `LayerAvatarView`（真机实证 189×189，走 `show(gdb,Map)`）。
        //   它不在「我的」页那条 `LayerAvatarView#show` 钩子的覆盖范围内（那条只按
        //   类名钩一次，`onDraw` 里 `isMyAvatar` 又因为 mid 读不到而放行），
        //   所以这里**额外挂 `CommentWrapAvatarWidget#t0(ps22)`**：
        //   进入时直接读 `ps22.d.d.O`（gdb 模型），把挂件图层的资源换成哨兵。
        installCommentWidget(xp, cl)
        // ★★ 2026-12-07 **评论区挂件的真正链路**（反编译实证）：
        //   评论列表是 Compose 渲染（`viewProbe` 只看到 `ComposeView`/`AndroidComposeView`），
        //   头像数据来自 protobuf：`MemberV2$Garb#getPendantImage()`。
        //   钩这个 getter，只对自己的评论（`MemberV2#getMid`）换成配置的挂件 URL。
        installCommentProtoPendant(xp, cl)
        // ★★ 2026-12-07 **评论绑定入口**：`viewmodel/l#e(BiliComment)`。
        //   反编译实证（`comments/viewmodel/l.java:678`）：
        //   ```java
        //   public final void e(BiliComment biliComment) {
        //       ...
        //       UserPendant pendant = biliComment.getPendant();
        //       if (pendant != null) mVar.e.set(pendant.f16333image);
        //       ...
        //   }
        //   ```
        //   这是「评论 → 视图模型」的绑定方法，评论渲染必然经过。
        //   在这里**补一个 UserPendant**（用户没戴官方挂件时 `getPendant()` 返回 null，
        //   原代码 `if (pendant != null)` 直接跳过 ⇒ 挂件层永远不出现）。
        installCommentBindHook(xp, cl)
        // ★★ 2026-12-07 **通用探针**：不再猜具体类，直接把「评论模型的所有 getter」
        //   都挂上，命中时记录**完整调用栈**到文件 —— 一次看清真实渲染链路。
        installCommentStackProbe(xp, cl)
        // ★★ 2026-12-07 **评论区的最终方案**：图片层精确替换。
        //   评论区是 Compose（`allviews.txt` 只有 ComposeView），所有 View/模型钩子全冷；
        //   图片由 `kntr.compose.avatar` 的 `BiliImagePainter` 加载。
        //   这里钩 `ImageRequestBuilder#url/uri`：请求「你自己那份官方挂件」时换成本地挂件。
        installImageUrlHook(xp, cl)
        // ★★ 2026-12-07 **Compose 图片的真正入口**（反编译实证）：
        //   `kntr.compose.avatar.internal.LayerScopeImpl.rememberPainter`
        //   → `BiliImagePainterKt.rememberBiliImagePainter(ImmutableImageRequest, …)`
        //   → `ImmutableImageRequest#takeImageUrl(): String` 就是最终 URL。
        //   View 层的 `ImageRequestBuilder` 与 Compose 层是两套，所以钩这里才能覆盖评论区。
        installComposeImageHook(xp, cl)
        // ★★ 2026-12-14 性能事故修复：`installViewProbe` 是 2026-12-07 加的**一次性诊断探针**
        //   （把 addView 的 View 类名写进 allviews.txt），当时为了搞清评论区渲染者。
        //   它一直留在生产路径上：`ViewGroup#addView` 是**每次加任何 View 都走**的入口，
        //   真机实测一个进程被调用 **5327 次**，每次都要 `chain.getArg(0)` + `javaClass.name`
        //   + 字符串拼接 `"all:" + n`（5327 次分配）。热点统计里它排第 4（own=3s）。
        //   探针的结论早已拿到（评论区只有 Compose），这里不再安装。
        //   需要重新取证时把下面一行放开即可。
        // installViewProbe(xp, cl)
        installLayerAvatar(xp, cl)
    }

    /**
     * **通用头像视图入口**（见 [SIG_AVATAR] 的说明）。
     *
     * 「我的」页 / 评论区 / 更多位置都走 `PendantAvatarView#show(AvatarShowParam)`，
     * 只换 `pendantImgUrl` 一个字段就够（`hasPendant()` 判定非空即渲染）。
     *
     * ★ 2026-12-06 9.21 实证（`jadx --single-class` `host921/base.apk`）：
     * 方法：7.4 是混淆的 `z(a)`，9.21 是明文 **`show(AvatarShowParam)`**（`setAvatarShowParam` 是 protected，钩不到）；
     * 参数类：7.4 `com.bilibili.lib.avatar.a`，9.21 **`com.bilibili.lib.avatar.AvatarShowParam`**；
     * 挂件图字段：两代都是 **`c`**（`getPendantImgUrl()` 返回的就是它）；
     * 挂件动图开关：`i`（`getAutoPlayPendantAnimation()`）。
     */
    private fun installAvatarView(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(AVATAR_VIEW, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG_AVATAR, false, false, "class not found: $AVATAR_VIEW")
            Logger.w(TAG, "pendant: avatar view class not found")
            return
        }
        // 先试 9.21 的明文参数类，再回落 7.4 的 `a`
        val paramCls = listOf(AVATAR_PARAM_921, AVATAR_PARAM_OLD)
            .firstNotNullOfOrNull { n -> runCatching { Class.forName(n, false, cl) }.getOrNull() }
        if (paramCls == null) {
            HookRegistry.register(F, SITE, SIG_AVATAR, false, false, "param class not found")
            Logger.w(TAG, "pendant: avatar param class not found")
            return
        }
        // 方法名：9.21 是明文 `show(AvatarShowParam)`；但**「我的」页会直接调
        // `setAvatarShowParam`（protected 但反射可钩）而不走 `show`** —— 只钩 `show`
        // 会漏掉这条路径，表现就是「日志里命中了、但头像上没变化」。
        // 三个方法名都试：setAvatarShowParam → show → z（7.4 混淆名）。
        val m = listOf("setAvatarShowParam", "show", "z").firstNotNullOfOrNull { name ->
            runCatching {
                cls.declaredMethods.firstOrNull {
                    it.name == name && it.parameterCount == 1 && it.parameterTypes[0] == paramCls
                }
            }.getOrNull()
        }
        if (m == null) {
            HookRegistry.register(
                F, SITE, SIG_AVATAR, false, false,
                "method not found: show/z(" + paramCls.simpleName + ")",
            )
            Logger.w(TAG, "pendant: avatar view setter not found")
            return
        }
        // AvatarShowParam 的 String 字段声明顺序：a(头像) c(挂件) e(官方牌) g(会员牌) m(nft) p(徽章)
        val strings = paramCls.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .onEach { runCatching { it.isAccessible = true } }
        val pendantField = strings.firstOrNull { it.name == "c" }
            ?: strings.getOrNull(1)
        if (pendantField == null) {
            HookRegistry.register(F, SITE, SIG_AVATAR, false, false, "pendant field not found")
            Logger.w(TAG, "pendant: avatar pendant field not found")
            return
        }
        avatarField = pendantField
        // i = autoPlayPendantAnimation：动态挂件（APNG/GIF）素材必须开着才会播
        avatarAutoPlay = paramCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name == "i" &&
                (it.type == java.lang.Boolean::class.java || it.type == java.lang.Boolean.TYPE)
        }?.also { runCatching { it.isAccessible = true } }
        Logger.i(
            TAG,
            "pendant: avatar plan param=" + paramCls.name + " method=" + m.name +
                " field=" + pendantField.name + " strings=" + strings.size,
        )

        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR))
                .intercept { chain ->
                    val param = chain.getArg(0)
                    val v = chain.thisObject as? android.view.View
                    val n = avatarHookProbe.incrementAndGet()
                    if (n <= 20) {
                        Logger.i(
                            TAG,
                            "pendant: avatarHook #" + n + " cls=" +
                                (chain.thisObject?.javaClass?.name ?: "null") +
                                " size=" + (v?.width ?: -1) + "x" + (v?.height ?: -1) +
                                " param=" + (param?.javaClass?.name ?: "null"),
                        )
                    }
                    if (param != null) {
                        runCatching { rewriteAvatarParam(param) }
                            .onFailure { Logger.w(TAG, "pendant: avatar rewrite failed ${it.javaClass.simpleName}") }
                    }
                    chain.proceed()
                    // ★ 2026-12-06 真机根因：**「我的」页直接调 `setAvatarShowParam`，
                    //   而它内部只做 `ensureStyle()` / `ensureVisibility()`，**不调 `h()`** ——
                    //   挂件字段确实写进去了（日志有 `avatar hit`），但挂件图压根没加载，
                    //   表现就是「应用了、日志命中了、头像上没变化」。
                    //   补一次 `h()`：`show()` 路径本来就会调，多调一次无害（只是多渲染一帧）。
                    runCatching {
                        val view = chain.thisObject!!
                        view.javaClass.getMethod("h").invoke(view)
                    }.onFailure {
                        Logger.w(TAG, "pendant: avatar render-after-set failed ${it.javaClass.simpleName}")
                    }
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR, true, ok,
            if (ok) "armed on $AVATAR_VIEW#${m.name}(" + paramCls.simpleName + ") field=${pendantField.name}"
            else "hook() failed",
        )
        Logger.i(TAG, "pendant: avatar armed=" + ok + " field=" + pendantField.name)
    }

    /**
     * **钩 `AvatarShowParam#setPendantImgUrl(String)`** —— 评论区挂件的关键入口。
     *
     * 反编译实证（`CommentWrapAvatarWidget#t0(ps22)`，9.21）：
     * ```java
     * AvatarShowParam avatarShowParam = new AvatarShowParam(mVar.f16289c.getValue());
     * avatarShowParam.setNFTBadge(...);
     * String value = mVar.e.getValue();          // 官方挂件 URL
     * avatarShowParam.setPendantImgUrl(value);   // ← 就这里
     * this.a.f92657c.show(avatarShowParam);
     * ```
     * `setPendantImgUrl` 是**公开 setter**（不像 `show`/`z` 会随版本改名），
     * 钩它比钩 `show` 稳得多，而且能拿到「刚被设置成官方 URL」的那一刻。
     */
    private fun installPendantUrlSetter(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(AVATAR_PARAM_921, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: setter param class not found")
            return
        }
        val m = runCatching {
            cls.getDeclaredMethod("setPendantImgUrl", String::class.java)
                .also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: setPendantImgUrl not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#setter"))
                .intercept { chain ->
                    val n = setterProbe.incrementAndGet()
                    if (n <= 20) {
                        Logger.i(TAG, "pendant: setPendantImgUrl #" + n)
                    }
                    if (!enabled()) return@intercept chain.proceed()
                    val url = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
                    if (!url.startsWith("http")) return@intercept chain.proceed()
                    // 直接把参数换成本地挂件（原来传进来的是官方 URL）。
                    chain.proceed(arrayOf<Any?>(url))
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#setter", true, ok,
            if (ok) "armed on $AVATAR_PARAM_921#setPendantImgUrl" else "hook() failed",
        )
        Logger.i(TAG, "pendant: setter armed=" + ok)
    }

    /**
     * **诊断：找出评论区头像的真实 View 类名**（2026-12-07）。
     *
     * 现状：评论区的挂件没换，而 `LayerAvatarView#show` 与
     * `PendantAvatarView#setAvatarShowParam` 两个钩子**都不命中** ⇒
     * 评论区头像走的是第三条链路，必须先知道类名才能下手。
     *
     * 钩 `android.view.View#onAttachedToWindow`：只在视图挂到窗口时触发一次，
     * 开销可接受；过滤类名含 avatar/pendant/face 的，写文件（日志会脱敏）。
     */
    private fun installViewProbe(xp: IHookBridge, cl: ClassLoader) {
        // ★★ 2026-12-07：评论区实证是 **Compose**（`allviews.txt` 只有
        //   `ComposeView` / `AndroidComposeView`），所以先在 Compose 的
        //   `AndroidComposeView#onDraw` 之外找数据层。
        //   这里改挂「评论 ViewHolder 构造器」探针：
        //   `com.bilibili.app.comment3.ui.holder.d` 是唯一使用 `gdb` 的 holder，
        //   构造器是否触发能直接判定它到底用不用。
        probeHolderCtor(xp, cl, "com.bilibili.app.comment3.ui.holder.d")
        probeHolderCtor(xp, cl, "com.bilibili.app.comm.comment2.phoenix.view.CommentWrapAvatarWidget")
        // ★ 钩 `ViewGroup#addView(View, int, LayoutParams)` 而不是 `View#onAttachedToWindow`：
        //   大量 View 子类**重写了 onAttachedToWindow 却不调 super**，基类钩子会漏；
        //   而任何视图要进入界面都必须经过某个 ViewGroup 的 addView。
        val cls = runCatching { Class.forName("android.view.ViewGroup", false, cl) }.getOrNull()
            ?: return
        val m = runCatching {
            cls.getDeclaredMethod(
                "addView",
                android.view.View::class.java,
                Int::class.javaPrimitiveType,
                android.view.ViewGroup.LayoutParams::class.java,
            ).also { it.isAccessible = true }
        }.getOrNull() ?: run {
            Logger.w(TAG, "pendant: addView not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#probe"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val v = chain.getArg(0) as? android.view.View ?: return@runCatching
                        val n = v.javaClass.name
                        // ★★ 2026-12-07：**不再按关键字过滤** —— 评论区既不是
                        //   `LayerAvatarView` 也不是 `BiliComment`（两者全零命中），
                        //   必须看清这一页到底挂了哪些 View（可能是 WebView / Compose）。
                        //   每个类名只记一次，避免刷屏。
                        if (probeSeen.add("all:" + n)) {
                            probeFile("allviews.txt", n + "\n")
                        }
                    }
                    ret
                }
        }.isSuccess
        Logger.i(TAG, "pendant: view probe armed=" + ok)
    }

    /** 已打印过的视图类名（每个类只打一次，避免刷屏）。 */
    private val probeSeen = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    /**
     * 探针：某个类的**构造器**是否被调用（判定该类到底用不用）。
     *
     * 2026-12-07：评论区的渲染者始终找不到 —— `LayerAvatarView#show`、
     * `BiliComment#getPendant`、`viewmodel/l#e` 全部零命中，
     * 而 `allviews.txt` 显示评论区只有 Compose。
     * 用构造器探针能一次性判定「某个候选类到底实例化没有」。
     */
    private fun probeHolderCtor(xp: IHookBridge, cl: ClassLoader, className: String) {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return
        for (ctor in cls.declaredConstructors) {
            runCatching {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#ctor" + ctor.parameterCount))
                    .intercept { chain ->
                        if (probeSeen.add("ctor:" + className)) {
                            probeFile("ctor.txt", "ctor called: " + className + "\n")
                        }
                        chain.proceed()
                    }
            }
        }
    }

    /** `setPendantImgUrl` 命中计数。 */
    private val setterProbe = AtomicInteger(0)

    private val avatarHookProbe = AtomicInteger(0)

    /** 只换挂件图字段（`c` / pendantImgUrl），头像与各类徽章原样保留。 */
    private fun rewriteAvatarParam(param: Any) {
        if (!enabled()) {
            if (missCount.incrementAndGet() % 400 == 1) Logger.i(TAG, "pendant: avatar skip enabled=false")
            return
        }
        val field = avatarField ?: return
        val url = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        if (!url.startsWith("http")) return
        val old = runCatching { field.get(param) as? String }.getOrNull()
        if (old == url) return
        if (old != null && isAvatarUrl(old)) return
        if (runCatching { field.set(param, url) }.isSuccess) {
            // 素材是 APNG/GIF 时，只有 autoPlayPendantAnimation=true 才播
            avatarAutoPlay?.let { runCatching { it.set(param, true) } }
            val n = hitCount.incrementAndGet()
            if (n <= 5 || n % 300 == 0) {
                // 只打目录 + 扩展名：完整 URL 里的 40 位 hash 会触发日志脱敏，
                // 而"目录 + 后缀"正好能区分「动态 WebP」和「静态 PNG」。
                Logger.i(
                    TAG,
                    "pendant: avatar hit field=" + field.name +
                        " old.len=" + (old?.length ?: -1) +
                        " oldDir=" + (old?.substringBeforeLast('/') ?: "") +
                        " oldExt=" + (old?.substringAfterLast('.', "?") ?: "?"),
                )
            }
        }
    }

    /**
     * 定位字段：**先按 9.21 的明文名，再按 7.4 的混淆名，最后按类型兜底**。
     *
     * | 用途 | 9.21 | 7.4 |
     * |---|---|---|
     * | 挂件图 | `mPendantImgUrl` | `b`（大）/ `f`（小） |
     * | 形态 | `e`（`pendantImgUrl()` 里设 2） | `o` |
     * | 小挂件开关 | （无） | `g` |
     * | 动图播放 | `mAutoPlayPendantAnimation` | `h` |
     */
    private fun buildPlan(paramCls: Class<*>): PendantLayer.Plan {
        val fields = paramCls.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { runCatching { it.isAccessible = true } }
        val byName = fields.associateBy { it.name }

        val urlFields = LinkedHashSet<Field>()
        // 9.21：明文单个字段
        byName["mPendantImgUrl"]?.takeIf { it.type == String::class.java }?.let { urlFields.add(it) }
        // 7.4：大挂件 b / 小挂件 f
        if (urlFields.isEmpty()) {
            byName["b"]?.takeIf { it.type == String::class.java }?.let { urlFields.add(it) }
            byName["f"]?.takeIf { it.type == String::class.java }?.let { urlFields.add(it) }
        }
        if (urlFields.isEmpty()) {
            // 名字全对不上：所有 String 字段里除头像（a / mAvatarImgUrl）之外的都当候选
            for (f in fields) {
                if (f.type != String::class.java) continue
                if (f.name == "a" || f.name == "mAvatarImgUrl") continue
                urlFields.add(f)
            }
        }

        // 形态字段：9.21 的 `e` 优先（int，1=纯头像 2=头像+挂件 3=直播），其次 7.4 的 `o`
        val formField = byName["e"]?.takeIf { it.type == Int::class.javaPrimitiveType }
            ?: byName["o"]?.takeIf { it.type == Int::class.javaPrimitiveType }
            ?: fields.firstOrNull { it.type == Int::class.javaPrimitiveType }

        // g 是「小挂件是否显示」，同名字段还有 h（动图播放）/ l / m / n —— 不做类型猜测，
        // 名字对不上就当没有（宁可不显示小挂件，也不能误开 h 把静态图当动图播）。
        val smallFlag = byName["g"]?.takeIf {
            it.type == java.lang.Boolean::class.java || it.type == java.lang.Boolean.TYPE
        }
        // 动图播放：9.21 是 mAutoPlayPendantAnimation，7.4 是 h
        val autoPlay = (byName["mAutoPlayPendantAnimation"] ?: byName["h"])?.takeIf {
            it.type == java.lang.Boolean::class.java || it.type == java.lang.Boolean.TYPE
        }

        return PendantLayer.Plan(urlFields.toList(), formField, smallFlag, autoPlay)
    }

    /**
     * 从一份装扮详情里挑挂件图 URL（供 UI 调用）。
     */
    fun pendantUrlOf(detail: JSONObject): String? {
        val arr = detail.optJSONObject("suit_items")?.optJSONArray("pendant") ?: return null
        val obj = arr.optJSONObject(0) ?: return null
        val props = obj.optJSONObject("properties") ?: return null
        GarbImageKeys.cover("pendant", props).takeIf { it.startsWith("http") }?.let {
            return GarbImageKeys.normalize(it)
        }
        for (k in listOf("image_enhance", "image", "garb_avatar", "image_preview", "image_avatar", "loading_url")) {
            val v = GarbImageKeys.normalize(props.optString(k))
            // `/bfs/face/…` 是所有套装共用的默认头像，不是挂件图
            if (v.startsWith("http") && !v.contains("/bfs/face/")) return v
        }
        return null
    }
}