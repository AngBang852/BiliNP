package com.bilipnp.app.feature.roam

import org.json.JSONObject

/**
 * **装扮部件的图片键选择**（2026-11-10 根因修复）。
 *
 * ## 事故
 *
 * 用户：「收藏集卡面显示的缩略图不对啊，感觉显示的应该不是收藏集。卡面背景也是感觉
 * 不太对。空间背景显示的第一张感觉不太对。」
 *
 * 旧实现是「把 properties 里所有 http 图片按键顺序收进列表」，
 * 而 `suit/detail` 的真实 properties 里混着**不该当封面的图**：
 *
 * ```
 * card      : image(真卡面) + image_preview_small(小预览)
 * card_bg   : image + image_preview_small
 * space_bg  : fan_no_image(粉丝牌小图标!) + image1..8_landscape + image1..8_portrait
 * skin      : image_cover / image_preview + 一堆资源键
 * thumbup   : image_preview / image_ani / image_ani_cut
 * loading   : loading_url / loading_frame_url / image_preview_small
 * play_icon : squared_image / static_icon_image / middle_png
 * pendant   : image_avatar / garb_avatar
 * ```
 *
 * `JSONObject` 的键序不保证，于是卡面经常抓到 `image_preview_small`（糊）、
 * 空间背景抓到 `fan_no_image`（粉丝牌图标，完全不是背景）。
 *
 * ## 现在的规则
 *
 * 1. 每个分类有**明确的优先键顺序**，第一个命中的就是封面；
 * 2. 空间背景**按组**处理：`imageN_landscape` + `imageN_portrait` 算一条，
 *    缩略图用横图，最多 8 组；
 * 3. `fan_no_image` / `package_url` 这类**永不**当图片。
 *
 * 纯函数、不依赖 Android，可单测（见 `GarbImageKeysTest`）。
 */
internal object GarbImageKeys {

    /**
     * 每类部件的图片优先键（**保存到相册**用：越靠前越是"原图"）。
     *
     * ★ 2026-11-13 挂件键序（真机实测 + 逐张看图确认，item 2097 / 2268 / 1463 / 2059）：
     *
     * | 键 | 实际内容 | 能不能当挂件 |
     * |---|---|---|
     * | `image` | 纯挂件素材（透明，脸部镂空；2097 是帽子+法杖，2268 是身体+火焰） | ✅ 唯一正确的 |
     * | `garb_avatar` | **带头像的合成预览图**（示例头像 + 挂件叠在一起） | ❌ 盖上去等于换头像 |
     * | `image_avatar` | `//i0.hdslb.com/bfs/face/95aa23…png`，**所有套装完全相同**的默认头像 | ❌ |
     *
     * 用户原话：「有些头像框为什么会带头像，应用就连着把头像一起换了？」——
     * 就是 `garb_avatar` 害的。
     */
    private val CAT_KEYS: Map<String, List<String>> = mapOf(
        "skin" to listOf("image_preview", "image_cover", "head_bg"),
        "pendant" to listOf("image_enhance", "image", "garb_avatar", "image_avatar"),
        "comment_bg" to listOf("image", "image_preview_small", "image_preview"),
        "card" to listOf("image", "image_preview_small"),
        "card_bg" to listOf("image", "image_preview_small"),
        "emoji" to listOf("image", "image_preview_small"),
        "emoji_package" to listOf("image", "icon"),
        "thumbup" to listOf("image_preview", "image_ani", "image_ani_cut"),
        // ★ 2026-11-24：`loading_frame_url` 是**雪碧图/帧条**（一长串帧），
        //   当缩略图会变成看不清的长条；真正能当封面/主图的是 `loading_url`（单张/动图）。
        "loading" to listOf("loading_url", "loading_frame_url", "image_preview_small"),
        "play_icon" to listOf("squared_image", "static_icon_image", "middle_png"),
    )

