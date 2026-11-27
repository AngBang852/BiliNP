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
    private const val AVATAR_PARAM = "com.bilibili.lib.avatar.a"
    private const val SIG_AVATAR = "roam.pendant(PendantAvatarView#z)"

    private const val LAYOUT = "tv.danmaku.bili.widget.PendantAvatarFrameLayout"
    private const val SHOW_PARAM = "tv.danmaku.bili.widget.PendantAvatarFrameLayout\$a"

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

    fun enabled(): Boolean {
        val u = GarbImageKeys.normalize(Prefs.string(K_PENDANT_URL))
        // `/bfs/face/…` 是所有套装共用的默认头像（旧版本误当挂件图写进来过），
        // 这种值渲染出来就是"一张脸"而不是头像框，直接判为无效。
        return u.startsWith("http") && !u.contains("/bfs/face/") &&
            (Prefs.bool(K_PENDANT_ON) || Prefs.bool(K_LEGACY_ON))
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(LAYOUT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $LAYOUT")
            return
        }
        val paramCls = runCatching { Class.forName(SHOW_PARAM, false, cl) }.getOrNull()
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "w" && it.parameterCount == 1 && it.parameterTypes[0] == paramCls
            }
        }.getOrNull()
        if (paramCls == null || m == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "method not found: w(ShowParam)")
            Logger.w(TAG, "pendant: setter not found")
            return
        }

        val p = buildPlan(paramCls)
        plan = p
        Logger.i(
            TAG,
            "pendant: plan fields=" + p.urlFields.joinToString(",") { it.name } +
                " form=" + (p.formField?.name ?: "-") +
                " small=" + (p.smallFlag?.name ?: "-"),
        )

        val ok = runCatching {
            xp.hook(m)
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
            if (ok) "armed on $LAYOUT#w (url=" + p.urlFields.joinToString(",") { it.name } +
                " form=" + (p.formField?.name ?: "-") + ")" else "hook() failed",
        )
        Logger.i(TAG, "pendant: armed=" + ok + " fields=" + p.urlFields.size)

        installAvatarView(xp, cl)
    }

    /**
     * **通用头像视图入口**（见 [SIG_AVATAR] 的说明）。
     *
     * 「我的」页 / 评论区 / 更多位置都走 `PendantAvatarView#z(AvatarShowParam)`，
     * 只换 `pendantImgUrl` 一个字段就够（`s()` 判定非空即渲染）。
     */
    private fun installAvatarView(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(AVATAR_VIEW, false, cl) }.getOrNull()
        val paramCls = runCatching { Class.forName(AVATAR_PARAM, false, cl) }.getOrNull()
        if (cls == null || paramCls == null) {
            HookRegistry.register(F, SITE, SIG_AVATAR, false, false, "class not found: $AVATAR_VIEW")
            Logger.w(TAG, "pendant: avatar view class not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "z" && it.parameterCount == 1 && it.parameterTypes[0] == paramCls
            }
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE, SIG_AVATAR, false, false, "method not found: z(ShowParam)")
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
        Logger.i(TAG, "pendant: avatar plan field=" + pendantField.name + " strings=" + strings.size)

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
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG_AVATAR, true, ok,
            if (ok) "armed on $AVATAR_VIEW#z (field=" + pendantField.name + ")" else "hook() failed",
        )
        Logger.i(TAG, "pendant: avatar armed=" + ok + " field=" + pendantField.name)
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

    /** 定位字段：先按混淆名，再按类型兜底（见类注释的字段表）。 */
    private fun buildPlan(paramCls: Class<*>): Plan {
        val fields = paramCls.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { runCatching { it.isAccessible = true } }
        val byName = fields.associateBy { it.name }

        val urlFields = LinkedHashSet<Field>()
        byName["b"]?.takeIf { it.type == String::class.java }?.let { urlFields.add(it) }
        byName["f"]?.takeIf { it.type == String::class.java }?.let { urlFields.add(it) }
        if (urlFields.isEmpty()) {
            // 名字对不上：所有 String 字段里除头像（a）之外的都当候选
            for (f in fields) {
                if (f.type != String::class.java) continue
                if (f.name == "a") continue
                urlFields.add(f)
            }
        }

        val formField = fields.firstOrNull { it.type == Int::class.javaPrimitiveType }
            ?: byName["o"]?.takeIf { it.type == Integer::class.java }

        // g 是「小挂件是否显示」，同名字段还有 h（动图播放）/ l / m / n —— 不做类型猜测，
        // 名字对不上就当没有（宁可不显示小挂件，也不能误开 h 把静态图当动图播）。
        val smallFlag = byName["g"]?.takeIf {
            it.type == java.lang.Boolean::class.java || it.type == java.lang.Boolean.TYPE
        }
        // h = autoPlayPendantAnimation（动态挂件素材要开着才会播）
        val autoPlay = byName["h"]?.takeIf {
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