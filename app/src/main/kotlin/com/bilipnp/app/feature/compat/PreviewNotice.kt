package com.bilipnp.app.feature.compat

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/**
 * site8：试看/充电说明横幅（源自 bili-part-fix `PreviewNotice`）。
 *
 * PlayerUniteFix 兜底拿到试看流时，把服务端的试看说明写成详情页
 * 顶部横幅；充电链接只放行 bilibili 官方域，/h5/upower/pay 重写为
 * 原生 /h5/upower/index 页。
 */
internal object PreviewNotice {

    private const val F = HookRegistry.FEATURE_COMPAT
    internal const val SITE = 8

    /**
     * ★ 9.18.0 适配（2026-11-10）：7.4.0 的 `com.bilibili.video.videodetail.VideoDetailsActivity`
     * 在 9.18.0 消失（精确查询 0 命中），统一详情页为
     * `com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity`（dexsql 实测 onCreate/onBackPressed 在位）。
     */
    internal const val ACTIVITY = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"
    internal const val TAG = "bilipnp:preview-notice"
    internal val RENDER_DELAYS_MS = longArrayOf(0L, 250L, 800L, 1600L)
    internal const val CACHE_MAX_ENTRIES = 32
    internal const val CACHE_TTL_MS = 300_000L
    internal const val CACHE_NEGATIVE_TTL_MS = 1_000L
    internal const val FALLBACK_MESSAGE = "该视频仅开放试看；完整观看取决于视频要求及当前账号权限"
    internal const val ROUTE_FAILURE_TOAST = "暂时无法打开充电页面，可从 UP 主主页查看充电条件"
    internal const val ROUTE_REQUEST_BUILDER = "com.bilibili.lib.blrouter.RouteRequest\$Builder"
    internal const val BLROUTER = "com.bilibili.lib.blrouter.BLRouter"
    internal const val HOST_CONTAINER_ID = "videoview_container_page"
    internal const val HOST_PACKAGE = "tv.danmaku.bili"

    // ★ 2026-12-04：`data class` + internal 构造器会让生成的 `copy()` 暴露成 public
    //   （Kotlin 2.2 起是错误）。加注解保持 copy 的可见性与构造器一致。
    @ConsistentCopyVisibility
    internal data class Notice internal constructor(internal val message: String, internal val link: String)

    internal class Lookup internal constructor(internal val present: Boolean, internal val value: Notice?)

    @Volatile
    internal var armed = false
        private set

