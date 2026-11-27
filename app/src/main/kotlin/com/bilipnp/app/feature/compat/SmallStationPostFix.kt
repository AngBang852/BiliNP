package com.bilipnp.app.feature.compat

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * 批次2 site4「小站图文 / Opus 帖子」（上游 bili-part-fix SmallStationPostFix 语义移植）。
 *
 * 无 hook 面：ComposeActivity resume（site9 枢纽）→ 动态详情 Fragment 占位文本
 * 「小站图文内容…最新版本」识别 → web-dynamic opus/detail 拉取正文并原生重建
 * （标题/段落/图片/分隔线，图片点击弹原生大图 Dialog）。
 *
 * 锚点 7.4.0 实测（2026-10-14 dump）：
 * - DynamicDetailFragment 字段 m=DynamicDetailViewModel（c18.cls.txt:2078462）
 * - DynamicDetailViewModel.i2()Ljava/lang/String;（c18.cls.txt:728742）
 */
internal object SmallStationPostFix {
    private const val F = HookRegistry.FEATURE_COMPAT
    private const val SITE = 4

    internal const val COMPOSE_ACTIVITY = "com.bilibili.lib.ui.ComposeActivity"
    internal const val DETAIL_FRAGMENT = "com.bilibili.bplus.followinglist.detail.DynamicDetailFragment"
    private const val BILI_ACCOUNTS = "com.bilibili.lib.accounts.BiliAccounts"
    private const val BILI_IMAGE_VIEW = "com.bilibili.lib.image2.view.BiliImageView"
    private const val BILI_IMAGE_LOADER = "com.bilibili.lib.image2.BiliImageLoader"
    internal const val MARKER_TITLE = "小站图文内容"
    internal const val MARKER_VERSION = "最新版本"
    internal const val PLACEHOLDER_ID = "dy_no_content"
    internal val RETRY_DELAYS_MS = longArrayOf(250L, 700L, 1500L, 3200L)
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val UA = "Mozilla/5.0 BiliDroid/7.4.0"

