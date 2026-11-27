package com.bilipnp.app.feature.roam

/**
 * 「图片长按保存」判定层（纯逻辑，无 Android 依赖，JVM 可单测）。
 *
 * ## 上游语义（哔哩漫游，逐行核对）
 * 上游键 `save_comment_image`（清单行 247「笔记图片长按预览保存」）：
 * - `F2.java`（extends `T0`）构造里 `this.b = Tj.k("image_view")` 取资源 id 名；
 *   `b()` 内若开关开 → 取 `V0.a()` 类 → 钩 `onViewCreated(View, Bundle)` 挂 `Q0(1, this)`（after）。
 * - `Q0.java` case 1（L35-75）：`thisObject` 取 `getArguments()` 里的
 *   `Bundle.getParcelable("image_item")`，反射取该 parcelable 的字符串字段当图片 URL，
 *   再给 WebView 注入长按 JS（`hl.java` case0 的 `addJavascriptInterface(il.c, "hooker")`
 *   与 `onPageFinished` → `Fe(20)`）。
 * ⇒ 上游做的是：**在 H5 图片预览页里给图片加长按 → 保存到相册**。
 *
 * ## 7.4.0 现实（smali 级实读，非 jadx 残缺源）
 * | 上游锚点 | 7.4.0 状态 | 本模块锚 |
 * |---|---|---|
 * | 资源 id 名 `image_view` | **未命中**（byte 扫描命中的是深链串 `bilibili://image_viewer/media_viewer`：假阳性） | 不用 id 名，走宿主原生查看器 |
 * | H5 注入 `hooker` | 评论/笔记图片预览在 7.4.0 走**宿主原生图片查看器**，无法在 H5 层统一挂 | 改钩原生查看器 |
 *
 * 7.4.0 宿主自带两段能力（都在 `smali3` 实读，行号为 smali 行）：
 * 1. **通用查看器** `com.bilibili.lib.imageviewer.fragment.ImageFragment`
 *    - `public onViewCreated(View,Bundle)`（3676 行）：进入页面时构造视图；
 *    - 字段 `b:PinchImageView`（图片视图）、`i:ImageItem`（当前图片）、`g:TintTextView`；
 *    - `protected Os()`（2592 行）= **宿主自己的「保存图片」动作**：先
 *      `PermissionsChecker.grantPermission(activity, lifecycle, STORAGE_PERMISSIONS, 0x10, …)`
 *      申请存储权限，成功走 `k → ImageFragment.Or → Ps(FragmentActivity, ImageFragment, Task)`
 *      （891 行），最终 `ImageExtentionKt.A0(context, item.a())`；
 *    - 权限被拒 → `ToastHelper.showToastLong`，**失败路径宿主自己兜**。
 * 2. **保存落盘实现** `com.bilibili.lib.imageviewer.utils.ImageExtentionKt.A0(Context, String)`
 *    （45 行起）= `saveImage(context, url)`：`ProgressDialog` + `BiliImageLoader` 下载 →
 *    `ImageExtentionKt$c` 写 MediaStore + toast（`[saveImage] success` / `saveImage error`）。
 * 3. **长按现状**：`PinchImageView$c.onLongPress(MotionEvent)`（117 行）只读视图私有字段
 *    `k:View.OnLongClickListener`，为 null 就什么都不做；而 `smali3` 的 imageviewer 包内
 *    **没有任何 `setOnLongClickListener` 调用点** ⇒ 7.4.0 通用查看器长按目前是空操作，
 *    这正是本功能的落点。
 * 4. **反例（我们绝不抢）**：动态/画集查看器
 *    `com.bilibili.bplus.following.lightBrowser.painting.ImageViewerFragment`
 *    与 `...followinglist.page.browser.painting.ImageViewerFragment`（均继承 `ImageFragment`）
 *    **自己**设了 `setOnLongClickListener`，长按弹宿主的图片菜单
 *    （`painting.helper.a` 的菜单项 `qr_code` / `save_image` / `image_edit`）。
 *    宿主已有「保存图片」⇒ 我们的判定表遇到「宿主已占用长按」一律 PASS，不覆盖、不重复。
 *
 * ## 刻意偏离（有理由，且被单测锁定）
 * 1. **只对 http/https 生效**：`data:`/`file:`/`content:` 这类地址交给宿主下载器没有意义
 *    （上游也只为网络图服务）⇒ 非 http(s) 一律 PASS。
 * 2. **不覆盖宿主既有长按**（见上「反例」），只在宿主长按为空时接管，因此**不会**让
 *    动态/画集查看器丢菜单。
 * 3. **优先走宿主 `Os()`**（自带存储权限申请与提示），仅在 `Os()` 不可用时降级到
 *    `A0(context, url)`；两条都不行就返回 false（不消费事件），把决定权还给宿主。
 * 4. 未覆盖：H5/uimodule 查看器
 *    `com.bilibili.lib.fasthybrid.uimodule.imageviewer.*`（其 `PinchImageView` 同样有
 *    `k` 字段但宿主未接线，且无法稳定拿到 `ImageItem`）—— 记为诚实边界，不猜。
 */
