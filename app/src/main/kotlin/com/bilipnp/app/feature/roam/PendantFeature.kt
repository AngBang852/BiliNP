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

    private const val TAG = "roam"
    private const val F = "roam.pendant"
    private const val SITE = 151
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

    private const val SIG_AVATAR = "roam.pendant(PendantAvatarView#show)"

    /**
     * **第三个入口**（2026-12-06 真机取证，9.21 我的页真正走的渲染引擎）。
     *
     * 9.21 把「我的」页头像从 `PendantAvatarView` 换成了**分层渲染引擎**：
     *
     * ```
     * com.bilibili.lib.avatar.layers.LayerAvatarView#show(gdb gdbVar, Map map)
     *   → 图层模型：gdb = { mid, containerSize, layers: List<zv01>, fallbackLayers: zv01? }
     *         zv01 = { groupId, layers: List<rv01>, groupMask, isCriticalGroup }
     *         rv01 = { layerId, visible, generalSpec, config: tv01, resource: gw01 }
     *         tv01 = { isCritical, allowOverPaint, tags: Map<String, LayerTagConfig>, mask }
     *         gw01 = { getResType() }   ← Image=rvu0 / Animation=bo8 / NativeDraw=jo90 …
     * ```
     *
     * **挂件图层**由 `tv01.tags` 里 `ConfigKey.Pendant`（字符串 `"PENDENT_LAYER"`，
     * 注意宿主拼写是 PEND**E**NT）标识；图片资源是 `rvu0`（`ResType.Image`），
     * 内层 `fst0` 是 `k0x2`（`UrlResource`），**字段 `a` 就是图片 URL**。
     *
     * 这就是为什么「旧钩子全中、头像框没换」：`PendantAvatarFrameLayout` /
     * `PendantAvatarView` 在 9.21 我的页里都是 `vis=8`（GONE），
     * 真正显示的是 `LayerAvatarView#layer_avatar`，而旧实现一个入口都没挂上它。
     */
    private const val LAYER_VIEW = "com.bilibili.lib.avatar.layers.LayerAvatarView"
    private const val SIG_LAYER = "roam.pendant(LayerAvatarView#show)"

    /**
     * **最稳的挂件替换入口**（2026-12-07 结论，替代走不通的「改图层模型」）。
     *
     * 钩 `LayerAvatarView#onDraw(Canvas)`：宿主按图层模型画完头像与各插件后，
     * 拦截器里 `chain.proceed()` 返回，再把我们的挂件位图（从 `roam.pendant_url`
     * 下载并缓存）按头像区等比缩放、居中叠画在最上层。
     *
     * 为什么放弃「改图层模型」：`gdb` 里挂件图层的资源字段 `bo8.a`（`fst0`）是
     * **空占位**，官方模型里没有 URL 可改；而 `defpackage.k0x2` 的 Class 在 LSPosed
     * 下模块 ClassLoader 看不到，`Class.forName` 三种方式全部 ClassNotFoundException，
     * 模型里也扫不到现成 `k0x2` 实例可借类。叠画完全不碰这些，稳。
     */
    private const val SIG_LAYER_DRAW = "roam.pendant(LayerAvatarView#onDraw)"
    /** 挂件图层标签键（`ConfigKey.Pendant.getKey()`，宿主拼写 PENDENT）。 */
    private const val LAYER_TAG_PENDANT = "PENDENT_LAYER"

    private const val LAYOUT = "tv.danmaku.bili.widget.PendantAvatarFrameLayout"

    /** 探针总开关（2026-12-14 默认关闭：热路径上的同步文件 I/O）。 */
    private const val PENDANT_PROBE = false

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

    /** 可配置的键：挂件图 URL。 */
    const val K_PENDANT_URL = "roam.pendant_url"
    const val K_PENDANT_ON = "roam.pendant_on"

    /**
     * 旧版本「我的主题 → XX」子页的开关写的是 `roam.on.<分类>`，而挂件判定读的是
     * [K_PENDANT_ON] —— 两个键各写各的，开关永远是假的。现在两边都认；
     * 新写入统一到 [K_PENDANT_ON]（子页开关已同步改）。
     */
    private const val K_LEGACY_ON = "roam.on.pendant"

    /** 字段定位结果（install 时算一次，hook 里直接用）。 */
    private class Plan(
        /** 挂件图字段：`b`（大挂件）、`f`（小挂件），名字对不上时退化成「非头像 String」。 */
        val urlFields: List<Field>,
        /** 形态字段 `o`（唯一 primitive int）。 */
        val formField: Field?,
        /** `g`：小挂件开关（Boolean，宿主默认 null）。 */
        val smallFlag: Field?,
        /** `h`：挂件动图自动播放（Boolean，宿主默认 TRUE）。 */
        val autoPlay: Field?,
    )

    @Volatile
    private var plan: Plan? = null

    /** `com.bilibili.lib.avatar.a` 里的挂件图字段（`c` / pendantImgUrl）。 */
    @Volatile
    private var avatarField: Field? = null

    /** `com.bilibili.lib.avatar.a` 里的挂件动图开关（`i` / autoPlayPendantAnimation）。 */
    @Volatile
    private var avatarAutoPlay: Field? = null

    private val hitCount = AtomicInteger(0)
    private val missCount = AtomicInteger(0)

    /**
     * **挂件位图缓存**（URL → Bitmap），供 [drawPendantOverlay] 叠画用。
     *
     * `onDraw` 每帧都可能被调，绝不能每帧都去下载；同一 URL 只下一次，
     * 下载完缓存进这张表，后续帧直接取。
     */
    private val pendantBitmaps = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()

    /**
     * **挂件 Drawable 缓存**（URL → Drawable），动图优先用这张。
     *
     * `BitmapFactory.decodeStream` 只取首帧，动图（WebP/GIF/APNG）会变静帧。
     * API 28+ 用 `ImageDecoder.decodeDrawable` 解出 `AnimatedImageDrawable`，
     * 才能播动效；解不出来（或 API < 28）再回落到 [pendantBitmaps] 的静帧。
     */
    private val pendantDrawables = java.util.concurrent.ConcurrentHashMap<String, android.graphics.drawable.Drawable>()

    /** 正在下载的 URL 集合：`onDraw` 高频触发时用 `putIfAbsent` 去重，避免重复下载。 */
    private val pendantLoading = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 叠画挂件位图用的 Paint：抗锯齿 + 位图过滤，缩放时不发糊。 */
    private val pendantPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
    }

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

    internal fun pendantUrlOrNull(): String? {
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        if (!u.startsWith("http")) return null
        if (u.contains("/bfs/face/")) return null
        return u
    }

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

    // enabled() 的 1 秒 TTL 缓存（2026-12-15）----
    // `ImageRequestBuilder#url` 每次图片请求都会进拦截器，而 `enabled()` 原来要读
    // 3 个 SharedPreferences 键（string + 2 bool）。真机 LSPosed 计量：该钩子 184µs/次、
    // 57 次/10s。1 秒内复用上一次判定，改开关最多延迟 1 秒生效（可接受）。
    @Volatile private var enabledCachedAt = 0L
    @Volatile private var enabledCached = false

    fun enabled(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - enabledCachedAt < 1000L) return enabledCached
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        // `/bfs/face/…` 是所有套装共用的默认头像（旧版本误当挂件图写进来过），
        // 这种值渲染出来就是"一张脸"而不是头像框，直接判为无效。
        val v = u.startsWith("http") && !u.contains("/bfs/face/") &&
            (Prefs.bool(K_PENDANT_ON) || Prefs.bool(K_LEGACY_ON))
        enabledCached = v
        enabledCachedAt = now
        return v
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

    /**
     * **评论区头像挂件**：钩 protobuf getter `MemberV2$Garb#getPendantImage()`。
     *
     * 反编译实证（9.21，`_scratch/host921-search`）：
     * ```
     * com.bapis.bilibili.main.community.reply.v1.MemberV2$Garb
     *   PENDANT_IMAGE_FIELD_NUMBER = 1
     *   public String getPendantImage()          ← 评论头像挂件 URL
     * ```
     * 评论列表是 **Compose** 渲染（`viewProbe` 只见到 `ComposeView`），没有可钩的
     * 头像 View；数据源头就是这条 protobuf，改它最直接。
     *
     * 只改**自己的评论**：`MemberV2#getMid()` 与登录 mid 比对。
     */
    private fun installCommentProtoPendant(xp: IHookBridge, cl: ClassLoader) {
        // ★★ 2026-12-07 **最终链路**（反编译实证）：
        //   评论列表是 gRPC（`/x/v2/reply` 走 okhttp 的是另一套，实测零命中），
        //   头像数据在 protobuf `MemberV2`：
        //   ```
        //   MemberV2
        //     USER_SAILING_FIELD_NUMBER = 9 → getUserSailing(): UserSailing
        //   UserSailing
        //     PENDANT_FIELD_NUMBER = 1 → getPendant(): UserPendant
        //   UserPendant
        //     IMAGE_FIELD_NUMBER = 3 → getImage(): String   ← 挂件图 URL
        //   ```
        //   钩 `UserSailing#getPendant()`：调用时若 pendant 为空**新建一个**
        //   （只带 image），塞回 `MemberV2.userSailing`；非空则只改 image。
        val sailingCls = runCatching {
            Class.forName("com.bapis.bilibili.vas.garb.model.UserSailing", false, cl)
        }.getOrNull()
        val pendantCls = runCatching {
            Class.forName("com.bapis.bilibili.vas.garb.model.UserPendant", false, cl)
        }.getOrNull()
        if (sailingCls == null || pendantCls == null) {
            Logger.w(TAG, "pendant: UserSailing/UserPendant not found")
            return
        }
        val m = runCatching { sailingCls.getMethod("getPendant") }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: UserSailing#getPendant not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#sailing"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    // ★ 2026-12-14：`getPendant` 是**每条评论**都要走的路径，
                    //   这里原来每次都 appendText 写盘（最多 200 次），主线程同步文件 I/O。
                    //   命中证据早已拿到，探针关闭。
                    if (false) runCatching {
                        val d = Prefs.appContext?.getExternalFilesDir("probe")
                        if (d != null && sailingProbe < 200) {
                            sailingProbe++
                            java.io.File(d, "sailing.txt").appendText(
                                "getPendant ret=" + (ret != null) + "\n",
                            )
                        }
                    }
                    if (!enabled()) return@intercept ret
                    val url = pendantUrlOrNull() ?: return@intercept ret
                    val sailing = chain.thisObject ?: return@intercept ret
                    // 已有 pendant：只改 image（protobuf 不可变，走 toBuilder）
                    if (ret != null) {
                        val old = runCatching {
                            ret.javaClass.getMethod("getImage").invoke(ret) as? String
                        }.getOrNull()
                        if (old == url) return@intercept ret
                        val fresh = runCatching {
                            val b = ret.javaClass.getMethod("toBuilder").invoke(ret)
                            b.javaClass.getMethod("setImage", String::class.java).invoke(b, url)
                            b.javaClass.getMethod("build").invoke(b)
                        }.getOrNull()
                        if (fresh != null) {
                            runCatching { setSailingPendant(sailing, fresh) }
                            return@intercept fresh
                        }
                        return@intercept ret
                    }
                    // pendant 为空：造一个只带 image 的
                    val fresh = runCatching {
                        val b = pendantCls.getMethod("newBuilder").invoke(null)
                        b.javaClass.getMethod("setImage", String::class.java).invoke(b, url)
                        b.javaClass.getMethod("build").invoke(b)
                    }.getOrNull() ?: return@intercept ret
                    runCatching { setSailingPendant(sailing, fresh) }
                    fresh
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#sailing", true, ok,
            if (ok) "armed on UserSailing#getPendant" else "hook() failed",
        )
        Logger.i(TAG, "pendant: comment sailing armed=" + ok)
    }

    /** 把新的 `UserPendant` 写回 `UserSailing`（protobuf 走 toBuilder）。
     *
     * `UserSailing` 是不可变 protobuf，没有 `setPendant` 的实例方法；
     * 只能 `toBuilder().setPendant(x).build()` —— 但 `getPendant()` 的返回值
     * 已经交出去了，改不了持有者。所以这里**同时**尝试反射写私有字段
     * （`userSailing_` 之外的 `pendant_`），失败也不影响返回值路径。
     */
    private fun setSailingPendant(sailing: Any, pendant: Any) {
        runCatching {
            val f = sailing.javaClass.declaredFields.firstOrNull {
                it.type.name == "com.bapis.bilibili.vas.garb.model.UserPendant"
            }?.also { it.isAccessible = true }
            f?.set(sailing, pendant)
        }
    }

    /** `UserSailing#getPendant` 命中计数（诊断用）。 */
    @Volatile
    private var sailingProbe = 0

    /**
     * **评论绑定入口**：钩 `com.bilibili.app.comm.comment2.comments.viewmodel.l#e(BiliComment)`。
     *
     * 反编译实证（`l.java:678`）：
     * ```java
     * public final void e(BiliComment biliComment) {
     *     ...
     *     UserPendant pendant = biliComment.getPendant();
     *     if (pendant != null) mVar.e.set(pendant.f16333image);   // ← 只有非 null 才设
     * }
     * ```
     * 用户没戴官方挂件时 `getPendant()` 返回 **null**，这行直接跳过 ⇒
     * `mVar.e`（`ObservableField<String>` 挂件 URL）永远是空 ⇒ 不渲染挂件层。
     *
     * 所以这里在 `proceed()` **之后**，若发现自己的评论且 `mVar.e` 为空，
     * 直接把它设成本地挂件 URL —— 不依赖任何 protobuf 构造。
     */
    private fun installCommentBindHook(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName(
                "com.bilibili.app.comm.comment2.comments.viewmodel.l", false, cl,
            )
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: comment viewmodel l not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "e" && it.parameterCount == 1 &&
                    it.parameterTypes[0].name == "com.bilibili.app.comm.comment2.model.BiliComment"
            }?.also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: comment viewmodel l#e not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#bind"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    // ★ 2026-12-14：`l#e` 是**每条评论**的绑定入口，这里原来每次写盘
                    //   （最多 50 次，主线程同步 I/O）。探针早已完成，关闭。
                    if (false) {
                        val n = bindProbe
                        if (com.bilipnp.app.core.util.DebugMode.on && n < 50) {
                            bindProbe = n + 1
                            runCatching {
                                val d = Prefs.appContext?.getExternalFilesDir("probe")
                                if (d != null) {
                                    java.io.File(d, "bind.txt").appendText("bind #" + (n + 1) + "\n")
                                }
                            }
                        }
                    }
                    if (!enabled()) return@intercept ret
                    val url = pendantUrlOrNull() ?: return@intercept ret
                    runCatching {
                        val comment = chain.getArg(0) ?: return@runCatching
                        val self = SelfMid.get()
                        if (self.isBlank()) return@runCatching
                        val mid = runCatching {
                            val f = comment.javaClass.getField("mMid")
                                .also { it.isAccessible = true }
                            f.get(comment)?.toString()
                        }.getOrNull()
                        if (mid != self) return@runCatching
                        // `this.d` 是 viewmodel/m，其字段 `e` 是 ObservableField<String>
                        val vm = chain.thisObject ?: return@runCatching
                        val mField = vm.javaClass.declaredFields.firstOrNull {
                            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                                it.type.simpleName == "m"
                        }?.also { it.isAccessible = true } ?: return@runCatching
                        val mObj = mField.get(vm) ?: return@runCatching
                        val urlField = mObj.javaClass.declaredFields.firstOrNull {
                            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                                it.name == "e"
                        }?.also { it.isAccessible = true } ?: return@runCatching
                        val obs = urlField.get(mObj) ?: return@runCatching
                        obs.javaClass.getMethod("set", Any::class.java).invoke(obs, url)
                        if (com.bilipnp.app.core.util.DebugMode.on) runCatching {
                            val d = Prefs.appContext?.getExternalFilesDir("probe")
                            if (d != null) {
                                java.io.File(d, "bind_hit.txt").appendText("set url ok\n")
                            }
                        }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#bind", true, ok,
            if (ok) "armed on comment viewmodel l#e(BiliComment)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: comment bind armed=" + ok)
    }

    /** `l#e(BiliComment)` 命中计数。 */
    @Volatile
    private var bindProbe = 0

    /**
     * **通用调用栈探针**（2026-12-07）。
     *
     * 前几轮把「评论头像挂件」的可能入口逐个试过，全部零命中：
     * `LayerAvatarView#onDraw`、`PendantAvatarView#setAvatarShowParam`、
     * `CommentWrapAvatarWidget#t0`、`BiliComment#getPendant` / `#getFace`、
     * `MemberV2$Garb#getPendantImage`、`Member#getGarbPendantImage`、
     * `viewmodel/l#e`、`okhttp3.OkHttpClient#newCall`（210 个 path 里没有 `/x/v2/reply`）。
     *
     * 说明评论列表**既不读这些 getter，也不走 okhttp**。
     * 这里改策略：把 `BiliComment` 的**所有公开 getter** 全挂上，
     * 命中时把**完整调用栈**写文件 —— 一次就能看到真实渲染链路。
     *
     * 每个方法只记一次（`stackSeen`），避免刷屏。
     */
    private fun installCommentStackProbe(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.comm.comment2.model.BiliComment", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: BiliComment not found for stack probe")
            return
        }
        var n = 0
        for (gm in cls.declaredMethods) {
            if (!gm.name.startsWith("get") || gm.parameterCount != 0) continue
            if (java.lang.reflect.Modifier.isStatic(gm.modifiers)) continue
            if (gm.returnType == Void.TYPE) continue
            runCatching {
                gm.isAccessible = true
                xp.hook(gm)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#stk" + gm.name))
                    .intercept { chain ->
                        val key = "bili:" + gm.name
                        if (stackSeen.add(key) && com.bilipnp.app.core.util.DebugMode.on) {
                            runCatching {
                                val d = Prefs.appContext?.getExternalFilesDir("probe")
                                if (d != null) {
                                    val sb = StringBuilder()
                                    sb.append("=== ").append(gm.name).append(" ===\n")
                                    for (e in Throwable().stackTrace.take(14)) {
                                        sb.append("  at ").append(e.className)
                                            .append("#").append(e.methodName)
                                            .append(":").append(e.lineNumber).append("\n")
                                    }
                                    java.io.File(d, "stack_comment.txt")
                                        .appendText(sb.toString())
                                }
                            }
                        }
                        chain.proceed()
                    }
                n++
            }
        }
        Logger.i(TAG, "pendant: comment stack probe armed=" + n)
    }

    /** 已记录过调用栈的 getter 名。 */
    private val stackSeen = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    /** `setPendantImgUrl` 命中计数。 */
    private val setterProbe = AtomicInteger(0)

    /**
     * **评论区头像挂件**：钩 `CommentWrapAvatarWidget#t0(ps22)`。
     *
     * 反编译实证（9.21，`_scratch/host921-search`）：
     * ```java
     * public final void t0(ps22 ps22Var) {
     *     this.f16342c = ps22Var;
     *     if (this.b && ps22Var.d.d.O != null) {          // 分层模型分支
     *         this.a.b.show(ps22Var.d.d.O, map);          // ← LayerAvatarView#show(gdb,Map)
     *         return;
     *     }
     *     AvatarShowParam p = new AvatarShowParam(mVar.f16289c.getValue());
     *     p.setPendantImgUrl(mVar.e.getValue());          // ← 老参数分支
     *     this.a.f92657c.show(p);                         // ← PendantAvatarView#show
     * }
     * ```
     *
     * 两条分支都要覆盖：
     * 分层分支：`ps22.d.d.O` 是 `gdb`，直接改它的挂件图层资源；
     * 老参数分支：`setPendantImgUrl` 钩子已在 [installPendantUrlSetter] 里处理。
     *
     * 只处理**自己的评论**（`ps22` 里有 mid）；判断不出来就放行，不糊到别人头像上。
     */
    private fun installCommentWidget(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.comm.comment2.phoenix.view.CommentWrapAvatarWidget", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "pendant: comment widget class not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "t0" && it.parameterCount == 1
            }?.also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "pendant: comment widget t0() not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR + "#comment"))
                .intercept { chain ->
                    val n = commentProbe.incrementAndGet()
                    if (n <= 20) {
                        Logger.d("ui", "commentWidget t0 #" + n + " param=" +
                                (chain.getArg(0)?.javaClass?.name ?: "null"),
                        )
                    }
                    val ret = chain.proceed()
                    if (enabled()) {
                        runCatching { patchCommentModel(chain.getArg(0)) }
                            .onFailure {
                                Logger.d("ui", "commentWidget patch fail " + it.javaClass.simpleName,
                                )
                            }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR + "#comment", true, ok,
            if (ok) "armed on CommentWrapAvatarWidget#t0" else "hook() failed",
        )
        Logger.i(TAG, "pendant: comment widget armed=" + ok)
    }

    /** 评论 `t0` 命中计数。 */
    private val commentProbe = AtomicInteger(0)

    /**
     * 从 `ps22` 里取出 `gdb` 模型并改挂件图层资源。
     *
     * `ps22` 的结构（反编译）：`ps22.d` → `l.m` → `.d` → `O`（`gdb`）。
     * 逐层按字段类型找，找不到就放弃（不猜）。
     */
    private fun patchCommentModel(param: Any?) {
        if (param == null) return
        // 深挖到 gdb：逐层反射，最多 4 层
        var cur: Any? = param
        var gdb: Any? = null
        var depth = 0
        while (cur != null && depth < 4 && gdb == null) {
            for (f in cur.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                runCatching { f.isAccessible = true }
                val v = runCatching { f.get(cur) }.getOrNull() ?: continue
                if (v.javaClass.simpleName == "ecc" || v.javaClass.simpleName == "tmb" || v.javaClass.simpleName == "gdb") {
                    gdb = v
                    break
                }
            }
            if (gdb != null) break
            // 没找到：往第一个「非基础类型」字段钻一层
            cur = cur.javaClass.declaredFields
                .firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        !it.type.isPrimitive && !it.type.isArray &&
                        it.type.name.startsWith("defpackage") || it.type.name.startsWith("com.bilibili")
                }?.also { runCatching { it.isAccessible = true } }
                ?.let { runCatching { it.get(cur) }.getOrNull() }
            depth++
        }
        if (gdb == null) {
            Logger.d("ui", "commentWidget no gdb found")
            return
        }
        val changed = replacePendantLayerUrl(gdb)
        Logger.d("ui", "commentWidget gdb pendant replaced=" + changed)
    }

    /**
     * 把 `gdb` 里 `PENDENT_LAYER` 图层的资源换成**静态图片资源**（`res_image`）。
     *
     * 与空间页 H5 同一个思路：挂件层原本是 `res_type:4 / res_animation`（动图解码器），
     * 供给静态图会解不出来 ⇒ 什么都不画。所以整个 `resource` 换成静态结构。
     *
     * 但原生模型里资源是 `gw01` 接口实现（`rvu0`/`bo8`），**构造不了**（`k0x2` 拿不到）。
     * 所以这里走**另一条路**：把图层对象的 `visible` 置 false（宿主不再画官方挂件），
     * 再由 `LayerAvatarView#onDraw` 的叠画补上我们的挂件 —— 与「我的」页同一套。
     *
     * @return 是否处理了（true = 该评论是自己的，已交给叠画）
     */
    private fun replacePendantLayerUrl(gdb: Any): Boolean {
        // 1) 先判是不是自己的头像（gdb.a = mid）
        val self = SelfMid.get()
        val mid = runCatching {
            gdb.javaClass.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.type == java.lang.Long.TYPE
            }?.also { it.isAccessible = true }?.getLong(gdb)
        }.getOrNull() ?: 0L
        if (com.bilipnp.app.core.util.DebugMode.on) {
            com.bilipnp.app.core.util.Logger.i(
                "roam",
                "commentWidget gdb midLen=" + mid.toString().length + " selfMatch=" + (mid.toString() == self),
            )
        }
        if (self.isBlank() || mid.toString() != self) return false
        // 2) 是自己的：把模型登记进「允许叠画」集合，onDraw 里就会画
        allowOverlay.add(gdb)
        return true
    }

    /** `LayerAvatarView#show` 命中计数（诊断用）。 */
    @Volatile
    private var showProbe = 0

    /**
     * 诊断写文件（绕开 `Logger` 的脱敏/去重，也不依赖 `Prefs.appContext`）。
     *
     * 2026-12-07：多次出现「改了但 probe 文件没生成」，根因是
     * `Prefs.appContext?.getExternalFilesDir("probe")` 在该进程为 null。
     * 这里直接写宿主外部目录（同 uid 可写），并保留模块目录兜底。
     */
    private fun probeFile(name: String, text: String) {
        // ★★ 2026-12-14 性能：这里是**同步文件 I/O + 三个目录 mkdir/append**，
        //   而调用点在 `takeImageUrl`（486 次）、`setImageUrl`、`onDraw`（每帧）、
        //   `isMyAvatar`（每帧每头像）等热路径上。真机热点统计里
        //   `LayerAvatarView#onDraw` 我们自己 26.6ms/次、`GarbManager#getCurGarb`
        //   2.9ms/166 次，很大一部分就是这里。探针结论早已拿到，全部关闭。
        //   需要重新取证：把 PENDANT_PROBE 改成 true。
        if (!PENDANT_PROBE) return
        if (!com.bilipnp.app.core.util.DebugMode.on) return
        runCatching {
            val dirs = ArrayList<java.io.File>()
            runCatching { Prefs.appContext?.getExternalFilesDir("probe") }
                .getOrNull()?.let { dirs.add(it) }
            dirs.add(java.io.File("/sdcard/Android/data/tv.danmaku.bili/files/probe"))
            dirs.add(java.io.File("/storage/emulated/0/Android/data/tv.danmaku.bili/files/probe"))
            for (d in dirs) {
                val ok = runCatching {
                    d.mkdirs()
                    java.io.File(d, name).appendText(text)
                    true
                }.getOrDefault(false)
                if (ok) return
            }
        }
    }

    /** 允许叠画的 `gdb` 模型（评论区的自己的头像）。 */
    private val allowOverlay = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<Any, Boolean>(),
    )

    /**
     * `LayerAvatarView#show(gdb, Map)` 当下判断「这个模型是不是自己的」，
     * 是就登记进 [allowOverlay]，供 `onDraw` 叠画。
     *
     * 为什么不在 `onDraw` 里读：`show()` 里 `avatar = gdb` 之后 `loadAvatarItem`
     * 是**协程异步**的，`onDraw` 首次触发时字段可能还没稳定；
     * 而且评论列表复用视图时 `avatar` 会被反复改写。在 `show` 里判最准。
     */
    private fun registerIfMine(model: Any) {
        if (!enabled()) return
        val self = SelfMid.get()
        val mid = runCatching {
            model.javaClass.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.type == java.lang.Long.TYPE
            }?.also { it.isAccessible = true }?.getLong(model)
        }.getOrNull() ?: 0L
        val mine = self.isNotBlank() && mid.toString() == self
        val n = registerProbe.incrementAndGet()
        if (com.bilipnp.app.core.util.DebugMode.on && n <= 30) {
            com.bilipnp.app.core.util.Logger.i(
                "roam",
                "registerIfMine #" + n + " midLen=" + mid.toString().length + " selfMatch=" + mine,
            )
        }
        if (mine) allowOverlay.add(model)
    }

    /** `registerIfMine` 计数。 */
    private val registerProbe = AtomicInteger(0)

    /**
     * **9.21「我的」页的第三个入口：分层渲染引擎**（2026-12-06 实证）。
     *
     * 钩 `LayerAvatarView#show(gdb, Map)`，在图层模型里定位**挂件图层**
     * （`tv01.tags` 含 `ConfigKey.Pendant` = `"PENDENT_LAYER"`），把该图层的
     * 图片资源 URL 换成配置里的挂件 URL。
     *
     * 为什么旧钩子不生效：9.21 我的页头像实际是 `LayerAvatarView#layer_avatar`，
     * `PendantAvatarFrameLayout` / `PendantAvatarView` 都是 `vis=8`（GONE）——
     * 旧实现只挂了那两个隐藏视图，`LayerAvatarView` 一个入口都没有。
     */
    private fun installLayerAvatar(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(LAYER_VIEW, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG_LAYER, false, false, "class not found: $LAYER_VIEW")
            Logger.w(TAG, "pendant: layer view class not found")
            return
        }
        // ★ 不按类名找 `gdb`：它和 `LayerAvatarView` 不在同一个 dex，
        //   `Class.forName("defpackage.gdb", false, cl)` 实测拿不到（真机日志
        //   `gdb model class not found`）。改成**按签名**找：
        //   `show` 只有一个两参数重载，第一个参数是图层模型对象。
        val m = cls.declaredMethods.firstOrNull {
            it.name == "show" && it.parameterCount == 2 &&
                it.parameterTypes[0] != String::class.java
        }
        if (m == null) {
            HookRegistry.register(F, SITE, SIG_LAYER, false, false, "method not found: show(gdb,Map)")
            Logger.w(TAG, "pendant: layer show() not found")
            return
        }
        Logger.i(TAG, "pendant: layer entry=" + m.parameterTypes.joinToString(",") { it.name })

        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_LAYER))
                .intercept { chain ->
                    val model = chain.getArg(0)
                    val v = chain.thisObject as? android.view.View
                    val n = layerShowProbe.incrementAndGet()
                    if (n <= 20) {
                        Logger.i(
                            TAG,
                            "pendant: layerShow #" + n + " cls=" +
                                (chain.thisObject?.javaClass?.name ?: "null") +
                                " size=" + (v?.width ?: -1) + "x" + (v?.height ?: -1),
                        )
                    }
                    if (model != null) {
                        runCatching { rewriteLayerModel(model) }
                            .onFailure { Logger.w(TAG, "pendant: layer rewrite failed ${it.javaClass.simpleName}") }
                        // ★★ 2026-12-07 **评论区挂件的正确入口**：
                        //   真机实证（13:43）评论区头像走 `LayerAvatarView#show(gdb,Map)`
                        //   （189×189），而 `onDraw` 里读 `avatar` 字段经常是 null
                        //   （`show` 里先赋值、`loadAvatarItem` 是协程异步），
                        //   所以 `isMyAvatar` 在那里恒 false。
                        //   这里**在 show 的当下**就判 mid 并登记，onDraw 直接查登记表。
                        runCatching { registerIfMine(model) }
                        // ★ 诊断：show 命中证据落文件（Logger 会脱敏/去重）。
                        runCatching {
                            if (showProbe < 60) {
                                showProbe++
                                val mid = runCatching {
                                    model.javaClass.declaredFields.firstOrNull {
                                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                                            it.type == java.lang.Long.TYPE
                                    }?.also { it.isAccessible = true }?.getLong(model)
                                }.getOrNull() ?: 0L
                                probeFile(
                                    "show.txt",
                                    "show #" + showProbe + " mid=" + mid +
                                        " self=" + SelfMid.get() + "\n",
                                )
                            }
                        }
                    }
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_LAYER, true, ok,
            if (ok) "armed on $LAYER_VIEW#show(gdb,Map)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: layer armed=" + ok)

        // ★ 2026-12-07：真正生效的入口。`show()` 钩只保留诊断（统计模型里有几个挂件图层），
        //   换图本身改由 `onDraw` 叠画完成（见 [installLayerDraw]）。
        installLayerDraw(xp, cls)
    }

    /**
     * **挂件叠画入口**（2026-12-07 结论，替代走不通的「改图层模型」）。
     *
     * 钩 `LayerAvatarView#onDraw(Canvas)`，拦截器里先 `chain.proceed()` 让宿主按图层模型
     * 画完头像，再把我们的挂件位图按挂件图层（或整视图）等比缩放、居中叠画在最上层。
     *
     * 为什么这样最稳：9.21 的挂件图层资源字段 `bo8.a`（`fst0`）是空占位，官方模型里没有
     * URL 可改；`defpackage.k0x2` 的 Class 在 LSPosed 下模块 ClassLoader 看不到。叠画
     * 完全不碰模型类与 ClassLoader，只依赖一个公开的 `onDraw(Canvas)` 方法签名。
     */
    private fun installLayerDraw(xp: IHookBridge, cls: Class<*>) {
        val m = cls.declaredMethods.firstOrNull {
            it.name == "onDraw" && it.parameterCount == 1 &&
                it.parameterTypes[0] == android.graphics.Canvas::class.java
        }
        if (m == null) {
            HookRegistry.register(
                F, SITE, SIG_LAYER_DRAW, false, false, "method not found: onDraw(Canvas)",
            )
            Logger.w(TAG, "pendant: layer onDraw() not found")
            return
        }
        runCatching { m.isAccessible = true }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_LAYER_DRAW))
                .intercept { chain ->
                    val view = chain.thisObject!! as? android.view.View
                    // ★★★ 2026-12-07 **严重 bug 修复**：叠画原来对所有头像生效 ——
                    //   动态流/评论区的**别人**头像也被画上了我的挂件。
                    //   `LayerAvatarView#avatar`（`gdb`）的 `a` 字段就是 mid，
                    //   只有等于当前登录用户才处理；别人的头像原样放行、绝不干预。
                    val mine = view != null && isMyAvatar(view)
                    val n = drawHookProbe.incrementAndGet()
                    if (n <= 40) {
                        // ★ 2026-12-07：`Logger` 会去重/脱敏，诊断走原生 Log。
                        Logger.d("ui", "onDraw #" + n + " mine=" + mine +
                                " cls=" + (view?.javaClass?.name ?: "null") +
                                " size=" + (view?.width ?: -1) + "x" + (view?.height ?: -1),
                        )
                    }
                    if (!mine) {
                        // 别人的头像：原样放行，一个像素都不动（不抑制、不叠画）。
                        return@intercept chain.proceed()
                    }
                    // ★ 先抑制宿主自己的挂件层：宿主 `onDraw` 会按图层模型把官方挂件画出来，
                    //   不压掉的话原框会和我们的叠画叠在一起（用户看到的就是「原框还在」）。
                    //   把挂件层的可见标志 `f21545c` 置 false，宿主就跳过该层，只留我们的叠画。
                    runCatching { suppressPendantLayers(view) }
                        .onFailure { Logger.w(TAG, "pendant: suppress failed ${it.javaClass.simpleName}") }
                    // 再让宿主画完头像与其余图层，最后叠我们的挂件。
                    chain.proceed()
                    runCatching {
                        val canvas = chain.getArg(0) as? android.graphics.Canvas ?: return@runCatching
                        drawPendantOverlay(view, canvas)
                    }.onFailure {
                        Logger.w(TAG, "pendant: layer overlay failed ${it.javaClass.simpleName}")
                    }
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_LAYER_DRAW, true, ok,
            if (ok) "armed on $LAYER_VIEW#onDraw(Canvas)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: layer draw armed=" + ok)
    }

    /**
     * 这个 `LayerAvatarView` 显示的是**不是自己的头像**。
     *
     * `LayerAvatarView#avatar` 是 `gdb`，其 `a` 字段为 mid（`public final long a`）。
     * 读不到就当作「不是自己的」，宁可不画也不要把挂件糊到别人头像上。
     *
     * ★ 2026-12-07：读不到时**落文件诊断** —— 日志会被脱敏（含 mid 长数字），
     *   必须看文件才知道 `gdb` 到底有没有、`a` 读到了什么。
     */
    private fun isMyAvatar(view: android.view.View): Boolean {
        val self = SelfMid.get()
        // ★★ 2026-12-14 性能：这里在 `onDraw` 里**每帧每个头像**都会跑，原来是：
        //   ① 每次 `declaredFields.firstOrNull{...}` 全量扫字段（两个类 × 每帧）；
        //   ② 把结果拼成字符串 `"mid=123 field=x self=456"`；
        //   ③ 再用 `Regex.find` **正则解析回来**取 mid；
        //   ④ 每条都 `Log.e` + `probeFile` 同步写盘。
        //   真机热点：`LayerAvatarView#onDraw` 我们自己 26.6ms/次。
        //   现在：Field 按 Class 缓存一次；直接读 long 比较，不做字符串往返、不写盘。
        val model = avatarModelGetter.apply(view) ?: return false
        if (allowOverlay.contains(model)) return true
        val midGetter = longFieldGetter.apply(model) ?: return false
        val mid = runCatching { midGetter.getLong(model) }.getOrNull() ?: return false
        if (self.isBlank()) return false
        return runCatching { mid == self.toLong() }.getOrDefault(false)
    }

    /** `LayerAvatarView` / `gdb` 的字段访问按 Class 缓存（WeakHashMap 不阻止类卸载）。 */
    private val modelFieldCache =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<Class<*>, java.lang.reflect.Field?>(),
        )

    private val longFieldCache =
        java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<Class<*>, java.lang.reflect.Field?>(),
        )

    /** 取 `LayerAvatarView#avatar`（`gdb`）模型对象。 */
    private val avatarModelGetter = object : java.util.function.Function<android.view.View, Any?> {
        override fun apply(view: android.view.View): Any? {
            val cls = view.javaClass
            val f = if (modelFieldCache.containsKey(cls)) {
                modelFieldCache[cls]
            } else {
                val found = cls.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        (it.type.simpleName == "ecc" || it.type.simpleName == "tmb" || it.type.simpleName == "gdb")
                }?.also { runCatching { it.isAccessible = true } }
                modelFieldCache[cls] = found
                found
            } ?: return null
            return runCatching { f.get(view) }.getOrNull()
        }
    }

    /** 取模型里的 mid（第一个 `long` 字段）。 */
    private val longFieldGetter = object : java.util.function.Function<Any, java.lang.reflect.Field?> {
        override fun apply(model: Any): java.lang.reflect.Field? {
            val cls = model.javaClass
            if (longFieldCache.containsKey(cls)) return longFieldCache[cls]
            val found = cls.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == java.lang.Long.TYPE
            }?.also { runCatching { it.isAccessible = true } }
            longFieldCache[cls] = found
            return found
        }
    }

    /** `isMyAvatar` 诊断计数。 */
    private val mineProbe = AtomicInteger(0)

    /** `PendantAvatarView` 钩子命中计数。 */
    private val avatarHookProbe = AtomicInteger(0)

    /** `LayerAvatarView#show` 命中计数（诊断评论区用）。 */
    private val layerShowProbe = AtomicInteger(0)

    /** `onDraw` 命中计数（诊断：确认评论/动态页的 LayerAvatarView 是否走到这里）。 */
    private val drawHookProbe = AtomicInteger(0)

    /**
     * **叠画挂件**（[installLayerDraw] 的拦截器调用）。
     *
     * 宿主在 `onDraw` 里已按图层模型画完头像与各插件，这里把配置的挂件图
     * （`roam.pendant_url`）等比缩放、居中叠画在最上层。
     *
     * 动图优先：先取 [pendantDrawables]（`ImageDecoder` 解出的 `AnimatedImageDrawable`），
     * 画出来能播动效；没有（或 API < 28）再回落到 [pendantBitmaps] 的静帧。
     *
     * 目标矩形优先取**挂件图层**（`rv01` 带 `PENDENT_LAYER` 标签）在视图里的实际绘制区
     * （`a.k`，由 `rv01.f76410c` 按 normalSize 缩放得到）；找不到或为空时回落到整个视图，
     * 保证任何情况下都能画上去。
     */
    private fun drawPendantOverlay(view: android.view.View, canvas: android.graphics.Canvas) {
        // ★★ 2026-12-14 第三轮（真机 A/B 实测）：挂件开着时首页滚动掉帧 **49.6%**，
        //   关掉同一套操作只有 **15.5%** —— 34 个百分点是这个叠画吃掉的。
        //   原因不是逻辑，是**每帧在 308×308 的头像上绘制一张 1.35MB 的动图**：
        //   `AnimatedImageDrawable` 自带 ValueAnimator，每帧 invalidate 一次，
        //   每次 draw 都在做「大图 → 小框」的采样缩放（~400µs/次）。
        //   三处改动：① 解码时就 setTargetSize 到视图尺寸（draw 变成接近 1:1 拷贝）；
        //   ② 挂件 URL / 开关按 `Prefs.generation` 缓存（原来每帧读 3 个 SP 键）；
        //   ③ 诊断计数器只在 profiling 时自增。
        val profiling = com.bilipnp.app.zygisk.ArtHookBridge.profiling
        val probe = if (profiling) drawProbe.incrementAndGet() else 0
        if (!pendantState()) {
            if (probe in 1..3) Logger.i(TAG, "pendant: overlay skip enabled=false")
            return
        }
        val url = stateUrl
        if (!url.startsWith("http")) return

        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return
        val target = pendantLayerRect(view) ?: android.graphics.Rect(0, 0, w, h)

        // 动图优先：Drawable 画出来能播动效。
        val d = pendantDrawables[url]
        if (d != null) {
            // ★ 2026-12-16 性能第四轮：非 profiling 时 probe 恒为 0，旧的 `probe <= 3`
            //   恒真 —— 挂件动画每帧 invalidate，这里就每帧打一条日志（真机 logcat 实测
            //   每 50ms 一条 `overlay draw(anim) probe=0`），Logger 每条还要做 6 次正则 +
            //   时间格式化 + logd 写入，全在主线程。改成只在 profiling 的前几次打。
            if (probe in 1..3) Logger.i(TAG, "pendant: overlay draw(anim) probe=" + probe)
            val f = fitRect(d, target)
            d.bounds = android.graphics.Rect(
                f.left.toInt(), f.top.toInt(), f.right.toInt(), f.bottom.toInt(),
            )
            d.draw(canvas)
            return
        }
        // 回落静帧。
        val bmp = pendantBitmaps[url]
        if (bmp != null) {
            if (probe in 1..5 || (probe > 0 && probe % 500 == 0)) {
                Logger.i(
                    TAG,
                    "pendant: overlay draw probe=" + probe + " view=" + w + "x" + h +
                        " target=" + target.width() + "x" + target.height() +
                        " bmp=" + bmp.width + "x" + bmp.height,
                )
            }
            canvas.drawBitmap(bmp, null, fitRect(bmp, target), pendantPaint)
            return
        }
        // 还没下下来：触发异步下载，本帧不画（下完会 post invalidate 重绘）。
        if (probe in 1..3) Logger.i(TAG, "pendant: overlay trigger load")
        waiters.add(view)
        triggerPendantLoad(url, view)
    }

    /**
     * 等这个挂件位图的视图集合。
     *
     * **根因**：
     *   动态流里头像视图是**回收复用**的，`onDraw` 只在那一次绑定后被调几次；
     *   位图下载完（几百毫秒）时，发起请求的那个 View 实例早就被回收/换绑了，
     *   `view.post { invalidate() }` 落在一个不再绘制的实例上 ⇒ 永远画不出来。
     *   改成记下所有等过这张图的视图，下载完成后**逐个** invalidate。
     */
    private val waiters = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<android.view.View, Boolean>(),
    )

    /** 下载完成后唤醒所有等图的视图。 */
    private fun wakeWaiters() {
        val list = ArrayList(waiters)
        waiters.clear()
        for (v in list) {
            runCatching { v.post { v.invalidate() } }
        }
    }

    /** 叠画调用计数（诊断用：确认 `onDraw` 钩子在动态/评论页也被调到）。 */
    private val drawProbe = AtomicInteger(0)

    // 挂件状态缓存（按配置代次失效；避免每帧读 3 个 SharedPreferences 键）----
    @Volatile private var stateGen: Long = Long.MIN_VALUE
    /** LSPosed 模式下 generation 不可靠（配置写入不经过 Prefs.write），用 1 秒 TTL 兜底。 */
    @Volatile private var stateCachedAt: Long = 0L
    /** 当前挂件图 URL（规范化后）；只有 [pendantState] 返回 true 时才有意义。 */
    @Volatile private var stateUrl: String = ""
    @Volatile private var stateEnabled: Boolean = false

    /** 挂件是否可以叠画（等价于 [enabled]），但命中缓存时不碰 SharedPreferences。 */
    private fun pendantState(): Boolean {
        val g = Prefs.generation
        // ⚠️ 同 GarbHookFeature：代次缓存只在 Zygisk 模式启用（LSPosed 的配置写入
        //   不经过 Prefs.write，代次不会变，靠它会「改了开关不刷新」）。
        if (com.bilipnp.app.zygisk.RuntimeEnv.active && g == stateGen) return stateEnabled
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - stateCachedAt < 1000L) return stateEnabled
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        val on = u.startsWith("http") && !u.contains("/bfs/face/") &&
            (Prefs.bool(K_PENDANT_ON) || Prefs.bool(K_LEGACY_ON))
        stateUrl = u
        stateEnabled = on
        stateGen = g
        stateCachedAt = now
        return on
    }

    /**
     * **抑制宿主自己的挂件层**，避免原框和我们的叠画叠在一起。
     *
     * 宿主 `LayerAvatarView#onDraw` 按图层模型绘制，挂件层的可见标志是
     * `com.bilibili.lib.avatar.layers.a#f21545c`（`onDraw` 里 `if (... aVar.f21545c ...)`
     * 才画）。把它置 false，宿主就跳过该层，只留我们的叠画。
     *
     * 图层对象分布在三处：`layers`（ArrayList&lt;a&gt;，groups 的扁平化）、
     * `groups`（ArrayList&lt;rdb&gt;，每个 rdb 有 `f75305c` = List&lt;a&gt;）、
     * `fallbackGroup`（单个 rdb）。这里把三处都扫到，逐个找标签含 `PENDENT_LAYER`
     * `a`，置其 `f21545c = false`。
     */
    /**
     * 每个 LayerAvatarView 只做一次反射搜索，结果缓存在这里。
     *
     * ★ 2026-12-14 性能事故：`onDraw` 每帧都调，而 [suppressPendantLayers] 原来
     *   **每次都要**遍历视图的全部声明字段、再对每个对象递归遍历它的 List 字段
     *   （纯反射 + HashSet 分配）。真机热点统计：`LayerAvatarView#onDraw`
     *   **我们自己 26.6ms/次**，一帧都画不完。
     *   视图的层结构与 Field 引用是稳定的，缓存成 `(layer, 可见标志 Field)` 后
     *   每帧只剩几次 `setBoolean`。
     */
    private val layerCache =
        java.util.WeakHashMap<android.view.View, List<Pair<Any, java.lang.reflect.Field>>>()

    private fun suppressPendantLayers(view: android.view.View) {
        var cached = synchronized(layerCache) { layerCache[view] }
        if (cached == null) {
            cached = scanPendantLayers(view)
            synchronized(layerCache) { layerCache[view] = cached }
        }
        for ((layer, visField) in cached) {
            runCatching { visField.setBoolean(layer, false) }
        }
    }

    /** 一次性反射搜索：找出「挂件层对象 + 它的可见标志 Field」。 */
    private fun scanPendantLayers(
        view: android.view.View,
    ): List<Pair<Any, java.lang.reflect.Field>> {
        val out = ArrayList<Pair<Any, java.lang.reflect.Field>>(4)
        runCatching {
            val seen = java.util.HashSet<Any?>()
            val queue = ArrayDeque<Any?>()
            // 视图的所有字段值都入队（List 与单个对象都收）。
            for (f in view.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                runCatching { f.isAccessible = true }
                val v = runCatching { f.get(view) }.getOrNull() ?: continue
                queue.addLast(v)
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (cur == null || !seen.add(cur)) continue
                if (cur is List<*>) {
                    for (item in cur) queue.addLast(item)
                    continue
                }
                // 对象：把它的 List 字段入队（`rdb.f75305c` 这种）。
                for (g in cur.javaClass.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(g.modifiers)) continue
                    if (!List::class.java.isAssignableFrom(g.type)) continue
                    runCatching { g.isAccessible = true }
                    val list = runCatching { g.get(cur) as? List<*> }.getOrNull() ?: continue
                    queue.addLast(list)
                }
            }
            // 队列里剩下的对象里，找带 `rv01` 的（就是 `a` 图层对象）。
            for (layer in seen) {
                if (layer == null) continue
                val rvField = layer.javaClass.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        (it.type.simpleName == "uv21" || it.type.simpleName == "kv11" || it.type.simpleName == "rv01")
                }?.also { it.isAccessible = true } ?: continue
                val rv = rvField.get(layer) ?: continue
                if (!layerIsPendant(rv)) continue
                // 可见标志：先按 9.21 的明文名 `f21545c`，再按「boolean 类型」兜底。
                val visField = layer.javaClass.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        it.type == java.lang.Boolean.TYPE && it.name == "f21545c"
                }?.also { it.isAccessible = true }
                    ?: layer.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            it.type == java.lang.Boolean.TYPE
                    }?.also { it.isAccessible = true }
                    ?: continue
                runCatching { out.add(layer to visField) }
            }
        }
        return out
    }

    /**
     * 找到视图里**挂件图层**的实际绘制矩形（`com.bilibili.lib.avatar.layers.a#k`）。
     *
     * `LayerAvatarView` 的 `layers` 是 `ArrayList<a>`，每个 `a` 持有 `rv01`（图层数据）
     * 与 `k`（已按 normalSize 缩放好的绘制矩形）。遍历找出标签含 `PENDENT_LAYER` 的那个，
     * 返回它的 `k`；找不到或矩形为空则返回 null（由调用方回落到整视图）。
     */
    /**
     * ★ 2026-12-16 性能第四轮：反射结果按 View 缓存，不再每帧重扫。
     *
     * 旧实现每次 `onDraw` 都要 `view.javaClass.declaredFields`（每次拷贝新数组）+ 遍历
     * 每个 List 字段 + 对每个 layer 再 `declaredFields.firstOrNull{ rv01 }` + 找 Rect 字段。
     * 挂件动画每帧 invalidate，这条反射链就每帧每头像跑一遍 —— 这是真机 `LayerAvatarView#onDraw`
     * 热点里除绘制外的第二大开销。层结构与 Field 引用稳定（同 [layerCache] 的前提），
     * 缓存成 `(layer 对象, Rect 字段)`，每帧只剩一次 `field.get(layer)`。
     */
    private val layerRectCache =
        java.util.WeakHashMap<android.view.View, List<Pair<Any, java.lang.reflect.Field>>>()

    private fun pendantLayerRect(view: android.view.View): android.graphics.Rect? {
        var cached = synchronized(layerRectCache) { layerRectCache[view] }
        if (cached == null) {
            cached = scanPendantRectLayers(view)
            synchronized(layerRectCache) { layerRectCache[view] = cached }
        }
        for ((layer, field) in cached) {
            val rect = runCatching { field.get(layer) as? android.graphics.Rect }.getOrNull() ?: continue
            if (rect.width() > 0 && rect.height() > 0) return rect
        }
        // 缓存的层对象失效（视图重绑后换了一批）→ 重扫一次并更新缓存。
        val fresh = scanPendantRectLayers(view)
        if (fresh.isNotEmpty()) synchronized(layerRectCache) { layerRectCache[view] = fresh }
        for ((layer, field) in fresh) {
            val rect = runCatching { field.get(layer) as? android.graphics.Rect }.getOrNull() ?: continue
            if (rect.width() > 0 && rect.height() > 0) return rect
        }
        return null
    }

    /** 一次性反射搜索：找出「挂件层对象 + 它的绘制矩形 Field」。 */
    private fun scanPendantRectLayers(
        view: android.view.View,
    ): List<Pair<Any, java.lang.reflect.Field>> {
        val out = ArrayList<Pair<Any, java.lang.reflect.Field>>(2)
        runCatching {
            // ★ 注意：`LayerAvatarView` 里 `groups`（ArrayList<rdb>）声明在 `layers`
            //   （ArrayList<a>）之前，不能只取第一个 List 字段 —— 那会拿到 `groups`，
            //   其元素 `rdb` 没有 `rv01` 字段，永远找不到挂件层。这里遍历**所有** List
            //   字段，逐个看元素里有没有 `rv01`，命中挂件层的那个才用。
            for (f in view.javaClass.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                if (!List::class.java.isAssignableFrom(f.type)) continue
                runCatching { f.isAccessible = true }
                val layers = runCatching { f.get(view) as? List<*> }.getOrNull() ?: continue
                for (layer in layers) {
                    if (layer == null) continue
                    val rvField = layer.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            (it.type.simpleName == "uv21" || it.type.simpleName == "kv11" || it.type.simpleName == "rv01")
                    }?.also { it.isAccessible = true } ?: continue
                    val rv = rvField.get(layer) ?: continue
                    if (!layerIsPendant(rv)) continue
                    val rectField = layer.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            it.type == android.graphics.Rect::class.java
                    }?.also { it.isAccessible = true } ?: continue
                    out.add(layer to rectField)
                }
            }
        }
        return out
    }

    /** 把位图**等比缩放、居中**放进目标矩形（contain），返回绘制用的目标 RectF。 */
    private fun fitRect(bmp: android.graphics.Bitmap, target: android.graphics.Rect): android.graphics.RectF =
        fitRect(bmp.width, bmp.height, target)

    /** 把 Drawable**等比缩放、居中**放进目标矩形（contain），返回绘制用的目标 RectF。 */
    private fun fitRect(
        d: android.graphics.drawable.Drawable,
        target: android.graphics.Rect,
    ): android.graphics.RectF =
        fitRect(d.intrinsicWidth, d.intrinsicHeight, target)

    /** 按源宽高**等比缩放、居中**放进目标矩形（contain），返回绘制用的目标 RectF。 */
    private fun fitRect(sw: Int, sh: Int, target: android.graphics.Rect): android.graphics.RectF {
        val bw = sw.toFloat()
        val bh = sh.toFloat()
        val tw = target.width().toFloat()
        val th = target.height().toFloat()
        val scale = if (bw > 0f && bh > 0f) minOf(tw / bw, th / bh) else 1f
        val dw = bw * scale
        val dh = bh * scale
        val left = target.left + (tw - dw) / 2f
        val top = target.top + (th - dh) / 2f
        return android.graphics.RectF(left, top, left + dw, top + dh)
    }

    /**
     * 异步下载挂件素材并缓存，下完 `post { invalidate() }` 触发重绘。
     *
     * 用 `putIfAbsent` 去重：`onDraw` 每帧都可能触发，同一 URL 只下一次。
     * 请求头带 UA + Referer，与「保存到相册」同一套 —— 裸 `openStream()` 会被图床拒。
     *
     * **先下原始字节**，再解码：API 28+ 用 `ImageDecoder.decodeDrawable` 解动图
     * （`AnimatedImageDrawable`，能播动效）；解不出来或 API < 28 再回落 `BitmapFactory` 静帧。
     */
    private fun triggerPendantLoad(url: String, view: android.view.View) {
        // `putIfAbsent` 返回旧值（非 null）说明已在下载中，直接返回；返回 null 说明本帧抢到下载权。
        if (pendantLoading.putIfAbsent(url, true) != null) return
        Thread {
            val bytes = runCatching {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    setRequestProperty("Referer", "https://www.bilibili.com/")
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            pendantLoading.remove(url)
            if (bytes == null || bytes.isEmpty()) {
                Logger.w(TAG, "pendant: layer load failed url=" + url.take(80))
                return@Thread
            }

            // 动图优先：ImageDecoder 解 Drawable（API 28+）。
            // ★ 2026-12-14：按**视图尺寸**解码（setTargetSize），别把 1000px 的动图
            //   每帧在 308px 的头像上采样缩放 —— 那是 400µs/帧的来源。
            val side = maxOf(view.width, view.height).let {
                if (it > 0) it.coerceIn(64, 768) else 320
            }
            val drawable = decodeDrawable(bytes, side)
            if (drawable != null) {
                pendantDrawables[url] = drawable
                startAnimated(drawable, view)
                Logger.i(TAG, "pendant: layer loaded(anim) " + bytes.size + "B side=" + side)
                wakeWaiters()
                return@Thread
            }

            // 回落静帧。
            val bmp = runCatching {
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                pendantBitmaps[url] = bmp
                Logger.i(TAG, "pendant: layer loaded(still) " + bmp.width + "x" + bmp.height)
                wakeWaiters()
            } else {
                Logger.w(TAG, "pendant: layer decode failed url=" + url.take(80))
            }
        }.apply {
            isDaemon = true
            name = "roam-pendant-load"
        }.start()
    }

    /**
     * API 28+ 用 `ImageDecoder` 把字节解成 Drawable。
     *
     * 动图 WebP/GIF/APNG 会解出 `AnimatedImageDrawable`（能播动效），静态图解出普通 Drawable。
     * API < 28 或解失败返回 null，由调用方回落 `BitmapFactory` 静帧。
     */
    private fun decodeDrawable(
        bytes: ByteArray,
        sidePx: Int = 0,
    ): android.graphics.drawable.Drawable? {
        if (android.os.Build.VERSION.SDK_INT < 28) return null
        // `ImageDecoder.Source` 的 stub 不暴露 `close()`，且字节数组源是短生命周期，
        // 解码完即由 GC 回收，这里直接解码不显式关闭。
        return runCatching {
            android.graphics.ImageDecoder.decodeDrawable(
                android.graphics.ImageDecoder.createSource(bytes),
            ) { decoder, info, _ ->
                // ★ 2026-12-14：解码期缩放。动图每帧都要绘制，原图（常见 1000px+）
                //   在 308px 头像上做 bilinear 采样，单次 draw 实测约 400µs；
                //   缩到目标尺寸后每帧接近 1:1 拷贝。内存也按平方级下降。
                if (sidePx > 0) {
                    val w = info.size.width
                    val h = info.size.height
                    val longest = maxOf(w, h)
                    if (longest > sidePx) {
                        val scale = sidePx.toFloat() / longest
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }
        }.getOrNull()
    }

    /**
     * 启动动图并挂上回调，让视图每帧重绘以推进动画。
     *
     * `AnimatedImageDrawable` 内部用 `ValueAnimator` 驱动，每帧调 `invalidateSelf()`，
     * 经 [android.graphics.drawable.Drawable.Callback] 转成 `view.postInvalidateOnAnimation()`，
     * 视图才会持续重绘、动画才走得动。
     */
    private fun startAnimated(d: android.graphics.drawable.Drawable, view: android.view.View) {
        if (d !is android.graphics.drawable.Animatable) return
        runCatching { d.start() }
        d.callback = object : android.graphics.drawable.Drawable.Callback {
            override fun invalidateDrawable(drawable: android.graphics.drawable.Drawable) {
                view.postInvalidateOnAnimation()
            }

            override fun scheduleDrawable(
                drawable: android.graphics.drawable.Drawable,
                who: Runnable,
                what: Long,
            ) {
                view.postDelayed(who, what)
            }

            override fun unscheduleDrawable(
                drawable: android.graphics.drawable.Drawable,
                who: Runnable,
            ) {
                view.removeCallbacks(who)
            }
        }
    }

    private fun rewriteLayerModel(model: Any) {
        // ★ 诊断钩（2026-12-07 起不再负责换图）：确认 `show()` 真的被调到、模型里到底有没有
        //   图层、有没有 `PENDENT_LAYER` 标签。换图本身改由 [installLayerDraw] 的 `onDraw`
        //   叠画完成，这里只统计「模型里有几个挂件图层」用于日志核对。
        val on = enabled()
        val url = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        val n = hitCount.incrementAndGet()
        if (n <= 8 || n % 200 == 0) {
            Logger.i(
                TAG,
                "pendant: layer show() called enabled=$on urlLen=" + url.length +
                    " model=" + model.javaClass.name,
            )
        }
        if (!on) return
        if (!url.startsWith("http")) return

        // ★ 2026-12-07：本钩只保留**诊断**——统计模型里有几个挂件图层。
        //   换图本身改由 `onDraw` 叠画完成（见 [drawPendantOverlay]），不再尝试改图层资源 URL：
        //   挂件图层的 `bo8.a`（fst0）是空占位，且 `defpackage.k0x2` 的 Class 在 LSPosed 下拿不到。
        val gdbCls = model.javaClass
        // gdb 里按类型找：List 字段 = layers，zv01 字段 = fallback
        val layersField = gdbCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
        }?.also { runCatching { it.isAccessible = true } }
        val fallbackField = gdbCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                (it.type.simpleName == "cw21" || it.type.simpleName == "dnb" || it.type.simpleName == "zv01")
        }?.also { runCatching { it.isAccessible = true } }

        var groups = 0
        var layers = 0
        var pendantLayers = 0
        runCatching {
            val groupsList = layersField?.get(model) as? List<*> ?: emptyList<Any?>()
            for (g in groupsList) {
                if (g == null) continue
                groups++
                walkLayerGroup(g) { total, pd -> layers += total; pendantLayers += pd }
            }
            val fb = fallbackField?.get(model)
            if (fb != null) {
                groups++
                walkLayerGroup(fb) { total, pd -> layers += total; pendantLayers += pd }
            }
        }
        if (n <= 8 || n % 200 == 0) {
            Logger.i(
                TAG,
                "pendant: layer scan groups=$groups layers=$layers pendant=$pendantLayers",
            )
        }
    }

    /** 遍历一个 `zv01` 图层组，统计挂件图层个数（仅诊断，不做替换）。 */
    private fun walkLayerGroup(
        group: Any,
        onCount: (total: Int, pendant: Int) -> Unit,
    ) {
        var total = 0
        var pendant = 0
        val zvCls = group.javaClass
        val layersField = zvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
        }?.also { runCatching { it.isAccessible = true } } ?: return
        val list = runCatching { layersField.get(group) as? List<*> }.getOrNull() ?: return

        for (layer in list) {
            if (layer == null) continue
            total++
            if (layerIsPendant(layer)) pendant++
        }
        onCount(total, pendant)
    }

    /** 该图层是不是挂件层：`tv01.tags` 里含 `"PENDENT_LAYER"`。 */
    private fun layerIsPendant(layer: Any): Boolean {
        val rvCls = layer.javaClass
        // rv01：config 字段类型是 tv01（LinkedHashMap 的 tags 是 Map）
        val configField = rvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                (it.type.simpleName == "wv21" || it.type.simpleName == "nv11" || it.type.simpleName == "tv01")
        }?.also { runCatching { it.isAccessible = true } } ?: return false
        val tv01 = runCatching { configField.get(layer) }.getOrNull() ?: return false
        // tv01：tags 字段是 Map
        // ★ 注意：声明类型是 `LinkedHashMap<String, LayerTagConfig>`，擦除后是
        //   `java.util.LinkedHashMap`，**不等于** `Map::class.java`。
        //   旧实现用 `==` 比较，永远不匹配 → 标签永远查不到 → `pendant=0`，
        //   表现就是「模型里明明有挂件层，扫描却全 0」。这里用 `isAssignableFrom`。
        val tagsField = tv01.javaClass.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                Map::class.java.isAssignableFrom(it.type)
        }?.also { runCatching { it.isAccessible = true } } ?: return false
        val tags = runCatching { tagsField.get(tv01) as? Map<*, *> }.getOrNull() ?: return false
        return tags.keys.any { it == LAYER_TAG_PENDANT }
    }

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
    private fun buildPlan(paramCls: Class<*>): Plan {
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

        return Plan(urlFields.toList(), formField, smallFlag, autoPlay)
    }

    /**
     * 把 ShowParam 里的挂件字段换成配置的挂件图，并把形态拉成 2（见类注释）。
     *
     * ★ 2026-12-30 起**不再被调用**：9.21+ 的 `PendantAvatarFrameLayout` 只用于信息流里别人的头像
     *   （ShowParams 无 mid，无法判归属），无条件改写会把我的头像框套到每个 UP 头像上。
     *   保留此函数仅作 7.4 旧布局的参考实现。
     */
    @Suppress("unused")
    private fun rewrite(param: Any) {
        val p = plan ?: return
        if (!enabled()) {
            if (missCount.incrementAndGet() % 400 == 1) {
                Logger.i(
                    TAG,
                    "pendant: skip enabled=false url.len=" + Prefs.string(K_PENDANT_URL).length +
                        " on=" + Prefs.bool(K_PENDANT_ON) + "/" + Prefs.bool(K_LEGACY_ON),
                )
            }
            return
        }
        val url = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        if (!url.startsWith("http")) return

        var replaced = 0
        for (f in p.urlFields) {
            val old = runCatching { f.get(param) as? String }.getOrNull()
            if (old == url) {
                replaced++
                continue
            }
            // 头像字段永不动：宿主给的头像可能是 /bfs/face/…、avatar… 或 /bfs/user/…
            if (old != null && isAvatarUrl(old)) continue
            if (runCatching { f.set(param, url) }.isSuccess) replaced++
        }
        if (replaced == 0) return

        var oldForm = -1
        val formField = p.formField
        if (formField != null) {
            oldForm = runCatching { formField.getInt(param) }.getOrDefault(-1)
            // A() 只在 o == 2 渲染大挂件；1/3 都会把 b 隐藏
            if (oldForm != 2) runCatching { formField.setInt(param, 2) }
        }
        if (p.smallFlag != null && oldForm == 2) {
            runCatching { p.smallFlag.set(param, true) }
        }
        // 动态挂件（APNG/GIF）素材要 autoPlayPendantAnimation=true 才会播；
        // 静态素材开这个开关没有副作用。
        p.autoPlay?.let { runCatching { it.set(param, true) } }

        if (hitCount.incrementAndGet() <= 5 || hitCount.get() % 300 == 0) {
            Logger.i(
                TAG,
                "pendant: hit form=$oldForm->2 fields=$replaced img=" + url.take(96),
            )
        }
    }

    /** 头像 URL 判定（挂件图通常在 `/bfs/garb/…`，不能因为含 avatar 就误判）。 */
    private fun isAvatarUrl(v: String): Boolean {
        val l = v.lowercase()
        if (l.contains("/garb/")) return false
        return l.contains("/bfs/face") || l.contains("/face/") ||
            l.contains("/bfs/user") || l.contains("avatar")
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