    /**
     * **缩略图**优先键（2026-11-10 第二轮修）。
     *
     * 用户看到「收藏集卡面显示的缩略图不对」之后抓真数据比对：
     * ```
     * card.image              = 180×102   横带切片（左右大片留白，48px 方框里只剩一条）
     * card.image_preview_small = 360×360  完整卡面（角色居中）
     * card_bg.image            = 972×162  横带
     * card_bg.image_preview_small = 360×360 方图
     * ```
     * ⇒ **展示用预览方图，保存用原图**。两者分工不同，不能共用一套键。
     *
     * 挂件例外：`image` 是唯一正确素材（透明、脸部镂空），`garb_avatar` 是带头像的
     * 合成预览图 —— 缩略图也用它，因为"应用后长什么样"应当等于素材本身。
     */
    private val THUMB_KEYS: Map<String, List<String>> = mapOf(
        "card" to listOf("image_preview_small", "image"),
        "card_bg" to listOf("image_preview_small", "image"),
        "emoji" to listOf("image_preview_small", "image"),
        "thumbup" to listOf("image_preview", "image_ani_cut", "image_ani"),
        "loading" to listOf("image_preview_small", "loading_url", "loading_frame_url"),
        "skin" to listOf("image_preview", "image_cover", "head_bg"),
        "pendant" to listOf("image_enhance", "image", "garb_avatar", "image_avatar"),
        "comment_bg" to listOf("image", "image_preview_small", "image_preview"),
        "play_icon" to listOf("squared_image", "static_icon_image", "middle_png"),
    )

    /** 绝不能当图片的键：粉丝牌图标、资源包地址、纯色值。 */
    private val BAD_KEYS = setOf("fan_no_image", "package_url", "fan_no_color")

    /**
     * **URL 归一化**（2026-11-13，「头像挂件缩略图不显示 / 应用后挂件没变」的真根因）。
     *
     * 装扮接口里有的图片字段返回**协议相对地址**：
     * ```
     * //i0.hdslb.com/bfs/garb/item/xxxx.png
     * ```
     * 这种字符串在 Android 上会两头坏：
     * - `<img src="//i0.hdslb.com/…">`：页面是 `loadDataWithBaseURL(null, …)` 注入的，
     *   base 为 about:blank，协议相对 URL 解析不出 scheme → 图片直接不加载（灰块）；
     * - `BiliImageLoader.url("//i0.hdslb.com/…")`：宿主同样当非法 URL，挂件纹丝不动；
     * - 我们的 `startsWith("http")` 判定也会把它当成"没有图片"。
     *
     * 统一在这里补成 `https://`（B 站图床全量支持 https）。
     */
    fun normalize(url: String): String {
        val t = url.trim()
        return when {
            t.startsWith("//") -> "https:" + t
            t.startsWith("http://") -> "https://" + t.removePrefix("http://")
            else -> t
        }
    }

    private fun isImage(v: String): Boolean {
        val n = normalize(v)
        return n.startsWith("http") && (
            n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") ||
                n.endsWith(".webp") || n.endsWith(".gif")
            )
    }

    /**
     * **宽松**图片判定（2026-11-13，「头像挂件缩略图显示不出来」）。
     *
     * 挂件的 `image_avatar` 不保证带扩展名：常见形态是
     * `https://i0.hdslb.com/bfs/garb/item/xxx.png@240w_240h.webp` 或者带 `?` 查询串的
     * CDN 地址。旧的 [isImage] 用 `endsWith(".png")` 这类硬判定，一个都对不上，
     * 于是缩略图 URL 直接是空串 —— 页面只剩一块灰底。
     *
     * 只有 `pendant` 走这条宽口径：其它分类的「横带 vs 方图」区分依赖明确键名，
     * 放宽反而会把粉丝牌图抓进来。
     */
    private fun isLooseImage(v: String): Boolean {
        val n = normalize(v)
        // `/bfs/face/…` 是用户头像，不是挂件素材（见 CAT_KEYS 上的说明）
        return n.length > 10 && n.startsWith("http") && !n.contains("/bfs/face/")
    }

    private fun isImageFor(cat: String, v: String): Boolean =
        when (cat) {
            "pendant" -> isLooseImage(v)
            // ★ 2026-11-23：点赞动效的 image_ani / image_ani_cut 是 `.bin`，
            //   旧判据只认图片扩展名 → 永远被过滤掉 → 动效 URL 没落盘、应用后没效果。
            // ★ 2026-12-11：也接受 `.svga`（新版装扮资源可能用这个扩展名）。
            "thumbup" -> isImage(v) || normalize(v).startsWith("http") &&
                (normalize(v).endsWith(".bin") || normalize(v).endsWith(".svga"))
            else -> isImage(v)
        }