internal enum class ImageSaveRoute {
    /** 调宿主 `ImageFragment.Os()`：含存储权限申请与失败提示。 */
    FRAGMENT_SAVE,

    /** 调 `ImageExtentionKt.A0(Context, String)`：只有下载 + 落盘 + toast。 */
    HELPER_SAVE,

    /** 不接管：开关关 / 宿主自己占着长按 / 地址不可保存 / 无可用保存入口。 */
    PASS,
}

internal object ImageSavePolicy {

    // ---------------------------------------------------------------- 7.4.0 宿主锚点常量

    /** 宿主通用图片查看器。 */
    internal const val HOST_FRAGMENT = "com.bilibili.lib.imageviewer.fragment.ImageFragment"

    /** 装监听器的时机：进入页面后。上游同样钩 `onViewCreated`（`F2.java`）。 */
    internal const val HOST_FRAGMENT_DIRECTIVE = "onViewCreated"

    /** `ImageFragment.b` = `PinchImageView`（图片视图）。 */
    internal const val HOST_VIEW_FIELD = "b"

    /** `ImageFragment.i` = `ImageItem`（当前图片）。 */
    internal const val HOST_ITEM_FIELD = "i"

    /**
     * 宿主图片视图里存长按监听器的私有字段名**白名单**（F3 修正）。
     *
     * 实测：`PinchImageView.k`（`smali3\...\widget\PinchImageView.smali:46`）、
     * `PinchBiliImageView.n`（`smali18\...`，setter `:3535-3539`、getter `H() :308-312`）。
     * 只认一个名字会漏掉另一种查看器，"我们的监听器还装不装着"另外用 [ImageSaveFeature] 的自持表判定，
     * 不依赖字段名。
     */
    internal val HOST_LISTENER_FIELDS = listOf("k", "n")

    /** 宿主自带「保存图片」方法（含存储权限申请）。 */
    internal const val HOST_SAVE_METHOD = "Os"

    /** 宿主保存落盘实现类与入口（`(Context, String) -> void`）。 */
    internal const val HOST_SAVE_HELPER = "com.bilibili.lib.imageviewer.utils.ImageExtentionKt"
    internal const val HOST_SAVE_HELPER_METHOD = "A0"

    /**
     * `ImageItem` 里主图 URL 的字段名（最稳，F2 修正后首选）。
     *
     * smali 实测：`com\bilibili\lib\imageviewer\data\ImageItem.smali` 的 `.field private d:Ljava/lang/String;`
     * 是主图 URL（`ImageItem.j()` 读它），`.field private e:Ljava/lang/String;` 是缩略图（`h()` 读它）；
     * 父类 `data\a.smali` 的 `.field private a:Ljava/lang/String;`（`a()`）是更早版本的通用 URL 字段。
     */
    internal const val HOST_ITEM_URL_FIELD = "d"

    /** 主图 URL 的 getter（按顺序试：`j()` 读字段 d，`h()` 读字段 e；上游旧版是 `a()`）。 */
    internal val ITEM_URL_METHODS = listOf("j", "h")

    /** 只对这两种 scheme 出手（偏离 1）。 */
    internal val SAVE_SCHEMES = setOf("http", "https")

    // ---------------------------------------------------------------- 判定

    /** 长度下限：`https://a.b` 已是最短可用形态。 */
    private const val MIN_URL_LEN = 10

    /** 取出 URL 的 scheme（小写）；无 `://` 或空 → null。 */
    internal fun schemeOf(url: String?): String? {
        val raw = url?.trim().orEmpty()
        val idx = raw.indexOf("://")
        if (idx <= 0) return null
        return raw.substring(0, idx).lowercase()
    }

    /** 是否值得交给宿主保存：非空、无空白、长度够、http(s)。 */
    internal fun isSaveableUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.length < MIN_URL_LEN) return false
        if (raw.any { it.isWhitespace() }) return false
        return schemeOf(raw) in SAVE_SCHEMES
    }

    /** 宿主已占用长按（`PinchImageView.k != null`）⇒ 永不抢。 */
    internal fun hostLongPressOwned(listener: Any?): Boolean = listener != null

    /**
     * 是否接管长按并保存。
     *
     * 判定顺序（先否决，后选路）：
     * 开关关 → PASS；宿主已占长按 → PASS；URL 不可保存 → PASS；
     * 宿主 `Os()` 可用 → `FRAGMENT_SAVE`；否则 → `HELPER_SAVE`。
     */
    internal fun route(
        enabled: Boolean,
        hostLongPressOwned: Boolean,
        url: String?,
        fragmentSaveAvailable: Boolean,
    ): ImageSaveRoute = when {
        !enabled -> ImageSaveRoute.PASS
        hostLongPressOwned -> ImageSaveRoute.PASS
        !isSaveableUrl(url) -> ImageSaveRoute.PASS
        fragmentSaveAvailable -> ImageSaveRoute.FRAGMENT_SAVE
        else -> ImageSaveRoute.HELPER_SAVE
    }

    /** 日志用描述：**只记路由与 scheme，不记正文 URL**（与 [CopyGuardPolicy.describe] 同纪律）。 */
    internal fun describe(route: ImageSaveRoute, url: String?): String =
        "route=$route scheme=${schemeOf(url) ?: "none"}"
}
