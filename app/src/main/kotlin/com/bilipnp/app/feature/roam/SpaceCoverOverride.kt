package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * **本地空间头图**（2026-11-12
 * 「应用到空间头图这个没生效，原本要开大会员才能自定义头图，
 *   就做本地自定义头图就行，别人看还是原来的，自己看是要已经改了的」）。
 *
 * ## 为什么以前不生效
 *
 * 旧实现写 `suit_items.space_bg` —— 那是**服务端**字段，只有真买了大会员才渲染。
 * 本地写进去，宿主只是把它当"已装备的装扮部件"，实际出图仍然走 `/x/v2/space` 的 URL。
 *
 * ## 现在怎么做
 *
 * 完全不碰服务端：在 `/x/v2/space` 的响应里，把**这台设备要渲染的头图 URL**
 * 替换成本地文件（`file://…/space_bg.img`）。
 *
 * 只改本进程收到的 JSON ⇒ 别人看还是原图，自己看是改过的；
 * 服务端数据一个字节都没动；
 * 失败（没开/没文件/解析不了）时原样放行。
 */
internal object SpaceCoverOverride {

    private const val TAG = "roam"

    /** 开关 + 本地文件路径（宿主进程内）。 */
    const val K_ON = "roam.space_bg_local_on"
    const val K_FILE = "roam.space_bg_local_file"

    /**
     * 菜单页「启用空间头图」开关写的键。
     *
     * **根因**：
     *   菜单开关（`BeautySubMenus.itemHome` 的通用「启用 + 标签」行）对 `space_bg`
     *   写的是 `roam.on.space_bg`（因为它不是 `LocalGarbAssets` 的装扮分类），
     *   而本功能读的是 `K_ON = roam.space_bg_local_on` —— **两个键互不相干**，
     *   所以关开关只改了前者，功能照样按后者为 true 去替换。
     *
     *   现在两键都要为 true 才算开（任一为 false 即关），并且关开关时立即生效。
     */
    const val K_PAGE_ON = "roam.on.space_bg"

    /** 功能是否启用：页面开关与本地开关**都为真**才启用。 */
    internal fun switchOn(): Boolean = Prefs.bool(K_PAGE_ON) && Prefs.bool(K_ON)

    /**
     * **官方原头图 URL**（改写前记下来）。
     *
     * 「关掉后头图加载失败」——
     *   关掉开关后 JSON 不再改写，但页面/图片加载器**缓存着哨兵 URL** 还会来请求；
     *   返回 null 会 404（加载失败），返回本地字节又还是本地图。
     *   所以关掉时改为**代理官方原图**：把当初被替换掉的那个 URL 记下来，
     *   关掉后拿它的字节返回，页面就恢复成官方头图。
     */
    const val K_ORIGIN = "roam.space_bg_origin_url"

    internal fun originUrl(): String? =
        Prefs.string(K_ORIGIN).takeIf { it.startsWith("http") }

    internal fun rememberOrigin(url: String?) {
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        if (url.contains("bilipnp_space_header")) return
        if (Prefs.string(K_ORIGIN) == url) return
        runCatching { Prefs.putLocal(K_ORIGIN, url) }
    }

    /** 动图（签名 mp4）：开关 + 文件路径。 */
    const val K_MOTION_ON = "roam.space_bg_motion_on"
    const val K_MOTION_FILE = "roam.space_bg_motion_file"