    /**
     * 取一个部件的图片，**按分类的优先键排好序**（第一个就是封面）。
     *
     * 优先键都没命中时，才回落到其它图片键（排除 [BAD_KEYS]）。
     * `space_bg` 不走这里 —— 它有 [spacePairs]。
     */
    fun images(cat: String, props: JSONObject): List<String> {
        if (cat == "space_bg") return spacePairs(props).flatMap { listOf(it.first, it.second) }
        val out = LinkedHashSet<String>()
        val preferred = CAT_KEYS[cat].orEmpty()
        for (k in preferred) {
            val v = props.optString(k)
            if (isImageFor(cat, v)) out.add(normalize(v))
        }
        for (k in props.keys()) {
            if (k in BAD_KEYS || k in preferred) continue
            val v = props.optString(k)
            if (isImageFor(cat, v)) out.add(normalize(v))
        }
        return out.toList()
    }

    /**
     * **缩略图**（展示用）：优先取方形的 `*_preview_small`，没有才用原图。
     *
     * 与 [images]（保存用）区分安装：`card` 的 `image` 是 180×102 横带切片，
     * 塞进 48px 方框只剩一条；`image_preview_small` 是 360×360 完整卡面。
     */
    fun cover(cat: String, props: JSONObject): String {
        if (cat == "space_bg") {
            val p = spacePairs(props).firstOrNull() ?: return ""
            return listOf(p.first, p.second).firstOrNull { isImage(it) }?.let { normalize(it) }.orEmpty()
        }
        // ★ 2026-11-22 修正：B 站套装里「评论背景」对应的是 **card_bg**（972×162 横带），
        //   `card` 才是动态卡片（180×102）。之前把 comment_bg 指到 card，导致评论背景
        //   拿到动态卡片的方图、宽高比全错。三个分类各自独立，取图键也要各用各的。
        val keyCat = if (cat == "comment_bg") "card_bg" else cat
        // ★★ 2026-12-06（用户：「我的主题里的皮肤列表里出现只有编号没有缩略图的条目」）：
        //   **本次事故的根因不在这里** —— 是入库的 JSON 形态（Garb 形态没有 properties），
        //   见 `ThemeThumb`。这里只是顺手把 skin 的判定放宽，覆盖严格判定的两个盲区：
        //   1. **查询串形式**：`…/x?imageView2/2/w/360` —— 结尾不是扩展名 → 判为无图；
        //   2. **协议相对地址**：`//i0.hdslb.com/…` —— 旧 `isImage` 靠 `startsWith("http")`
        //      判真，会当成"没有图片"（挂件那边踩过同一个坑，见 isLooseImage 的注释）。
        //   另外严格判定会放过 `/bfs/face/` 的用户头像占位图，那绝不能当皮肤缩略图。
        //   实测口径（2026-12-06，设备上的 np-skin-index.json）：
        //   `image_preview` 共 3432 条，全部是干净的 `.png/.jpg`，**没有** `@`/`?` 后缀，
        //   所以放宽对存量数据没有行为变化，纯属防御。
        //   其余分类保持严格 —— 严格口径是给「横带 vs 方图」区分用的。
        val loose = cat == "skin"
        for (k in THUMB_KEYS[keyCat].orEmpty()) {
            val v = props.optString(k)
            if (if (loose) isLooseImage(v) else isImageFor(cat, v)) return normalize(v)
        }
        // 该分类没有专门的缩略图键：回落到保存用的那张
        // ★ 2026-12-06：`images()` 走的是**严格**判定（`endsWith(".png")` 之类），
        //   它认 `@360w_360h.webp` 这种后缀，但会放过 `/bfs/face/` 的用户头像占位图。
        //   skin 走宽松口径时把头像剔掉，避免「皮肤缩略图变成一张陌生人的脸」。
        val fallback = images(cat, props)
        val usable = if (loose) fallback.filterNot { it.contains("/bfs/face/") } else fallback
        usable.firstOrNull()?.let { return it }
        if (loose) {
            // skin 的兜底：properties 里任意一张宽松判定的图（排除头像/资源包/粉丝牌）
            for (k in props.keys()) {
                if (k in BAD_KEYS) continue
                val v = props.optString(k)
                if (isLooseImage(v)) return normalize(v)
            }
        }
        return ""
    }

