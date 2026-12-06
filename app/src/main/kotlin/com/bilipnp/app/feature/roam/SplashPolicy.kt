package com.bilipnp.app.feature.roam

/**
 * 启动图 / 启动 Logo 四项（清单行 225–228）的纯策略层。
 *
 * ## 为什么这四项当初被判 MISSED，又是怎么翻案的
 *
 * 早期结论是「7.4.0 无锚点」，依据是 `SplashInfo` / `getMode` 全 dex 0 命中、`brand_splash` /
 * `splash_container` / `brand_logo` 三个资源 id 全 0 命中。那条结论只查了**资源名与一个类名**，
 * 没查启动屏真正的数据模型。2026-10-15 用 dexsql 直读 raw dex（dataset-2 = apk740 全 18 dex）
 * 重查后，四项的锚点全部存在：
 *
 * | 清单项 | 7.4.0 锚点 | 证据 |
 * |---|---|---|
 * | 替换启动 Logo | `BrandSplash#getLogoUrl()` | file 8 实现（2 opcodes，public），file 9 接口声明 |
 * | 替换启动图 | `BrandSplash#getThumb()` | file 8（2 opcodes，public） |
 * | 强制满屏启动图 | `BrandSplash#getMode()` → `"full"` | `"full"` 是宿主真实取值：`BrandSplashHelper;->N`（file 6）、`BaseBrandSplashFragment;->onViewCreated`（file 7）、`splash/brand/ui/settings/d;->instantiateItem`（file 9）三处字符串池命中 |
 * | 启动屏背景适配深色 | `BrandSplashHelper;->j(Context, BrandShowInfo)Bitmap` | file 6（26 opcodes，public） |
 *
 * ## 刻意偏离（写在代码里，不藏在文档里）
 *
 * 1. **不引入任何网络请求**。上游是「把启动图 URL 换成用户给的新 URL」，本模块同样只改 URL
 *    字符串，下载仍由宿主自己完成 —— 与本模块「不代理网络」红线一致。
 * 2. 「背景适配深色」在 7.4.0 的实现是**把启动图里的透明区域填成深色**：宿主把启动图与
 *    背景合成在同一个 `Bitmap` 里（`BrandSplashHelper#j`），Java 侧拿不到独立的背景 View，
 *    所以只能在这个合成 Bitmap 上做。对不含透明像素的启动图，此开关**无可见效果**（原图照旧），
 *    这是刻意选择 —— 宁可无效果，也不去压暗用户的整张图。
 * 3. 四项都只在「系统处于深色模式」时才动（第 4 项），其余三项与夜间模式无关。
 */
internal object SplashPolicy {

    /** 站点号（清单行 225–228 共用一段）。 */
    const val SITE = 54

    /** 7.4.x 的装扮模型（9.21 仍存在，但**不再是显示路径**，只用于设置页预览与旧数据迁移）。 */
    const val BRAND_SPLASH_CLASS = "tv.danmaku.bili.ui.splash.brand.model.BrandSplash"
    const val BRAND_SHOW_INFO_CLASS = "tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo"
    const val HELPER_CLASS = "tv.danmaku.bili.ui.splash.brand.BrandSplashHelper"

    /**
     * **9.21 的真实位图加载点**（2026-12-06 dex 实证，classes23）。
     *
     * `BrandSplashHelper` 在 9.21 已整个删除；`BaseBrandSplashFragment#onViewCreated`
     * 改成直接调 `Lf7l;->b(BrandShowInfo)Bitmap`：
     * ```
     * isDefault() ? 预载资源 0x7f081544 : ResManager 按 thumbHash 查文件 → decodeFile
     * ```
     * 这是唯一能「换成我们自己的图」的位置 —— 只改 `getThumb()` 字符串没用，
     * 因为 ResManager 按 **thumbHash** 查本地文件，查不到就返回 null（宿主显示兜底图）。
     *
     * 类名是混淆后的 `f7l`，与 `q8w2` / `nhi` / `nyd2` 同类做法：按 9.21.0 的
     * classes23 反编译结果写死，找不到就 fail-soft 回落到 7.4.x 的 `BrandSplashHelper`。
     */
    const val BITMAP_LOADER_CLASS = "f7l"

    const val METHOD_GET_LOGO_URL = "getLogoUrl"
    const val METHOD_GET_THUMB = "getThumb"
    const val METHOD_GET_MODE = "getMode"
    const val METHOD_HELPER_BITMAP = "j"

    /** 9.21 位图加载方法名（`static Bitmap b(BrandShowInfo)`）。 */
    const val METHOD_BITMAP_921 = "b"

    /** 宿主真实的「满屏」取值（三处字符串池实证，见类注释）。 */
    const val MODE_FULL = "full"

    /** 深色填充色（Material dark surface）。只填透明区域，不透出就是不生效。 */
    const val DARK_FILL_ARGB = 0xFF121212.toInt()

