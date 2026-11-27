package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoBridge
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/**
 * 批次8 · A 区「解锁番剧限制 / 解除版权番剧下载限速」的运行期半边（site 58）。
 *
 * ## 口径（用户 2026-10-15 明确）
 * 「有公共的解析服务器，让用户自己填就行了」⇒ 本模块**自己**向**用户填的**服务器发请求。
 * 服务器地址仍由 `UnlockAction.editServer` 分四个区（hk/th/tw/cn）写入本模块 SP，
 * 空 = 该区不接管。模块**不带任何内置地址**，也不替用户选服务器。
 *
 * ## 干了什么
 * 钩 PGC 的 `PlayURLMoss#playView(PlayViewReq)`（番剧/影剧）与 `#playViewComic`（漫画）：
 *
 * 1. 读请求上的 `getDownload()` —— 「解除版权番剧下载限速」只在**下载请求**上接管；
 * 2. 按区挑一个填了服务器的区（[UnlockPolicy.AREAS] 顺序），拼 playurl URL（契约见 [ParseRequestPolicy]）；
 * 3. 起后台线程 GET 一次，`code==0` 才继续；
 * 4. 老 REST 形态（`data.dash.video[]`）先由 [ParseRequestPolicy.adaptPlayUrlJson] 搬成
 *    `video_info.stream_list[].dash_video` 形态，再用 [ProtoBridge] 按字段名反射填进
 *    `PlayViewReply$Builder`；
 * 5. 装出来的 reply **顶替**宿主自己的响应。
 *
 * ## 时序（两段式，避免白发一次请求）
 * 1. `plan()` 纯判定 + 拼 URL（不发请求）；
 * 2. 判定要接管 ⇒ 先向服务器发请求，拿到可用 reply 就**直接返回、不调 `chain.proceed()`**；
 *    拿不到才调 `chain.proceed()` 让宿主自己发。
 *
 * ## 失败时的行为（刻意选择）
 * 服务器不可达 / code≠0 / 字段一个都对不上 / 该区没填服务器 / 两个开关都没开 ⇒
 * **回退宿主响应**（`chain.proceed()`）。与 site57 搜索不同：搜索在本区本来就没有结果，
 * 空响应与「没开功能」观感一致；playurl 拿不到解锁地址时，宿主自己那份（受限的）响应
 * 至少还能播，丢掉它只会把「受限」变成「播不了」。
 *
 * ## 线程
 * 网络同步阻塞在钩子里（与 site57 一致）：宿主本来就在自己的工作线程上发 playurl 请求，
 * 这里再起线程反而要处理「钩子已返回、响应才到」的时序；`HttpText` 有 5s/8s 超时上限。
 */