    /**
     * **整套表情包的图片**（2026-11-11 用户：「表情包点保存都只有一张保存，
     * 应该是有一套的表情包啊？」）。
     *
     * `emoji_package.properties` 里有两个来源：
     * ```
     * item_emoji_list = "[{\"name\":\"这是啥龙\",\"image\":\"https://…\"}, …]"   ← 字符串里的 JSON 数组
     * items[]         = [{name:"[装扮_这是啥龙]", properties:{image:"https://…"}}, …]
     * ```
     * 旧实现只取了 `image`（包的封面图），于是「保存」只存一张。
     * 这里优先用 `item_emoji_list`（名字更干净），没有再退 `items`。
     */
    fun emojiPackImages(props: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        val list = props.optString("item_emoji_list").trim()
        if (list.startsWith("[")) {
            runCatching {
                val arr = org.json.JSONArray(list)
                for (i in 0 until arr.length()) {
                    val v = arr.optJSONObject(i)?.optString("image").orEmpty()
                    if (isImage(v)) out.add(normalize(v))
                }
            }
        }
        if (out.isEmpty()) {
            val arr = props.optJSONArray("items")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = arr.optJSONObject(i)?.optJSONObject("properties")
                        ?.optString("image").orEmpty()
                    if (isImage(v)) out.add(normalize(v))
                }
            }
        }
        return out.toList()
    }

    /** 整套表情的名字（与 [emojiPackImages] 一一对应；取不到就给 emote_N）。 */
    fun emojiPackNames(props: JSONObject): List<String> {
        val out = ArrayList<String>()
        val list = props.optString("item_emoji_list").trim()
        if (list.startsWith("[")) {
            runCatching {
                val arr = org.json.JSONArray(list)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val v = o.optString("image")
                    if (isImage(v)) out.add(o.optString("name").ifBlank { "emote_${out.size + 1}" })
                }
            }
        }
        return out
    }

    /**
     * 从**整个 suit item** 取整套表情图（2026-11-12 用户：「应用上显示只有1张缩略图」）。
     *
     * 有的装扮 `properties.item_emoji_list` 是空的，但 item 自己的 `items[]` 里
     * 有每一张表情（`{name:"[装扮_xx]", properties:{image:"…"}}`）——
     * 旧实现只看 `properties`，于是只拿到封面 1 张。
     */
    fun emojiPackImagesOfItem(item: JSONObject?): List<String> {
        val props = item?.optJSONObject("properties") ?: return emptyList()
        val direct = emojiPackImages(props)
        if (direct.isNotEmpty()) return direct
        val out = LinkedHashSet<String>()
        val arr = item.optJSONArray("items")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i)?.optJSONObject("properties")
                    ?.optString("image").orEmpty()
                if (isImage(v)) out.add(normalize(v))
            }
        }
        return out.toList()
    }

    /** 整套表情的名字（配套 [emojiPackImagesOfItem]，取不到就给 emote_N）。 */
    fun emojiPackNamesOfItem(item: JSONObject?): List<String> {
        val props = item?.optJSONObject("properties") ?: return emptyList()
        val direct = emojiPackNames(props)
        if (direct.isNotEmpty()) return direct
        val out = ArrayList<String>()
        val arr = item?.optJSONArray("items")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val v = o.optJSONObject("properties")?.optString("image").orEmpty()
                if (!isImage(v)) continue
                out.add(o.optString("name").trim('[', ']').ifBlank { "表情 " + (out.size + 1) })
            }
        }
        return out
    }

    /**
     * 空间背景的「组」：`(imageN_landscape, imageN_portrait)`，N = 1..8。
     *
     * 横图缺失的组直接跳过（有的装扮只给一半）。
     */
    fun spacePairs(props: JSONObject): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(8)
        for (n in 1..8) {
            val land = props.optString("image${n}_landscape")
            val port = props.optString("image${n}_portrait")
            if (isImage(land) || isImage(port)) {
                out.add(normalize(land) to normalize(port))
            }
        }
        return out
    }
}