    const val SIG_LOGO = "roam.splash(BrandSplash.getLogoUrl)"
    const val SIG_IMAGE = "roam.splash(BrandSplash.getThumb)"
    const val SIG_MODE = "roam.splash(BrandSplash.getMode)"
    const val SIG_DARK = "roam.splash(BrandSplashHelper.j)"

    /** 9.21 的三个显示钩点（BrandShowInfo + f7l）。 */
    const val SIG_921_LOGO = "roam.splash921(BrandShowInfo.getLogoUrl)"
    const val SIG_921_MODE = "roam.splash921(BrandShowInfo.getMode)"
    const val SIG_921_BITMAP = "roam.splash921(f7l.b bitmap)"

    /** 站点号占用清单（给 `HookRegistry.report()` 与测试看的单一来源）。 */
    val ALL_SIGS: List<String> = listOf(
        SIG_LOGO, SIG_IMAGE, SIG_MODE, SIG_DARK,
        SIG_921_LOGO, SIG_921_MODE, SIG_921_BITMAP,
    )

    const val TITLE = "启动图与启动 Logo"
    const val SUMMARY =
        "替换启动 Logo / 启动图（只改 URL，下载仍由宿主完成）、强制满屏、深色模式下把启动图的透明区域填成深色"

    /** URL 值域上限（`Prefs.withinDomain` 是 1000，这里收得更紧）。 */
    const val MAX_URL_LEN = 500

    /**
     * 允许的协议（2026-11-08 用户：「启动图要能选本地图片」）。
     *
     * `file://` 是本模块自己复制到私有目录后的本地路径；宿主的图片加载器（Glide/Fresco）
     * 都支持 file URI，所以直接把它当 URL 传下去即可。
     */
    private val ALLOWED_SCHEMES = listOf("http://", "https://", "file://")

    /**
     * 规范化用户输入的图片 URL。空串是**合法**输入，含义是「不替换」；
     * 非 http(s) 一律判非法（避免把 `file://` / `content://` 交给宿主的图片加载器）。
     */
    fun normalizeUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length > MAX_URL_LEN) return ""
        if (ALLOWED_SCHEMES.none { trimmed.startsWith(it, ignoreCase = true) }) return ""
        return trimmed
    }

    fun isValidUrl(raw: String?): Boolean = normalizeUrl(raw).isNotEmpty()

    /** 替换启动 Logo：开关关或 URL 为空时返回 null（= 不动宿主）。 */
    fun logoUrlOverride(enabled: Boolean, raw: String?): String? {
        if (!enabled) return null
        val url = normalizeUrl(raw)
        return url.ifEmpty { null }
    }

    /** 替换启动图：同上。 */
    fun imageUrlOverride(enabled: Boolean, raw: String?): String? {
        if (!enabled) return null
        val url = normalizeUrl(raw)
        return url.ifEmpty { null }
    }

    /** 强制满屏启动图：只有开关打开才改写 `getMode()`。 */
    fun forceFullMode(enabled: Boolean): Boolean = enabled

    /** 深色背景：开关打开**且**系统处于深色模式时才改写。 */
    fun darkBackground(enabled: Boolean, nightMode: Boolean): Boolean = enabled && nightMode

    /** 菜单摘要（动态，跟随四个开关与夜间模式）。 */
    fun describe(
        logoEnabled: Boolean,
        logoUrl: String?,
        imageEnabled: Boolean,
        imageUrl: String?,
        forceFull: Boolean,
        darkBackground: Boolean,
        nightMode: Boolean,
    ): String {
        val parts = ArrayList<String>(4)
        parts += if (!logoEnabled) "启动 Logo：不改" else {
            if (logoUrl.isNullOrEmpty()) "启动 Logo：开关已开但没有图" else "启动 Logo：已替换"
        }
        parts += if (!imageEnabled) "启动图：不改" else {
            if (imageUrl.isNullOrEmpty()) "启动图：开关已开但没有图" else "启动图：已替换"
        }
        parts += if (forceFull) "强制满屏：开" else "强制满屏：关"
        parts += when {
            !darkBackground -> "深色背景：关"
            nightMode -> "深色背景：开（当前深色模式，生效）"
            else -> "深色背景：开（当前浅色模式，不生效）"
        }
        return parts.joinToString(" · ")
    }

    /**
     * 菜单行摘要（2026-11-08 用户：「启动图菜单显示一大串文字？？」）。
     *
     * 本地图片在配置里是 base64 data URL（可达 20 万字符），旧实现直接把它当副标题，
     * 于是菜单里出现一整屏乱码。这里只给结论 + 极短描述，绝不回显原始值。
     */
    fun shortSummary(stored: String?, on: Boolean): String = when {
        stored.isNullOrEmpty() -> "未设置（点击选择本地图片）"
        !on -> "已选图片（开关已关，不生效）"
        stored.startsWith("data:image") -> "已选本地图片 · 点击重新选择"
        stored.startsWith("file://") -> "已选本地图片 · 点击重新选择"
        stored == "local" -> "已选本地图片 · 点击重新选择"
        else -> "自定义 URL · 点击重新选择"
    }
}