    private val main = Handler(Looper.getMainLooper())
    private val network: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BiliNP-small-station").apply { isDaemon = true }
    }
    private val cache = Cache(maxEntries = 64, ttlMs = 30L * 60L * 1000L, negativeTtlMs = 45L * 1000L)
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val rendered = java.util.Collections.synchronizedMap(java.util.WeakHashMap<ViewGroup, String>())

    private var biliImageViewClass: Class<*>? = null
    private var appClassLoader: ClassLoader? = null

    fun install(xp: XposedInterface, cl: ClassLoader) {
        @Suppress("UNUSED_PARAMETER") val xposed = xp
        if (!Prefs.bool(Prefs.K_COMPAT_SMALL_STATION)) {
            HookRegistry.register(F, SITE, "small-station resume-driven repair", resolved = true,
                armed = false, reason = "disabled by user (compat.small_station=false)")
            return
        }
        var armed = false
        val reasons = ArrayList<String>()
        try {
            appClassLoader = cl
            biliImageViewClass = cl.loadClass(BILI_IMAGE_VIEW)
            armed = true
        } catch (t: Throwable) {
            reasons.add("class: ${t.javaClass.simpleName}")
        }
        if (armed) {
            PartFixResumeHub.register(COMPOSE_ACTIVITY) { activity ->
                PartFixResumeHub.scheduleRetry(activity, RETRY_DELAYS_MS, ::repairActivity)
            }
            reasons.add("resume-driven via site9 hub")
        }
        HookRegistry.register(F, SITE, "small-station resume-driven repair", resolved = true,
            armed = armed, reason = reasons.joinToString(";"))
    }

    // ---------------------------------------------------------------- repair

    internal fun repairActivity(activity: Any): Boolean {
        val manager = CompatReflect.callMethod(activity, "getSupportFragmentManager") ?: return false
        val value = CompatReflect.callMethod(manager, "getFragments") as? List<*> ?: return false
        for (fragment in value) {
            if (fragment != null && DETAIL_FRAGMENT == fragment.javaClass.name) {
                return repairFragment(fragment)
            }
        }
        return false
    }

    internal fun isSmallStationMarker(text: CharSequence?): Boolean {
        if (text == null) return false
        val s = text.toString()
        return s.contains(MARKER_TITLE) && s.contains(MARKER_VERSION)
    }

    /** 纯逻辑：opus dynamic id 校验（1-9 开头 6-20 位）。 */
    internal fun isValidDynamicId(value: String?): Boolean =
        value != null && Regex("[1-9][0-9]{5,19}").matches(value)

    private fun repairFragment(fragment: Any): Boolean {
        try {
            val root = CompatReflect.callMethod(fragment, "getView") as? View ?: return false
            val id = root.resources.getIdentifier(PLACEHOLDER_ID, "id", "tv.danmaku.bili")
            // 上游语义：占位不是「小站图文」TextView 时视为无需处理（true=重试链停止）。
            val placeholder = root.findViewById<View>(id) as? TextView ?: return true
            if (!isSmallStationMarker(placeholder.text)) return true
            val host = placeholder.parent as? ViewGroup ?: return false

            val viewModel = CompatReflect.getField(fragment, "m") ?: return false
            val dynamicId = CompatReflect.callMethod(viewModel, "i2")?.toString() ?: return false
            if (!isValidDynamicId(dynamicId)) return false
            if (dynamicId == rendered[host]) return true

            val cached = cache.get(dynamicId)
            if (cached.present) {
                if (cached.value != null) render(host, placeholder, dynamicId, cached.value)
                return true
            }
            if (!inFlight.add(dynamicId)) return true
            val appContext = root.context.applicationContext
            network.execute {
                try {
                    val result = fetch(appContext, dynamicId)
                    if (result != null && result.blocks.isNotEmpty()) {
                        cache.put(dynamicId, result)
                        main.post {
                            try {
                                if (placeholder.parent === host &&
                                    isSmallStationMarker(placeholder.text)
                                ) {
                                    render(host, placeholder, dynamicId, result)
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    } else {
                        cache.put(dynamicId, null)
                    }
                } catch (_: Throwable) {
                } finally {
                    inFlight.remove(dynamicId)
                }
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    // ---------------------------------------------------------------- render

    private fun render(host: ViewGroup, placeholder: View, dynamicId: String, content: PostContent) {
        if (dynamicId == rendered[host]) return
        try {
            val context = host.context
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.START
            }
            val horizontal = dp(host, 18)
            column.setPadding(horizontal, dp(host, 8), horizontal, dp(host, 18))

            if (content.title.isNotEmpty()) {
                val title = TextView(context).apply {
                    text = content.title
                    textSize = 21f
                    setTextColor(resolveTextColor(context, android.R.attr.textColorPrimary, Color.WHITE))
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                }
                column.addView(
                    title,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(host, 12) },
                )
            }

            var availableWidth = host.width - horizontal * 2
            if (availableWidth <= 0) {
                availableWidth = host.resources.displayMetrics.widthPixels - horizontal * 2
            }
            for (block in content.blocks) {
                when (block.type) {
                    Block.TEXT -> {
                        val text = TextView(context).apply {
                            text = block.text
                            textSize = 17f
                            setTextColor(
                                resolveTextColor(context, android.R.attr.textColorPrimary, Color.WHITE)
                            )
                            setLineSpacing(0f, 1.25f)
                        }
                        column.addView(
                            text,
                            LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { bottomMargin = dp(host, 14) },
                        )
                    }

                    Block.IMAGE -> {
                        val image =
                            biliImageViewClass?.getConstructor(Context::class.java)
                                ?.newInstance(context) as? View ?: return
                        var height = if (block.width > 0 && block.height > 0) {
                            Math.round(availableWidth * (block.height.toFloat() / block.width))
                        } else {
                            availableWidth
                        }
                        height = max(dp(host, 140), min(height, dp(host, 760)))
                        image.layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, height,
                        ).apply { bottomMargin = dp(host, 14) }
                        image.setBackgroundColor(Color.rgb(40, 40, 40))
                        image.contentDescription = "图文帖子图片，点击查看大图"
                        image.setOnClickListener { v -> showPictureDialog(v, content.pictures) }
                        column.addView(image)
                        runCatching { loadWithBiliImageLoader(host, image, block.url) }
                    }

                    else -> {
                        val line = View(context)
                        line.setBackgroundColor(
                            resolveTextColor(context, android.R.attr.textColorSecondary, Color.GRAY)
                        )
                        column.addView(
                            line,
                            LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(host, 1),
                            ).apply {
                                topMargin = dp(host, 8)
                                bottomMargin = dp(host, 18)
                            },
                        )
                    }
                }
            }

            host.layoutParams?.let {
                it.height = ViewGroup.LayoutParams.WRAP_CONTENT
                host.layoutParams = it
            }
            host.removeAllViews()
            host.background = null
            host.addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
            rendered[host] = dynamicId
            host.requestLayout()
            host.invalidate()
        } catch (_: Throwable) {
        }
    }

    private fun showPictureDialog(anchor: View, pictures: List<Picture>) {
        if (pictures.isEmpty()) return
        try {
            val dialog = Dialog(anchor.context)
            val scroll = ScrollView(anchor.context)
            scroll.setBackgroundColor(Color.rgb(20, 20, 20))
            val column = LinearLayout(anchor.context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val padding = dp(anchor, 12)
            column.setPadding(padding, padding, padding, padding)
            scroll.addView(
                column,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            val width = anchor.resources.displayMetrics.widthPixels - padding * 2
            for (picture in pictures) {
                val image = biliImageViewClass?.getConstructor(Context::class.java)
                    ?.newInstance(anchor.context) as? View ?: return
                var height = if (picture.width > 0 && picture.height > 0) {
                    Math.round(width * (picture.height.toFloat() / picture.width))
                } else {
                    width
                }
                height = max(dp(anchor, 160), min(height, dp(anchor, 900)))
                column.addView(
                    image,
                    LinearLayout.LayoutParams(width, height).apply { bottomMargin = padding },
                )
                runCatching { loadWithBiliImageLoader(anchor, image, picture.url) }
            }
            dialog.setContentView(scroll)
            dialog.setCanceledOnTouchOutside(true)
            dialog.show()
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        } catch (_: Throwable) {
        }
    }

    // ----------------------------------------------------------------- fetch

    private fun fetch(context: Context, dynamicId: String): PostContent? {
        val endpoint =
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/opus/detail?id=$dynamicId"
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", UA)
            connection.setRequestProperty("Referer", "https://www.bilibili.com/")
            val cookies = accountCookies(context)
            if (cookies.isNotEmpty()) connection.setRequestProperty("Cookie", cookies)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val envelope = JSONObject(String(readBounded(connection), Charsets.UTF_8))
            return parseOpusDetail(envelope, dynamicId)
        } finally {
            connection.disconnect()
        }
    }

    /** 纯逻辑：opus/detail 信封 → 帖子内容（code==0 + data.item + id_str 匹配）。 */
    internal fun parseOpusDetail(envelope: JSONObject, dynamicId: String): PostContent? {
        if (envelope.optInt("code", -1) != 0) return null
        val item = envelope.optJSONObject("data")?.optJSONObject("item") ?: return null
        if (dynamicId != item.optString("id_str")) return null

        var title = ""
        val blocks = ArrayList<Block>()
        val pictures = ArrayList<Picture>()
        val modules = item.optJSONArray("modules") ?: return null
        for (i in 0 until modules.length()) {
            val module = modules.optJSONObject(i) ?: continue
            val moduleTitle = module.optJSONObject("module_title")
            if (moduleTitle != null && title.isEmpty()) {
                title = moduleTitle.optString("text", "").trim()
            }
            val paragraphs = module.optJSONObject("module_content")
                ?.optJSONArray("paragraphs") ?: continue
            for (j in 0 until paragraphs.length()) {
                val paragraph = paragraphs.optJSONObject(j) ?: continue
                when (paragraph.optInt("para_type", 0)) {
                    2 -> {
                        val values = paragraph.optJSONObject("pic")?.optJSONArray("pics") ?: continue
                        for (k in 0 until values.length()) {
                            val value = values.optJSONObject(k) ?: continue
                            val url = value.optString("url", "")
                            if (!isHttpUrl(url)) continue
                            val picture = Picture(url, value.optInt("width"), value.optInt("height"))
                            pictures.add(picture)
                            blocks.add(Block.image(picture))
                        }
                    }

                    3 -> blocks.add(Block.line())

                    else -> {
                        val text = paragraphText(paragraph)
                        if (text.trim().isNotEmpty()) blocks.add(Block.text(text))
                    }
                }
            }
        }
        return if (blocks.isEmpty()) null else PostContent(title, blocks, pictures)
    }

    /** 纯逻辑：富文本段落 → 纯文本（word.words + rich.text 串联）。 */
    internal fun paragraphText(paragraph: JSONObject): String {
        val nodes = paragraph.optJSONObject("text")?.optJSONArray("nodes") ?: return ""
        val result = StringBuilder()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val word = node.optJSONObject("word")
            if (word != null) {
                result.append(word.optString("words", ""))
                continue
            }
            val rich = node.optJSONObject("rich")
            if (rich != null) result.append(rich.optString("text", ""))
        }
        return result.toString()
    }

    /** 宿主登录态 Cookie（BiliAccounts.getAccountCookie().a 列表，cookie 对象 a=name b=value）。 */
    private fun accountCookies(context: Context): String = runCatching {
        val cl = appClassLoader ?: return ""
        val accountsClass = cl.loadClass(BILI_ACCOUNTS)
        val accounts = CompatReflect.callStatic(accountsClass, "get", context) ?: return ""
        val cookieInfo = CompatReflect.callMethod(accounts, "getAccountCookie") ?: return ""
        val rawCookies = CompatReflect.getField(cookieInfo, "a") as? List<*> ?: return ""
        val value = StringBuilder()
        for (cookie in rawCookies) {
            if (cookie == null) continue
            val name = CompatReflect.getField(cookie, "a") as? String ?: continue
            val cookieValue = CompatReflect.getField(cookie, "b") as? String ?: continue
            if (value.isNotEmpty()) value.append("; ")
            value.append(name).append('=').append(cookieValue)
        }
        value.toString()
    }.getOrDefault("")

    private fun readBounded(connection: HttpURLConnection): ByteArray {
        BufferedInputStream(connection.inputStream).use { input ->
            val output = ByteArrayOutputStream(32 * 1024)
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                total += count
                if (total > MAX_RESPONSE_BYTES) error("opus response too large")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }

    private fun loadWithBiliImageLoader(contextView: View, image: View, rawUrl: String) {
        val url = if (rawUrl.startsWith("http://")) {
            "https://" + rawUrl.substring("http://".length)
        } else {
            rawUrl
        }
        val loaderClass = appClassLoader?.loadClass(BILI_IMAGE_LOADER)
            ?: error("BiliImageLoader")
        val loader = loaderClass.getField("INSTANCE").get(null)
        var builder: Any = CompatReflect.callMethod(loader, "with", contextView.context)
            ?: error("BiliImageLoader.with returned null")
        CompatReflect.callMethod(builder, "url", url)?.let { builder = it }
        runCatching { CompatReflect.callMethod(builder, "smallCacheStrategy")?.let { builder = it } }
        var into: java.lang.reflect.Method? = null
        for (method in builder.javaClass.methods) {
            val p = method.parameterTypes
            if (method.name == "into" && p.size == 1 && p[0].isAssignableFrom(image.javaClass)) {
                into = method
                break
            }
        }
        into ?: error("ImageRequestBuilder.into")
        into.isAccessible = true
        into.invoke(builder, image)
    }

    // --------------------------------------------------------------- helpers

    private fun isHttpUrl(value: String): Boolean =
        value.startsWith("http://") || value.startsWith("https://")

    private fun resolveTextColor(context: Context, attribute: Int, fallback: Int): Int {
        val values = context.obtainStyledAttributes(intArrayOf(attribute))
        return try {
            values.getColor(0, fallback)
        } finally {
            values.recycle()
        }
    }

    private fun dp(view: View, value: Int): Int =
        Math.round(value * view.resources.displayMetrics.density)

    internal class Picture(val url: String, val width: Int, val height: Int)

    internal class Block(
        val type: Int,
        val text: String,
        val url: String,
        val width: Int,
        val height: Int,
    ) {
        companion object {
            internal const val TEXT = 1
            internal const val IMAGE = 2
            internal const val LINE = 3

            internal fun text(value: String) = Block(TEXT, value, "", 0, 0)
            internal fun image(picture: Picture) =
                Block(IMAGE, "", picture.url, picture.width, picture.height)

            internal fun line() = Block(LINE, "", "", 0, 0)
        }
    }

    internal class PostContent(val title: String, val blocks: List<Block>, val pictures: List<Picture>)

    /** 上游 MemoryCache 语义：容量 LRU + 正值 TTL + 负值（空结果）独立短 TTL。 */
    internal class Cache(
        private val maxEntries: Int,
        private val ttlMs: Long,
        private val negativeTtlMs: Long,
    ) {
        class Lookup<T>(val present: Boolean, val value: T?)

        private data class Entry(val value: PostContent?, val at: Long)

        private val map = LinkedHashMap<String, Entry>()

        @Synchronized
        fun get(key: String): Lookup<PostContent> {
            val e = map[key] ?: return Lookup(false, null)
            val ttl = if (e.value == null) negativeTtlMs else ttlMs
            if (System.currentTimeMillis() - e.at > ttl) {
                map.remove(key)
                return Lookup(false, null)
            }
            return Lookup(true, e.value)
        }

        @Synchronized
        fun put(key: String, value: PostContent?) {
            map.remove(key) // LinkedHashMap 访问序重插=LRU
            if (map.size >= maxEntries) {
                val eldest = map.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
            map[key] = Entry(value, System.currentTimeMillis())
        }
    }
}