    private val lock = Any()
    private val activities = WeakHashMap<Any, Boolean>()

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val notices = NoticeCache(CACHE_MAX_ENTRIES, CACHE_TTL_MS, CACHE_NEGATIVE_TTL_MS)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$ACTIVITY#resume+preview-notice"
        if (!Prefs.bool(Prefs.K_COMPAT_CHARGE_ENTRY)) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false, reason = "toggle off (compat.charge_entry)")
            return
        }
        // 挂在 site9 resume 中枢上（上游独立 hookAllMethods performResume，语义等价）。
        PartFixResumeHub.register(ACTIVITY) { act ->
            synchronized(lock) { activities[act] = true }
            schedule(act)
        }
        armed = true
        HookRegistry.register(F, SITE, sig, resolved = true, armed = true, reason = "resume hub consumer registered; banner on $HOST_CONTAINER_ID")
        Logger.i("compat", "preview-notice armed")
    }

    internal fun schedule(activity: Any) {
        PartFixResumeHub.scheduleRetry(activity, RENDER_DELAYS_MS) { a -> render(a) }
    }

    /** PlayerUniteFix 回写：aid → 试看说明（viewInfo=null 记负值，展示会被清掉）。 */
    fun update(aid: Long, viewInfo: ByteArray?) {
        if (!armed) return
        val notice = viewInfo?.let { runCatching { parseNotice(it) }.getOrNull() }
        notices.put(aid, notice)
        mainHandler.post {
            val snapshot: List<Any> = synchronized(lock) { activities.keys.filterNotNull() }
            for (act in snapshot) {
                if (videoId(act) == aid) schedule(act)
            }
        }
    }

    /** 渲染一次；true=已到终态（停止重试），false=容器未就绪（按档位重试）。 */
    internal fun render(any: Any): Boolean {
        val activity = any as? Activity ?: return true
        if (activity.isFinishing || activity.isDestroyed) return true
        val aid = videoId(activity)
        val id = activity.resources.getIdentifier(HOST_CONTAINER_ID, "id", HOST_PACKAGE)
        val found = activity.findViewById<View>(id)
        if (found !is FrameLayout) return false
        val existing = found.findViewWithTag<View>(TAG)
        val lookup = notices.lookup(aid)
        if (!lookup.present || lookup.value == null) {
            existing?.let { found.removeView(it) }
            return lookup.present
        }
        val notice = lookup.value
        val banner = existing as? TextView ?: createBanner(activity, found)
        val destination = safeDestination(notice.link)
        banner.text = notice.message + if (destination == null) "" else "  ›"
        banner.setOnClickListener(destination?.let { dest -> View.OnClickListener { openChargeRoute(activity, dest) } })
        banner.bringToFront()
        return true
    }

    private fun createBanner(activity: Activity, host: FrameLayout): TextView {
        val banner = TextView(activity)
        banner.tag = TAG
        banner.setTextSize(11f)
        banner.setTextColor(Color.WHITE)
        banner.setBackgroundColor(0xdd242424.toInt())
        val density = activity.resources.displayMetrics.density
        val padding = Math.round(8f * density)
        banner.setPadding(padding, padding / 2, padding, padding / 2)
        banner.gravity = Gravity.CENTER_VERTICAL
        host.addView(
            banner,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )
        return banner
    }

    /** viewInfo proto（unite 回包 field9）→ 文案与充电链接；纯逻辑可单测。 */
    internal fun parseNotice(viewInfo: ByteArray): Notice {
        val top = ProtoWire.read(viewInfo)
        val prompt = ProtoWire.read(ProtoWire.message(top, 2))
        val title = ProtoWire.text(ProtoWire.read(ProtoWire.message(prompt, 1)), 1)
        val subtitle = ProtoWire.text(prompt, 2)
        val button = ProtoWire.read(ProtoWire.message(prompt, 6))
        val link = ProtoWire.text(button, 6)
        var message = (title + "\n" + subtitle).trim()
        if (message.isEmpty()) message = FALLBACK_MESSAGE
        return Notice(message, link)
    }

    /** 充电链接白名单：bilibili 域与原生 scheme；/pay 重写为原生 /index 页。 */
    internal fun safeDestination(link: String): Uri? {
        val uri = runCatching { Uri.parse(link) }.getOrNull() ?: return null
        val target = safeRoute(uri.scheme, uri.host, uri.path) ?: return null
        if (target == uri.path) return uri
        return runCatching { uri.buildUpon().path(target).build() }.getOrNull()
    }

    /** 纯路由判定：返回重写后的 path 或 null（不放行）。 */
    internal fun safeRoute(scheme: String?, host: String?, path: String?): String? {
        // ★★ 2026-12-04 修（审核 P1-43）：原来 `scheme == "bilibili"` 直接 `return path`，
        //   host 与 path **都不校验** —— 服务端下发的任意 `bilibili://…` 深链都会被
        //   `BLRouter.routeTo` 执行，等于一个开放重定向面（可用来拉起任意宿主页面）。
        //   这条横幅的语义只有「充电」，所以与 https 分支共用同一套 `/h5/upower/` 白名单；
        //   不在白名单里就返回 null（按钮不可点），绝不交给路由器。
        if (scheme == "bilibili") {
            val p = path ?: return null
            if (!p.startsWith("/h5/upower/")) return null
            return if (p == "/h5/upower/pay") "/h5/upower/index" else p
        }
        if (scheme == "https" && host != null &&
            (host == "www.bilibili.com" || host.endsWith(".bilibili.com"))
        ) {
            if (path == "/h5/upower/pay") return "/h5/upower/index"
            return path
        }
        return null
    }

    private fun openChargeRoute(activity: Activity, destination: Uri) {
        val ok = runCatching {
            val loader = activity.classLoader
            val builder = CompatReflect.newInstance(Class.forName(ROUTE_REQUEST_BUILDER, false, loader), destination)
                ?: throw IllegalStateException("route builder unavailable")
            val request = CompatReflect.callMethod(builder, "build")
                ?: throw IllegalStateException("route request unavailable")
            val response = CompatReflect.callStatic(Class.forName(BLROUTER, false, loader), "routeTo", request, activity)
            if (CompatReflect.callMethod(response, "isSuccess") != true) throw IllegalStateException("charge route rejected")
            true
        }.getOrElse {
            Logger.w("compat", "preview charge route unavailable")
            false
        }
        if (!ok) Toast.makeText(activity, ROUTE_FAILURE_TOAST, Toast.LENGTH_LONG).show()
    }

    /** 详情页 aid：优先原生模型（换 P 后 intent 不变），兜底 intent。 */
    /**
     * 详情页 aid 提取（字段 y→V1()→A1()→mAvid 链，失败回退 Intent）。
     * internal 供 AutoLikeFeature（roam）复用，避免双份混淆链。
     */
    internal fun videoId(any: Any): Long {
        val activity = any as? Activity ?: return 0L
        runCatching {
            val model = CompatReflect.getField(activity, "y")
            if (model != null) {
                val network = CompatReflect.callMethod(model, "V1")
                if (network != null) {
                    val detail = CompatReflect.callMethod(network, "A1")
                    if (detail != null) {
                        val aid = CompatReflect.getField(detail, "mAvid") as? Long
                        if (aid != null && aid > 0L) return aid
                    }
                }
            }
        }
        val intent = activity.intent
        val uri = intent?.data
        return runCatching {
            if (uri != null && "video" == uri.host) {
                return@runCatching uri.lastPathSegment?.toLongOrNull() ?: 0L
            }
            if (uri?.getQueryParameter("avid") != null) {
                return@runCatching uri.getQueryParameter("avid")?.toLongOrNull() ?: 0L
            }
            if (intent != null) {
                val avid = intent.getLongExtra("avid", 0L)
                if (avid != 0L) return@runCatching avid
                return@runCatching intent.getLongExtra("aid", 0L)
            }
            0L
        }.getOrDefault(0L)
    }

    /** aid → 试看说明的小缓存（正值长 TTL、负值短 TTL、LRU）。 */
    internal class NoticeCache(
        private val maxEntries: Int,
        private val ttlMs: Long,
        private val negativeTtlMs: Long,
        private val clock: () -> Long = System::currentTimeMillis,
    ) {
        private class Entry internal constructor(internal val value: Notice?, internal val at: Long)

        private val map = LinkedHashMap<Long, Entry>(16, 0.75f, true)

        @Synchronized
        fun put(aid: Long, value: Notice?) {
            map[aid] = Entry(value, clock())
            while (map.size > maxEntries) {
                val eldest = map.keys.firstOrNull() ?: break
                map.remove(eldest)
            }
        }

        @Synchronized
        fun lookup(aid: Long): Lookup {
            val entry = map[aid] ?: return Lookup(false, null)
            val ttl = if (entry.value == null) negativeTtlMs else ttlMs
            if (clock() - entry.at > ttl) {
                map.remove(aid)
                return Lookup(false, null)
            }
            return Lookup(true, entry.value)
        }
    }
}
