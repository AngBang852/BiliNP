package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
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
 * ## 旧实现为什么「应用后没变化」（2026-11-13 用户反馈）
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
     * - `tv.danmaku.bili.ui.main2.mine.widgets.MineAvatarFrameLayout`（我的页，extends PendantAvatarView）
     * - `com.bilibili.app.comm.comment2.phoenix.view.CommentAvatarFrameLayout`（评论区，同上）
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
    /** 挂件图层标签键（`ConfigKey.Pendant.getKey()`，宿主拼写 PENDENT）。 */
    private const val LAYER_TAG_PENDANT = "PENDENT_LAYER"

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

    /** 安装时的宿主 ClassLoader（供钩子内反射加载模型类用）。 */
    @Volatile
    private var installLoader: ClassLoader? = null

    /**
     * 缓存的 `defpackage.k0x2` Class。
     *
     * LSPosed 下模块的 ClassLoader **看不到**宿主已加载的类，
     * `Class.forName("defpackage.k0x2")` 实测全部 ClassNotFoundException。
     * 但 `k0x2` 在进程里确实已加载（图层渲染时用过）。所以改为**从宿主对象上取类**：
     * 安装时先试探性构造一个 `LayerAvatarView` 的临时实例不现实，
     * 改成**在钩子触发时从模型里扫一个现成 `k0x2` 实例借类**，缓存到这个字段。
     */
    @Volatile
    private var k0x2Cls: Class<*>? = null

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

    /** 幂等守卫：早装 / 晚装只装一次（见 [install] 里的说明）。 */
    private val installGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    fun enabled(): Boolean {
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        // `/bfs/face/…` 是所有套装共用的默认头像（旧版本误当挂件图写进来过），
        // 这种值渲染出来就是"一张脸"而不是头像框，直接判为无效。
        return u.startsWith("http") && !u.contains("/bfs/face/") &&
            (Prefs.bool(K_PENDANT_ON) || Prefs.bool(K_LEGACY_ON))
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        // ★ 2026-12-06：早装（entry-only 的 onPackageLoaded）+ 晚装（RoamFeature）会各调一次，
        //   没有守卫就会把同一个 ArtMethod 挂两遍，触发 `DUPLICATE hook id=roam.151…`
        //   并被 HookRegistry 丢弃登记（报告里看不出真实状态）。
        if (!installGuard.compareAndSet(false, true)) {
            Logger.i(TAG, "pendant: install() re-entered, skipped")
            return
        }
        installLoader = cl
        // k0x2 的 Class 不在安装期拿（宿主类此时可能还没加载），
        // 改在钩子触发时从模型里扫描现成实例借类（见 [scanForK0x2Class]）。

        val cls = runCatching { Class.forName(LAYOUT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $LAYOUT")
            return
        }
        // ---- 先找 9.21 锚点（show + ShowParams），再回落 7.4 的 w + $a ----------------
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val param = chain.getArg(0)
                    if (param != null) {
                        runCatching { rewrite(param) }
                            .onFailure { Logger.w(TAG, "pendant: rewrite failed ${it.javaClass.simpleName}") }
                    }
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            if (ok) "armed on $LAYOUT#$methodName(" + paramCls.simpleName + ")" +
                " url=" + p.urlFields.joinToString(",") { it.name } +
                " form=" + (p.formField?.name ?: "-") else "hook() failed",
        )
        Logger.i(TAG, "pendant: armed=" + ok + " fields=" + p.urlFields.size)

        installAvatarView(xp, cl)
        installLayerAvatar(xp, cl)
    }

    /**
     * **通用头像视图入口**（见 [SIG_AVATAR] 的说明）。
     *
     * 「我的」页 / 评论区 / 更多位置都走 `PendantAvatarView#show(AvatarShowParam)`，
     * 只换 `pendantImgUrl` 一个字段就够（`hasPendant()` 判定非空即渲染）。
     *
     * ★ 2026-12-06 9.21 实证（`jadx --single-class` `host921/base.apk`）：
     * - 方法：7.4 是混淆的 `z(a)`，9.21 是明文 **`show(AvatarShowParam)`**（`setAvatarShowParam` 是 protected，钩不到）；
     * - 参数类：7.4 `com.bilibili.lib.avatar.a`，9.21 **`com.bilibili.lib.avatar.AvatarShowParam`**；
     * - 挂件图字段：两代都是 **`c`**（`getPendantImgUrl()` 返回的就是它）；
     * - 挂件动图开关：`i`（`getAutoPlayPendantAnimation()`）。
     */
    private fun installAvatarView(xp: XposedInterface, cl: ClassLoader) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_AVATAR))
                .intercept { chain ->
                    val param = chain.getArg(0)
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
                        val view = chain.thisObject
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
    private fun installLayerAvatar(xp: XposedInterface, cl: ClassLoader) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_LAYER))
                .intercept { chain ->
                    val model = chain.getArg(0)
                    if (model != null) {
                        runCatching { rewriteLayerModel(model) }
                            .onFailure { Logger.w(TAG, "pendant: layer rewrite failed ${it.javaClass.simpleName}") }
                    }
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_LAYER, true, ok,
            if (ok) "armed on $LAYER_VIEW#show(gdb,Map)" else "hook() failed",
        )
        Logger.i(TAG, "pendant: layer armed=" + ok)
    }

    /**
     * 遍历 `gdb` 图层模型，把**挂件图层**（标签含 `PENDENT_LAYER`）的图片 URL
     * 换成配置里的挂件 URL。
     *
     * 模型结构（`defpackage` 下的 Kotlin 数据类，字段都是 `public final`，
     * 运行时用 `setAccessible(true)` 可以写）：
     * ```
     * gdb  →  List<zv01> layers  +  zv01 fallbackLayers
     * zv01 →  List<rv01> layers
     * rv01 →  tv01 config  +  gw01 resource
     * tv01 →  Map<String, LayerTagConfig> tags   ← 含 "PENDENT_LAYER" 的就是挂件层
     * gw01 →  rvu0(fst0) / bo8(fst0) / jo90 / …   ← 挂件图是 rvu0 → k0x2(url)
     * ```
     */
    /**
     * 从模型里扫描一个现成的 `defpackage.k0x2` 实例，缓存其 Class。
     *
     * LSPosed 下模块 loader 看不到宿主已加载的类，`Class.forName` 三种方式全部失败；
     * 但图层渲染时 `k0x2` 必然被构造过（挂件图层 `bo8.a` 或头像图层的 `rvu0.a`），
     * 所以**从模型对象上借类**是唯一可靠路径。
     */
    private fun scanForK0x2Class(model: Any) {
        if (k0x2Cls != null) return
        runCatching {
            // gdb.layers（List<zv01>）+ gdb.fallback（zv01）
            val layersField = model.javaClass.declaredFields.firstOrNull {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
            }?.also { it.isAccessible = true }
            val groups = (layersField?.get(model) as? List<*>)?.plus(
                model.javaClass.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type.simpleName == "zv01"
                }?.get(model),
            ) ?: return@runCatching

            for (g in groups) {
                if (g == null) continue
                // zv01.layers（List<rv01>）
                val rvList = (g.javaClass.declaredFields.firstOrNull {
                    !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
                }?.also { it.isAccessible = true }?.get(g)) as? List<*> ?: continue
                for (rv in rvList) {
                    if (rv == null) continue
                    // rv01.resource（gw01）→ fst0 字段
                    val resField = rv.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type.simpleName == "gw01"
                    }?.also { it.isAccessible = true } ?: continue
                    val res = resField.get(rv) ?: continue
                    val fst0Field = res.javaClass.declaredFields.firstOrNull {
                        !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type.simpleName == "fst0"
                    }?.also { it.isAccessible = true } ?: continue
                    val fst0 = fst0Field.get(res) ?: continue
                    if (fst0.javaClass.name == "defpackage.k0x2") {
                        k0x2Cls = fst0.javaClass
                        Logger.i(TAG, "pendant: layer borrowed k0x2 class from model scan")
                        return@runCatching
                    }
                }
            }
        }
    }

    private fun rewriteLayerModel(model: Any) {
        // ★ 2026-12-06 诊断：先确认 `show()` 真的被调到、模型里到底有没有图层、
        //   有没有 `PENDENT_LAYER` 标签 —— 「钩子 armed 但没有 layer hit」有两种可能：
        //   ① 我的页压根没走 `show()`；② 走了但模型里没有挂件图层（用户没戴官方挂件）。
        //   两种的修法完全不同（前者换入口 / 后者要**注入**图层），必须先分清。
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

        // ★ 2026-12-07：先从模型里扫一个现成的 k0x2 实例借类，缓存到 [k0x2Cls]。
        //   LSPosed 下模块 loader 看不到宿主已加载的类，`Class.forName` 全部失败；
        //   但挂件/头像图层渲染时 `k0x2` 必然被构造过，从模型对象上取类是唯一可靠路径。
        scanForK0x2Class(model)

        val gdbCls = model.javaClass
        // gdb 里按类型找：List 字段 = layers，zv01 字段 = fallback
        val layersField = gdbCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
        }?.also { runCatching { it.isAccessible = true } }
        val fallbackField = gdbCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.type.simpleName == "zv01"
        }?.also { runCatching { it.isAccessible = true } }

        var replaced = 0
        var groups = 0
        var layers = 0
        var pendantLayers = 0
        runCatching {
            val groupsList = layersField?.get(model) as? List<*> ?: emptyList<Any?>()
            for (g in groupsList) {
                if (g == null) continue
                groups++
                val r = walkLayerGroup(g, url) { total, pd -> layers += total; pendantLayers += pd }
                replaced += r
            }
            val fb = fallbackField?.get(model)
            if (fb != null) {
                groups++
                val r = walkLayerGroup(fb, url) { total, pd -> layers += total; pendantLayers += pd }
                replaced += r
            }
        }
        if (n <= 8 || n % 200 == 0 || replaced > 0) {
            Logger.i(
                TAG,
                "pendant: layer scan groups=$groups layers=$layers pendant=$pendantLayers replaced=$replaced",
            )
        }
    }

    /** 遍历一个 `zv01` 图层组，找到挂件图层并换 URL；返回替换个数。 */
    private fun walkLayerGroup(
        group: Any,
        url: String,
        onCount: (total: Int, pendant: Int) -> Unit,
    ): Int {
        var n = 0
        var total = 0
        var pendant = 0
        val zvCls = group.javaClass
        val layersField = zvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
        }?.also { runCatching { it.isAccessible = true } } ?: return 0
        val list = runCatching { layersField.get(group) as? List<*> }.getOrNull() ?: return 0

        for (layer in list) {
            if (layer == null) continue
            total++
            if (!layerIsPendant(layer)) continue
            pendant++
            if (replaceResourceUrl(layer, url)) n++
        }
        onCount(total, pendant)
        return n
    }

    /** 该图层是不是挂件层：`tv01.tags` 里含 `"PENDENT_LAYER"`。 */
    private fun layerIsPendant(layer: Any): Boolean {
        val rvCls = layer.javaClass
        // rv01：config 字段类型是 tv01（LinkedHashMap 的 tags 是 Map）
        val configField = rvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.type.simpleName == "tv01"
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

    /**
     * 把图层资源里的图片 URL 换成 [url]。
     *
     * **核心难点：`k0x2` 的字段全是 `final`（`a`/`b`/`c`），`bo8.a` 也是 `final`**。
     * Android 上对 `final` 字段 `Field.set` 会抛 `IllegalAccessException`（即使
     * `setAccessible(true)`），所以「原地改 URL」这条路必然失败（日志实证：
     * `deep enter cls=k0x2` 但 `replaced=0`，`field` 行根本没打出来）。
     *
     * 唯一可行的做法是**构造一个全新的 `k0x2`，整体替换 `bo8.a`**：
     * `new k0x2(url, "widget-layer-avatar", LocalSourceEnum.Invalid)`。
     * `bo8.a` 是非静态 final，`setAccessible(true)` 后 `Field.set` 可以写入
     * （Android 只禁止写 **static** final，非静态 final 可写）。
     *
     * 两条路径：
     * 1. `fst0` 为 null 或不是 `k0x2` → 构造新 `k0x2` 注入；
     * 2. `fst0` 已是 `k0x2` → 同样构造新 `k0x2` 整体替换（不能原地改 final 字段）。
     */
    private fun replaceResourceUrl(layer: Any, url: String): Boolean {
        val rvCls = layer.javaClass
        val resourceField = rvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.type.simpleName == "gw01"
        }?.also { runCatching { it.isAccessible = true } } ?: return false
        val resource = runCatching { resourceField.get(layer) }.getOrNull() ?: return false

        // 资源对象里唯一的 fst0 字段（`bo8.a` / `rvu0.a`）
        val fst0Field = resource.javaClass.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                it.type.simpleName == "fst0"
        }?.also { runCatching { it.isAccessible = true } } ?: return false

        // ★ 拿 k0x2 类，优先用 [rewriteLayerModel] 里从模型扫到并缓存的 [k0x2Cls]。
        //   LSPosed 下模块 loader 看不到宿主已加载的类，`Class.forName` 全部失败；
        //   缓存的类是从宿主对象上借来的，绝对可靠。
        val localK0x2Cls: Class<*>? = k0x2Cls
            ?: runCatching { Class.forName("defpackage.k0x2") }.getOrNull()
            ?: runCatching { fst0Field.get(resource) }.getOrNull()
                ?.takeIf { it.javaClass.name == "defpackage.k0x2" }?.javaClass
        if (localK0x2Cls == null) {
            Logger.w(TAG, "pendant: layer k0x2 class still not found cls=" + resource.javaClass.name)
            return false
        }

        // 构造全新的 k0x2（带我们配置的 URL），用这个现成类反射构造
        val fresh = newUrlResource(url, localK0x2Cls)
        if (fresh == null) {
            Logger.w(TAG, "pendant: layer newUrlResource failed cls=" + resource.javaClass.name)
            return false
        }
        // 整体替换 fst0 字段（非静态 final，setAccessible 后可写）
        if (runCatching { fst0Field.set(resource, fresh) }.isSuccess) {
            Logger.i(
                TAG,
                "pendant: layer swapped " + resource.javaClass.name + " fst0 -> new k0x2(" +
                    url.take(60) + ")",
            )
            return true
        }
        Logger.w(
            TAG,
            "pendant: layer swap fst0 failed on " + resource.javaClass.name + " (final?)",
        )
        return false
    }

    /**
     * 反射构造 `defpackage.k0x2(url, style, LocalSourceEnum.Invalid)`。
     *
     * [k0x2Cls] 是**从现有 fst0 值上取到的类**（运行时 `Class.forName("defpackage.k0x2")`
     * 实测 ClassNotFoundException，宿主 loader 在运行时可能找不到该类）。
     * 用现成类构造，其内部引用的 `LocalSourceEnum` 也能从它的类加载器解析到。
     */
    private fun newUrlResource(url: String, k0x2Cls: Class<*>): Any? {
        val localEnumCls = runCatching {
            // k0x2 的构造器签名里第三个参是 LocalSourceEnum，
            // 直接从 k0x2Cls 的构造器参数类型里拿，避免再 Class.forName。
            k0x2Cls.declaredConstructors.firstOrNull {
                it.parameterCount == 3 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == String::class.java
            }?.parameterTypes[2]
        }.onFailure {
            Logger.w(TAG, "pendant: layer find LocalSourceEnum type failed: ${it.javaClass.simpleName}")
            return null
        }.getOrNull()

        if (localEnumCls == null || !localEnumCls.isEnum) {
            Logger.w(TAG, "pendant: layer LocalSourceEnum type not enum: " + (localEnumCls?.name ?: "null"))
            return null
        }

        val invalid = runCatching { localEnumCls.getField("Invalid").get(null) }.getOrNull()
            ?: runCatching { localEnumCls.getEnumConstants()?.firstOrNull() }.getOrNull()
        if (invalid == null) {
            Logger.w(TAG, "pendant: layer LocalSourceEnum.Invalid not found")
            return null
        }

        val ctor = runCatching {
            k0x2Cls.getConstructor(String::class.java, String::class.java, localEnumCls)
        }.onFailure {
            Logger.w(TAG, "pendant: layer k0x2 ctor failed: ${it.javaClass.simpleName}")
            return null
        }.getOrNull() ?: return null

        return runCatching {
            // style 用宿主默认值 `widget-layer-avatar`（与 lc82.c() 的合成构造器一致）
            ctor.newInstance(url, "widget-layer-avatar", invalid)
        }.onFailure {
            Logger.w(TAG, "pendant: layer k0x2.newInstance failed: ${it.javaClass.simpleName}")
            null
        }.getOrNull()
    }

    /**
     * 递归在 [obj]（及其最多 [maxDepth] 层内层对象）里，把**看起来像图片地址**的
     * String 字段改成 [url]。
     *
     * 挂件资源 `rvu0.a` 的声明类型是**接口** `fst0`（实际是 `k0x2`），
     * 所以这里**不能**因为「字段类型是接口」就跳过 —— 否则永远钻不进 `k0x2`，
     * URL 改不了，表现就是 `pendant=2` 但 `replaced=0`。
     * 判据改为：字段值是普通对象（非 primitive、非数组）就继续往里钻。
     */
    private fun setUrlDeep(obj: Any, url: String, depth: Int): Boolean {
        if (obj == null || depth > 2) return false
        val cls = obj.javaClass
        // ★ 2026-12-07 诊断：入口先打一行，确认 setUrlDeep 真的被调、钻到了哪一层。
        Logger.i(
            TAG,
            "pendant: layer deep enter cls=" + cls.name + " depth=" + depth +
                " fields=" + cls.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                    .joinToString(",") { it.name + ":" + it.type.simpleName },
        )
        // 只处理宿主模型类（`defpackage` 或 `com.bilibili.lib.avatar`），
        // 避免误改 String/Integer 等基础包装里的内容。
        if (!cls.name.startsWith("defpackage.") && !cls.name.startsWith("com.bilibili.lib.avatar")) {
            return false
        }
        for (f in cls.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            runCatching { f.isAccessible = true }
            if (f.type == String::class.java) {
                val old = runCatching { f.get(obj) as? String }.getOrNull()
                // ★ 2026-12-07 诊断：打印每个 String 字段的旧值，看清是空占位还是真实 URL。
                Logger.i(
                    TAG,
                    "pendant: layer field cls=" + cls.name + " name=" + f.name +
                        " depth=" + depth + " old=" + (old?.take(60) ?: "null") +
                        " urlLike=" + (old != null && looksLikeImageUrl(old)),
                )
                // 只改「当前是图片地址」的字段，避免把 style / groupId 之类的字符串也覆盖掉
                if (old != null && looksLikeImageUrl(old)) {
                    if (runCatching { f.set(obj, url) }.isSuccess) return true
                }
            } else if (depth < 2 && !f.type.isPrimitive && !f.type.isArray) {
                val inner = runCatching { f.get(obj) }.getOrNull()
                // ★ 允许接口类型的字段（`fst0` 是接口，实际值是 `k0x2`）：
                //   只要拿到的对象不是基础包装类，就继续往里钻。
                if (inner != null && setUrlDeep(inner, url, depth + 1)) return true
            }
        }
        return false
    }

    /** 看起来像图片地址：http 开头，或带 bfs 目录（B 站素材）。 */
    private fun looksLikeImageUrl(v: String): Boolean {
        if (v.startsWith("http")) return true
        val l = v.lowercase()
        return l.contains("/bfs/") || l.contains("hdslb") || l.contains("bilivideo")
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

    /** 把 ShowParam 里的挂件字段换成配置的挂件图，并把形态拉成 2（见类注释）。 */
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