internal object PlayServerFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 58

    private const val PGC_MOSS_CLASS = "com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss"
    private const val PGC_REQ_CLASS = "com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq"

    private const val METHOD_PLAY_VIEW = "playView"
    private const val METHOD_PLAY_VIEW_COMIC = "playViewComic"

    private const val GATE_OFF = "play server: gate off (roam master/feature off, no server, or both switches off)"
    private const val CLASS_MISSING = "play server: PGC PlayURLMoss not found"
    private const val METHOD_MISSING = "play server: playView(PlayViewReq) with a return value not found"

    const val SIG_PGC = "roam.play_server.pgc(PlayURLMoss.playView)"
    const val SIG_PGC_COMIC = "roam.play_server.pgc(PlayURLMoss.playViewComic)"

    /** 菜单里那条状态行的标题。 */
    const val TITLE_FOR_MENU = "番剧解析状态"

    /** 最近一次结果（只用于菜单摘要，不含 epId/avid 等标识）。 */
    @Volatile
    private var lastNote: String = ""

    fun mainFuncOn(): Boolean = Prefs.bool(Prefs.K_ROAM_MAIN_FUNC)

    fun fixDownloadOn(): Boolean = Prefs.bool(Prefs.K_ROAM_FIX_DOWNLOAD)

    /** 该区用户填的服务器（空 = 不启用该区）。键名与「解析服务器」菜单行同一来源。 */
    private fun serverOf(area: String): String? =
        UnlockAction.serverKeyOf(area)?.let { Prefs.string(it) }

    /** 四个区里填了合法服务器的那些（区码 → 服务器地址）。 */
    fun activeServers(): Map<String, String> =
        UnlockPolicy.activeServers(UnlockPolicy.AREAS.associateWith { serverOf(it) })

    fun enabled(): Boolean =
        RoamFeature.enabled() && (mainFuncOn() || fixDownloadOn()) && activeServers().isNotEmpty()

    fun summary(): String {
        val areas = activeServers().keys
        val note = lastNote
        val base = buildString {
            append(if (mainFuncOn()) "解锁番剧限制 开" else "解锁番剧限制 关")
            append(" · ")
            append(if (fixDownloadOn()) "下载限速 开" else "下载限速 关")
            append(" · 服务器 ")
            append(if (areas.isEmpty()) "未填写" else areas.joinToString(" ") { UnlockPolicy.AREA_LABELS[it] ?: it })
        }
        return if (note.isEmpty()) base else "$base（最近：$note）"
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(SIG_PGC, resolved = false, armed = false, reason = GATE_OFF)
            register(SIG_PGC_COMIC, resolved = false, armed = false, reason = GATE_OFF)
            return
        }

        val moss = runCatching { Class.forName(PGC_MOSS_CLASS, false, cl) }.getOrNull()
        if (moss == null) {
            register(SIG_PGC, resolved = false, armed = false, reason = CLASS_MISSING)
            register(SIG_PGC_COMIC, resolved = false, armed = false, reason = CLASS_MISSING)
            return
        }

        arm(xp, cl, moss, METHOD_PLAY_VIEW, SIG_PGC)
        arm(xp, cl, moss, METHOD_PLAY_VIEW_COMIC, SIG_PGC_COMIC)

        Logger.i("roam", "play_server: ${summary()}")
    }

    private fun arm(xp: XposedInterface, cl: ClassLoader, moss: Class<*>, methodName: String, sig: String) {
        val method = moss.declaredMethods.firstOrNull {
            it.name == methodName && it.parameterCount == 1 &&
                it.parameterTypes[0].name == PGC_REQ_CLASS && it.returnType != Void.TYPE
        }
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = METHOD_MISSING)
            return
        }
        runCatching { method.isAccessible = true }

        val replyClass = method.returnType
        val builderClass = runCatching { Class.forName("${replyClass.name}\$Builder", false, cl) }.getOrNull()
        if (builderClass == null) {
            register(sig, resolved = false, armed = false, reason = "play server: ${replyClass.simpleName} builder not found")
            return
        }

        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { chain ->
                    val plan = plan(chain.getArg(0))
                    if (plan == null) {
                        chain.proceed()
                    } else {
                        val reply = fetchReply(plan.url, builderClass, plan.area, plan.download)
                        // 服务器拿不到 ⇒ 现在才让宿主自己发请求（不是「已发出再丢弃」）
                        reply ?: chain.proceed()
                    }
                }
        }.exceptionOrNull()

        register(
            sig,
            resolved = true,
            armed = failure == null,
            reason = if (failure == null) {
                "armed on ${replyClass.simpleName}#$methodName"
            } else {
                "hook() failed: ${failure.javaClass.simpleName}"
            },
        )
    }

    /** 一次「改发服务器」的判定结果。null = 不动宿主。 */
    private data class Plan(val url: String, val area: String, val download: Boolean)

    /**
     * 这次请求要不要改发服务器（纯判定 + 拼 URL，不发请求）。
     *
     * 「解除版权番剧下载限速」只在**下载请求**上接管；「解锁番剧限制」一律接管。两个都关、
     * 或四个区都没填服务器 ⇒ null。
     */
    private fun plan(request: Any?): Plan? {
        val servers = activeServers()
        if (servers.isEmpty()) return null

        val isDownload = CompatReflect.callMethod(request, "getDownload") as? Boolean ?: false
        if (!mainFuncOn() && !(fixDownloadOn() && isDownload)) return null

        val area = UnlockPolicy.AREAS.firstOrNull { servers.containsKey(it) } ?: return null
        val server = servers[area] ?: return null
        if (!ParseRequestPolicy.shouldRoute(mainFuncOn(), fixDownloadOn(), isDownload, server)) return null

        val url = ParseRequestPolicy.playUrl(
            server = server,
            area = area,
            accessKey = Prefs.string(Prefs.K_ROAM_ACCESS_KEY),
            params = ParseRequestPolicy.paramsOf(request),
        ) ?: return null

        return Plan(url, area, isDownload)
    }

    private fun fetchReply(url: String, builderClass: Class<*>, area: String, download: Boolean): Any? {
        val body = HttpText.getText(url) ?: run {
            Logger.w("roam", "play_server: request failed area=$area hostLen=${hostLen(url)}")
            lastNote = "服务器不可达"
            return null
        }
        val root = runCatching { JSONObject(body) }.getOrNull() ?: run {
            Logger.w("roam", "play_server: response is not json area=$area")
            lastNote = "服务器返回的不是 JSON"
            return null
        }
        val code = root.optInt("code", -1)
        if (code != 0) {
            Logger.w("roam", "play_server: code=$code area=$area")
            lastNote = "服务器返回 code=$code"
            return null
        }
        val data = root.optJSONObject("data") ?: root
        val adapted = ParseRequestPolicy.adaptPlayUrlJson(data) ?: run {
            Logger.w("roam", "play_server: no usable video in response area=$area")
            lastNote = "服务器没给可用地址"
            return null
        }

        val builder = CompatReflect.callStatic(builderClass, "newBuilder") ?: return null
        val hits = ProtoBridge.fill(builder, adapted)
        if (hits <= 0) {
            Logger.w("roam", "play_server: no field matched area=$area")
            lastNote = "服务器字段名与 7.4.0 对不上"
            return null
        }
        val built = CompatReflect.callMethod(builder, "build") ?: return null
        lastNote = "已接管（$hits 个字段）"
        Logger.i("roam", "play_server: routed area=$area download=$download fields=$hits")
        return built
    }

    private fun hostLen(url: String): Int {
        val start = url.indexOf("://") + 3
        if (start < 3) return 0
        val end = url.indexOf('/', start).let { if (it < 0) url.length else it }
        return (end - start).coerceAtLeast(0)
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, sig, resolved = resolved, armed = armed, reason = reason)
    }
}