    /**
     * 只允许读取宿主空间目录下的本地头图/动图。
     *
     * 配置可能来自备份导入或广播，不能直接信任 `File(path)`：否则任意路径都会被
     * 当作本地装扮文件读取/解码。这里 canonical 化后再做目录前缀校验，同时挡住
     * `..` 和指向目录外的符号链接。
     */
    private fun safeLocalFile(path: String): File? {
        if (path.isBlank()) return null
        val ctx = Prefs.appContext ?: return null
        val f = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val roots = listOfNotNull(
            ctx.getExternalFilesDir("space"),
            ctx.getExternalFilesDir(null)?.let { File(it, "space") },
            File(ctx.filesDir, "space"),
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        if (roots.none { f.path == it.path || f.path.startsWith(it.path + File.separator) }) return null
        if (!f.isFile || f.length() == 0L) return null
        return f
    }

    /** 本地动图文件（签名 mp4），没开或没文件返回 null。 */
    internal fun localMotionFile(): File? {
        // 总开关关掉时也不再提供动图（否则关开关后仍在播）。
        if (!switchOn()) return null
        if (!Prefs.bool(K_MOTION_ON)) return null
        return safeLocalFile(Prefs.string(K_MOTION_FILE))
    }

    /**
     * 本地头图文件（不看宿主版本）。
     *
     * 9.21 的空间页是 H5（`HiloWebView`），`file://` 进不去网页，
     * 由 [SpaceHeaderWebHook] 把页面里的头图换成哨兵 URL、再在
     * `shouldInterceptRequest` 里回本地字节 —— 那边要的是**文件本身**。
     */
    internal fun localFile(): File? {
        val on = switchOn()
        val path = Prefs.string(K_FILE)
        val f = safeLocalFile(path)
        val ok = on && f != null
        // ★ 诊断：`/x/v2/space` 在 `:web` 进程被拦（`space json: hit`），
        //   而配置是主进程写的 —— 必须确认子进程能不能读到同一份配置。
        if (probe++ < 6 || !ok) {
            Logger.i(
                TAG,
                "space_cover: localFile on=" + on + " path=" + path.take(90) +
                    " exists=" + (f != null) + " len=" + (f?.length() ?: -1L) +
                    " proc=" + android.app.Application.getProcessName().substringAfterLast(':'),
            )
        }
        if (!on || f == null) return null
        return f
    }

    @Volatile
    private var probe = 0

    /**
     * **本机渲染头图时该用的 URL**。
     *
     * 9.20+（含 9.21 H5）：H5 页面是 https 源，`file://` 会被混合内容拦掉 ⇒
     *   返回哨兵 URL，由 `WebViewClient#shouldInterceptRequest` 回本地字节；
     * 更早的宿主：直接返回 `file://`（原生图片加载器认）。
     *
     * 返回 null = 没开或没文件。
     */
    internal fun serveUrl(): String? {
        val f = localFile() ?: return null
        if (modernHost()) return SpaceHeaderWebHook.SENTINEL_IMAGE
        val ext = f.extension.lowercase()
        if (ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp" || ext == "gif") {
            return "file://" + f.absolutePath
        }
        val copy = File(f.parentFile, "space_bg_override.jpg")
        val needCopy = !copy.isFile || copy.length() == 0L || copy.lastModified() < f.lastModified()
        if (needCopy) {
            runCatching { f.copyTo(copy, overwrite = true) }.getOrNull() ?: return null
        }
        return "file://" + copy.absolutePath
    }

    /** 本地文件存在时返回 `file://` URL，否则 null。 */
    internal fun localUrl(): String? {
        // 9.21 的 Compose 图片加载器不接受 file:// 头图；继续替换会让空间背景空白。
        // 现代宿主上回退到服务端背景，至少保证页面正常显示。
        if (modernHost()) return null
        if (!Prefs.bool(K_ON)) return null
        val f = safeLocalFile(Prefs.string(K_FILE)) ?: return null
        // 9.21 的 Compose 图片加载器按扩展名判断格式；本地选择器把图存成 .img，
        // 直接喂 file://…img 会加载失败（空间背景空白）。这里生成/复用一个 .jpg 副本。
        val ext = f.extension.lowercase()
        if (ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp" || ext == "gif") {
            return "file://" + f.absolutePath
        }
        val copy = File(f.parentFile, "space_bg_override.jpg")
        val needCopy = !copy.isFile || copy.length() == 0L || copy.lastModified() < f.lastModified()
        if (needCopy) {
            runCatching { f.copyTo(copy, overwrite = true) }.getOrNull() ?: return null
        }
        return "file://" + copy.absolutePath
    }

    @Volatile
    private var nameProbe = 0

    /**
     * **9.21 H5 空间页：替换头像挂件层**（2026-12-07
     * 「头像挂件启用替换，只我的页替换了，空间页…都还是原来的」）。
     *
     * 真机 dump 实证：空间页头像也是分层模型，挂件层长这样 ——
     * ```json
     * {"visible":true,
     *  "layer_config":{"tags":{"PENDENT_LAYER":{}}},
     *  "resource":{"res_type":4,"res_animation":{
     *      "webp_src":{"remote":{"url":"https://i2.hdslb.com/bfs/garb/item/xxx.webp"}}}}}
     * ```
     * 把 `remote.url` 换成哨兵，页面请求它时由 `shouldInterceptRequest` 回本地字节。
     */
    internal fun applyPendantForWeb(data: JSONObject): Boolean {
        // 挂件开关由 PendantFeature 自己管（与空间头图开关无关）。
        if (!PendantFeature.enabled()) return false
        val url = Prefs.string(PendantFeature.K_PENDANT_URL)
        if (!url.startsWith("http")) return false
        // ★ 2026-12-14：挂件层也只改自己的空间。
        val ownerMidP = data.optLong("mid", 0L).takeIf { it > 0L }
            ?: data.optJSONObject("card")?.optLong("mid", 0L)?.takeIf { it > 0L }
            ?: 0L
        val selfP = SelfMid.get()
        // 2027-01-02：fail-closed（拿不到主人 mid / 自己 mid → 不改挂件）。
        if (ownerMidP <= 0L || selfP.isBlank() || ownerMidP.toString() != selfP) return false

        var changed = false
        fun walk(obj: Any?, depth: Int) {
            if (depth > 6 || obj == null) return
            when (obj) {
                is JSONObject -> {
                    val tags = obj.optJSONObject("layer_config")?.optJSONObject("tags")
                    // ★ 2026-12-08：顺手记下**我自己的头像地址**（`AVATAR_LAYER`）。
                    //   它是账号唯一的，评论区靠它判定「这条评论是我的」
                    //   （挂件地址是套装共享的，拿它当身份会把别人的卡片一起换掉）。
                    if (tags != null && tags.has("AVATAR_LAYER")) {
                        runCatching {
                            val res1 = obj.optJSONObject("resource")
                            val r1 = res1?.optJSONObject("res_image")
                            val src1 = r1?.optJSONObject("image_src")
                            val old1 = src1?.optJSONObject("remote")?.optString("url")
                            if (!old1.isNullOrBlank()) SelfFace.record(old1)
                        }
                    }
                    if (tags != null && tags.has("PENDENT_LAYER")) {
                        // ★★ 2026-12-07：替换前**记下官方挂件 URL** ——
                        //   评论区/动态是 Compose 渲染，只能在图片层按这个
                        //   「账号唯一 URL」精确替换（见 PendantFeature.installImageUrlHook）。
                        runCatching {
                            val res0 = obj.optJSONObject("resource")
                            val r0 = res0?.optJSONObject("res_animation")
                                ?: res0?.optJSONObject("res_image")
                            val src0 = r0?.optJSONObject("webp_src")
                                ?: r0?.optJSONObject("image_src")
                            val old0 = src0?.optJSONObject("remote")?.optString("url")
                            if (!old0.isNullOrBlank()) {
                                PendantFeature.recordOfficialPendant(old0)
                            }
                        }
                        //   **根因**：挂件层原本是 `res_type:4 / res_animation.webp_src`，
                        //   走的是**动图解码器**；我们供给的是静态图（PNG/静态 WebP），
                        //   解码器拿不到动画帧就什么都不画 ⇒ 原图没了、新图也不显示。
                        //
                        //   修法：把整个 `resource` 换成**静态图片资源**结构，
                        //   与头像本体那一层（`res_image.image_src`）完全一致 ——
                        //   那一层是页面自己正常渲染的，照它写就一定画得出来。
                        val fresh = org.json.JSONObject().apply {
                            put("res_type", 3)
                            put(
                                "res_image",
                                org.json.JSONObject().apply {
                                    put(
                                        "image_src",
                                        org.json.JSONObject().apply {
                                            put("src_type", 1)
                                            put("placeholder", 6)
                                            put(
                                                "remote",
                                                org.json.JSONObject().apply {
                                                    put("url", SpaceHeaderWebHook.SENTINEL_PENDANT)
                                                    put("bfs_style", "widget-layer-avatar")
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        }
                        obj.put("resource", fresh)
                        changed = true
                    }
                    for (k in obj.keys().asSequence().toList()) {
                        walk(obj.opt(k), depth + 1)
                    }
                }
                is org.json.JSONArray -> for (i in 0 until minOf(obj.length(), 40)) {
                    walk(obj.opt(i), depth + 1)
                }
            }
        }
        walk(data, 0)
        if (changed) Logger.i(TAG, "space_cover: pendant layer -> res_image sentinel (web)")
        return changed
    }

    /**
     * **9.21 H5 空间页：改「装扮名称 + 编号」**（2026-12-07
     * 「装扮名称、装扮编号没有跟着修改」「做关闭装扮名称编号、增加装扮名称编号两个功能开关」）。
     *
     * 真机 dump 实证，这两处是 H5 显示名称编号的数据源：
     * `data.images.collection_top_simple.top.result[i].title`
     *   → `title`（名称）/ `sub_title`（`NO.xxxxxx`）
     * `data.fans_dress.item[i]`
     *   → `garb_title` / `fans_number`
     *
     * 开「关闭装扮名称编号」→ 全部置空（页面就不显示了）；
     * 开「增加装扮名称编号」→ 写用户填的名称/编号（留空则回落到原值）。
     *
     * 只改这两处；**不再处理全屏**（头图下拉全屏已删除）。
     */
    internal fun applyNameForWeb(data: JSONObject): Boolean {
        // **根因**：
        //   这里原来第一行是 `if (!switchOn()) return false`，即「必须先启用空间头图
        //   才能改名称编号」。但名称编号是**独立功能**（用户可能只想改名、不换图）。
        //   现在只按两个名称开关判断，与头图开关解耦。
        val off = Prefs.bool(SpaceCoverImageHook.K_NAME_OFF)
        val custom = Prefs.bool(SpaceCoverImageHook.K_NAME_CUSTOM)
        // 诊断：每次 rewrite 都打一行（前 20 次），确认开关与输入值到底读到了什么。
        if (nameProbe++ < 20) {
            Logger.i(
                TAG,
                "space_cover: nameProbe off=" + off + " custom=" + custom +
                    " name=" + Prefs.string(SpaceCoverImageHook.K_NAME).take(20) +
                    " num=" + Prefs.string(SpaceCoverImageHook.K_NUMBER).take(20),
            )
        }
        if (!off && !custom) return false
        // ★ 2026-12-14：名称/编号同样只改自己的空间（与 [apply] 同一条纪律）。
        val ownerMidName = data.optLong("mid", 0L).takeIf { it > 0L }
            ?: data.optJSONObject("card")?.optLong("mid", 0L)?.takeIf { it > 0L }
            ?: 0L
        val selfName = SelfMid.get()
        // 2027-01-02：fail-closed（拿不到主人 mid / 自己 mid → 不改名称编号）。
        if (ownerMidName <= 0L || selfName.isBlank() || ownerMidName.toString() != selfName) return false

        val name = if (custom) {
            Prefs.string(SpaceCoverImageHook.K_NAME)
                .takeIf { it.isNotBlank() && it != "本地图片" }
                ?: Prefs.string(SpaceCoverImageHook.K_APPLIED_NAME).ifBlank { null }
        } else null
        val number = if (custom) {
            Prefs.string(SpaceCoverImageHook.K_NUMBER).ifBlank { null }
        } else null

        var changed = false

        // 1) collection_top_simple.top.result[i].title ----
        data.optJSONObject("images")?.optJSONObject("collection_top_simple")
            ?.optJSONObject("top")?.optJSONArray("result")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i)?.optJSONObject("title") ?: continue
                    if (off) {
                        if (t.optString("title").isNotEmpty()) { t.put("title", ""); changed = true }
                        if (t.optString("sub_title").isNotEmpty()) { t.put("sub_title", ""); changed = true }
                        // 标题图标/背景也一起清，否则会剩一个孤零零的图标。
                        if (t.optString("title_icon").isNotEmpty()) { t.put("title_icon", ""); changed = true }
                    } else {
                        if (name != null && t.optString("title") != name) {
                            t.put("title", name); changed = true
                        }
                        if (number != null && t.optString("sub_title") != number) {
                            t.put("sub_title", number); changed = true
                        }
                    }
                }
            }

        // 2) fans_dress.item[i].garb_title / fans_number ----
        data.optJSONObject("fans_dress")?.optJSONArray("item")?.let { arr ->
            for (i in 0 until arr.length()) {
                val it0 = arr.optJSONObject(i) ?: continue
                if (off) {
                    if (it0.optString("garb_title").isNotEmpty()) { it0.put("garb_title", ""); changed = true }
                    if (it0.optString("fans_number").isNotEmpty()) { it0.put("fans_number", ""); changed = true }
                } else {
                    if (name != null && it0.optString("garb_title") != name) {
                        it0.put("garb_title", name); changed = true
                    }
                    if (number != null && it0.optString("fans_number") != number) {
                        it0.put("fans_number", number); changed = true
                    }
                }
            }
        }

        // 3) 关闭时还要**把"粉丝装扮"整体伪装成没有** ----
        //   H5 的「更换头图装扮」按钮（T 恤图标）由 `images.has_garb` 与
        //   `fans_dress.count/item` 决定，只清 title 当然还在。
        //   关掉时把 has_garb 置 false、fans_dress 清空，页面就按"普通用户"渲染，
        //   按钮与名称编号一起消失（与官方未挂装扮时一致）。
        if (off) {
            // `images` 里三个"有装扮"标记全关：真机 dump 实测 key 列表为
            // `imgUrl,night_imgurl,has_garb,show_reset,goods_available,digital_info,collection_top_simple`
            // 只关 `has_garb` 时 T 恤按钮仍在，所以三个一起关。
            data.optJSONObject("images")?.let { imgs ->
                for (k in listOf("has_garb", "show_reset", "goods_available")) {
                    if (imgs.optBoolean(k, false)) {
                        imgs.put(k, false)
                        changed = true
                    }
                }
            }
            data.optJSONObject("fans_dress")?.let { fd ->
                if (fd.optInt("count", 0) != 0) { fd.put("count", 0); changed = true }
                val items = fd.optJSONArray("item")
                if (items != null && items.length() > 0) {
                    fd.put("item", org.json.JSONArray())
                    changed = true
                }
                if (fd.optString("more_url").isNotEmpty()) {
                    fd.put("more_url", "")
                    changed = true
                }
            }
        }

        if (changed) {
            Logger.i(
                TAG,
                "space_cover: name/number web off=" + off + " custom=" + custom +
                    " name.len=" + (name?.length ?: -1) + " num.len=" + (number?.length ?: -1),
            )
        }
        return changed
    }

    /** 开关 + 文件都就绪（决定 `/x/v2/space` 改写钩子要不要挂）。 */
    fun enabled(): Boolean = localFile() != null

    /**
     * 9.21 的 H5 空间页专用：把 `header.imageUrl / nightImageUrl / archive.imageUrl`
     * 换成哨兵 URL（[SpaceHeaderWebHook.SENTINEL_IMAGE]），页面请求它时
     * 由 `WebViewClient#shouldInterceptRequest` 回本地字节。
     *
     * 为什么不能直接用 `file://`：H5 是 https 页面，`file://` 会被混合内容拦掉。
     *
     * @return 有改动返回 true。
     */
    internal fun applyForWeb(data: JSONObject): Boolean {
        // 开关关掉就不动（同 [apply] 的运行时判定）。
        if (!switchOn()) return false
        if (localFile() == null) return false
        // ★ 2026-12-14：与 [apply] 同一条「只替换自己空间」纪律 ——
        //   响应体带 mid 且不是自己时绝不改写。
        val ownerMid = data.optLong("mid", 0L).takeIf { it > 0L }
            ?: data.optJSONObject("card")?.optLong("mid", 0L)?.takeIf { it > 0L }
            ?: 0L
        val selfMid = SelfMid.get()
        // 2027-01-02：fail-closed（主人 mid 拿不到 / 自己 mid 拿不到 → 不改写）。
        if (ownerMid <= 0L || selfMid.isBlank() || ownerMid.toString() != selfMid) return false
        val header = data.optJSONObject("header")
        if (header == null) {
            Logger.i(TAG, "space_cover: web no header, data keys=" + data.keys().asSequence().joinToString(","))
            return false
        }
        // 诊断：把 header 的字段结构与「像图片的 URL」全打出来 —— 9.21 H5 用哪个字段
        // 渲染头图还没确认，不能靠猜。
        runCatching {
            val sb = StringBuilder()
            for (k in header.keys().asSequence().toList()) {
                val v = header.opt(k)
                when (v) {
                    is String -> if (v.startsWith("http")) sb.append(k).append("=IMG;") else sb.append(k).append("=s;")
                    is org.json.JSONObject -> {
                        val inner = v.keys().asSequence().toList().joinToString(",") { ik ->
                            val iv = v.opt(ik)
                            if (iv is String && iv.startsWith("http")) "$ik:IMG" else ik
                        }
                        sb.append(k).append("{").append(inner).append("};")
                    }
                    else -> sb.append(k).append("=?").append(";")
                }
            }
            Logger.i(TAG, "space_cover: web header " + sb.toString().take(700))
        }
        var changed = false
        for (k in listOf("imageUrl", "nightImageUrl")) {
            if (header.optString(k).startsWith("http")) {
                header.put(k, SpaceHeaderWebHook.SENTINEL_IMAGE)
                changed = true
            }
        }
        val archive = header.optJSONObject("archive")
        if (archive != null && archive.optString("imageUrl").startsWith("http")) {
            archive.put("imageUrl", SpaceHeaderWebHook.SENTINEL_IMAGE)
            changed = true
        }
        // `header.garb`：装扮的图（9.21 H5 很可能用这个渲染头图）。
        val garb = header.optJSONObject("garb")
        if (garb != null) {
            for (k in listOf("largeImage", "image", "previewImage", "mp4Vertical")) {
                val v = garb.optString(k)
                if (v.startsWith("http")) {
                    garb.put(k, SpaceHeaderWebHook.SENTINEL_IMAGE)
                    changed = true
                }
            }
        }
        if (changed) Logger.i(TAG, "space_cover: header -> sentinel (web)")
        return changed
    }

    /** 本地头图的真实像素尺寸（`0 to 0` = 读不到）。缓存，只解一次 bounds。 */
    private var sizeCache: Pair<Int, Int>? = null

    private fun localSize(): Pair<Int, Int> {
        sizeCache?.let { return it }
        val f = localFile() ?: return 0 to 0
        val opt = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { android.graphics.BitmapFactory.decodeFile(f.absolutePath, opt) }
        val r = opt.outWidth to opt.outHeight
        if (r.first > 0 && r.second > 0) sizeCache = r
        return r
    }

    /** 9.20+ 的空间页实现（Compose 图片加载器不接受 file:// 头图）。 */
    private fun modernHost(): Boolean {
        val ctx = Prefs.appContext ?: return false
        val code = runCatching {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo("tv.danmaku.bili", 0).versionCode
        }.getOrDefault(0)
        return code >= 9200000
    }

    /**
     * **诊断：把 `data` 里所有 `/bfs/` URL 的路径全打出来**（只打前 40 条）。
     *
     * 9.21 的 `/x/v2/space` 没有 `header` 字段，头图到底来自哪个键必须实测确认，
     * 不能靠猜 —— 猜错的表现就是「改了 JSON 但页面还是原图」。
     */
    internal fun dumpImagePaths(data: JSONObject) {
        // 2026-12-12 审核 P1-1：dump.json 含用户空间页的 card/images/setting 片段，
        // 只在 debug 包落盘；发布包不写 /sdcard。
        if (!com.bilipnp.app.core.util.DebugMode.on) return
        if (dumpDone) return
        dumpDone = true
        // ★ 日志会被脱敏（JSON 里有长数字/URL），所以直接落文件。
        runCatching {
            val ctx = Prefs.appContext ?: return@runCatching
            val dir = ctx.getExternalFilesDir("space") ?: return@runCatching
            val sb = StringBuilder()
            sb.append("keys=").append(data.keys().asSequence().joinToString(",")).append("\n\n")
            for (k in listOf(
                "fans_dress", "card", "images", "setting", "vip_space_label", "fans_effect",
            )) {
                val v = data.opt(k)
                if (v != null && v != JSONObject.NULL) {
                    sb.append("=== ").append(k).append(" ===\n").append(v.toString()).append("\n\n")
                }
            }
            File(dir, "dump.json").writeText(sb.toString())
        }
    }

    @Volatile
    private var dumpDone = false

    private fun walkUrls(obj: Any?, path: String, out: MutableList<String>) {
        if (out.size >= 40) return
        when (obj) {
            is JSONObject -> for (k in obj.keys().asSequence().toList()) {
                walkUrls(obj.opt(k), if (path.isEmpty()) k else "$path.$k", out)
            }
            is JSONArray -> for (i in 0 until minOf(obj.length(), 4)) {
                walkUrls(obj.opt(i), "$path[$i]", out)
            }
            is String -> if (obj.contains("/bfs/") && out.size < 40) {
                out.add(path + "=" + obj.substringAfterLast('/').take(28))
            }
        }
    }

    /** 递归替换 `data` 里的头图 URL；有改动返回 true。 */
    internal fun apply(data: JSONObject): Boolean {
        //   根因：`SpaceJsonFeature.needSpaceRewrite()` 只在**装钩时**判断一次，
        //   关闭开关后钩子仍在跑，而 `apply()` / `applyForWeb()` 里没有二次检查。
        //   这里补上运行时判定：开关关掉就一律不动。
        if (!switchOn()) return false
        //   根因：这里**只判开关、没判空间主人**。`/x/v2/space` 是所有用户空间共用
        //   接口，别人空间的数据流进来时同样命中这些 URL 字段，整页被换成本地图。
        //   修法：响应体里带 `mid`（`data.mid` / `data.card.mid`）时，必须等于
        //   自己的 mid 才改写；`SelfMid` 拿不到自己 mid 时宁可不动（不能错杀别人空间）。
        val ownerMid = data.optLong("mid", 0L).takeIf { it > 0L }
            ?: data.optJSONObject("card")?.optLong("mid", 0L)?.takeIf { it > 0L }
            ?: 0L
        val self = SelfMid.get()
        // 2027-01-02：改成 fail-closed —— 拿不到主人 mid、或拿不到自己 mid，一律不动（宁可这次不换，
        //   也不能把别人的空间头图换掉）。原条件在 ownerMid==0 / self 为空时会放行。
        if (ownerMid <= 0L || self.isBlank() || ownerMid.toString() != self) {
            if (probe++ < 6) {
                Logger.i(TAG, "space_cover: skip space (not self/unknown) mid=$ownerMid selfBlank=${self.isBlank()}")
            }
            return false
        }
        dumpImagePaths(data)
        val local = serveUrl() ?: return false
        var changed = false
        // ★ 显式命中旧空间接口的结构：`data.images.img_url`（7.4.0 空间页头图）。
        //   通用 walk 的键名白名单命中不了 `img_url` 这种写法，所以先按结构点掉。
        // `data.images.imgUrl`：默认头图。用户戴了粉丝装扮时页面不看它，
        // 但不戴装扮的用户要靠它 —— 两处都换才能覆盖两种情况。
        data.optJSONObject("images")?.let { imgs ->
            for (k in listOf("imgUrl", "night_imgurl")) {
                if (imgs.optString(k).startsWith("http")) {
                    imgs.put(k, local)
                    changed = true
                }
            }
        }
        // ★★ 2026-12-07 **9.21 H5 空间头图的真实来源**（真机 dump 实证）：
        //   `data.images.collection_top_simple.top.result[i].item.image.long_image`
        //   （以及同级的 `cover` / `item.cover` / `image.default_image`）。
        //   截图里的「初音未来周年纪念 NO.101139」就出自这里 —— 只改 `images.imgUrl`
        //   没用，那个是**默认头图**，用户戴了粉丝装扮时页面根本不看它。
        data.optJSONObject("images")?.optJSONObject("collection_top_simple")?.let { cts ->
            val arr = cts.optJSONObject("top")?.optJSONArray("result")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    // ★ 只换 `item.image`（页面渲染头图用的就是这里的 long_image /
                    //   default_image）。**不动 `cover`**：那是列表/缩略图用的，
                    //   一起换会让页面拿不到可用图而变空白（真机实证）。
                    r.optJSONObject("item")?.optJSONObject("image")?.let { img ->
                        for (k in listOf("default_image", "long_image")) {
                            val old = img.optString(k)
                            if (old.startsWith("http")) {
                                // ★ 记下官方原图，供「关掉开关」时还原（见 [originUrl]）。
                                rememberOrigin(old)
                                img.put(k, local)
                                changed = true
                            }
                        }
                        // ★★ 2026-12-07 「头图上面没有显示出来，应该和官方一样上面
                        //   显示是全的」—— 页面按 `width/height` 算展示区，声明尺寸与实际
                        //   文件不一致就会裁掉顶部。这里把尺寸改成**本地文件的真实尺寸**。
                        val (w, h) = localSize()
                        if (w > 0 && h > 0 && changed) {
                            img.put("width", w)
                            img.put("height", h)
                            Logger.i(TAG, "space_cover: image size -> " + w + "x" + h)
                        }
                    }
                }
            }
            if (changed) Logger.i(TAG, "space_cover: collection_top_simple image -> local")
        }
        // `data.card`（9.21 H5 空间页实测：没有 header，头图在 card/space 里）
        data.optJSONObject("card")?.let { card ->
            // ★ 2026-12-16 修复：**不能动 `card.face`** —— 那是用户头像地址，不是空间头图！
            //   真机日志：点头像看大图时头像加载器请求
            //   `bilipnp_space_header.webp@360w_360h_1e_1c_85q.avif` → 404 → 大图页白色空白。
            //   头图字段只有 space/cover/img/banner/top_photo/back 这些。
            for (k in listOf("space", "cover", "img", "banner", "top_photo", "back")) {
                val v = card.optString(k)
                if (v.startsWith("http") && looksLikeImage(v)) {
                    card.put(k, local)
                    changed = true
                }
            }
            card.optJSONObject("space")?.let { sp ->
                for (k in listOf("s_img", "l_img", "cover", "img")) {
                    val v = sp.optString(k)
                    if (v.startsWith("http") && looksLikeImage(v)) {
                        sp.put(k, local)
                        changed = true
                    }
                }
            }
        }
        // `data.space.s_img / l_img`（`/x/web-interface/card` 实测结构，2026-11-13）
        data.optJSONObject("space")?.let { sp ->
            for (k in listOf("s_img", "l_img", "cover", "img")) {
                val v = sp.optString(k)
                if (v.startsWith("http") && looksLikeImage(v)) {
                    sp.put(k, local)
                    changed = true
                }
            }
        }
        // 只认明确的头图字段，不再对任意嵌套对象/数组做「看起来像图片就换」——
        // 那会把勋章、挂件、小图标一起换成本地头图，表现为空间页图标全裂。
        for (k in listOf("top_photo", "cover", "header", "banner", "back")) {
            val v = data.optString(k)
            if (v.startsWith("http") && looksLikeImage(v)) {
                data.put(k, local)
                changed = true
            }
        }
        if (changed) Logger.i(TAG, "space_cover: served local header for this device")
        return changed
    }

    private fun looksLikeImage(url: String): Boolean {
        val u = url.substringBefore('?').lowercase()
        return u.endsWith(".jpg") || u.endsWith(".jpeg") || u.endsWith(".png") ||
            u.endsWith(".webp") || u.endsWith(".gif")
    }
}
