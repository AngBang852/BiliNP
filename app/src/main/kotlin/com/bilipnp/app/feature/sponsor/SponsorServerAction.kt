package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL

/**
 * 「服务器连接」页的动作层（2026-11-04）：探活 / 启停 / 自定义 / 重置。
 *
 * 纯逻辑尽量留在 [SponsorServer]（JVM 可测），这里只做三件事：
 * **写配置、发一次探活请求、回一句人话**。
 *
 * 探活是**用户点出来的**，不做后台轮询 —— 静默联网不在本功能的设计里。
 */
internal object SponsorServerAction {

    /** 探活打哪个路径：用标注接口（服务端一定有），404 也算「活着」。 */
    private const val PROBE_PATH = "/api/videoLabels/70e3"

    private const val PROBE_TIMEOUT_MS = 5_000

    /** 「当前节点」一行话。 */
    fun currentText(): String {
        val list = SponsorServer.candidates(SponsorServer.disabled(), SponsorServer.custom())
        val act = SponsorServer.active()
        val name = SponsorServer.labelOf(act)
        return if (list.size <= 1) "$name · ${SponsorServer.hostOf(act)}（无可用备用）"
        else "$name · ${SponsorServer.hostOf(act)}（候选 ${list.size} 个）"
    }

    /** 开关行右侧的摘要文案（开关本身由 `MenuKit.switchRow` 画）。 */
    fun rowSummary(base: String): String {
        val n = SponsorServer.normalize(base) ?: return "地址无效"
        if (!SponsorServer.isEnabled(n)) return "已停用"
        return if (SponsorServer.active().equals(n, true)) {
            "使用中 · ${SponsorServer.hostOf(n)}"
        } else {
            "候选 · ${SponsorServer.hostOf(n)}"
        }
    }

    /** 保存自定义地址。空串 = 清除。返回一行人话。 */
    fun saveCustom(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            Prefs.putLocal(Prefs.K_SPONSOR_SERVER_CUSTOM, "")
            return "已清除自定义地址"
        }
        val n = SponsorServer.normalize(text) ?: return "地址无效：要 http(s)://主机[:端口]"
        Prefs.putLocal(Prefs.K_SPONSOR_SERVER_CUSTOM, n)
        Logger.i("sponsor", "server custom -> ${SponsorServer.hostOf(n)}")
        return "已保存 ${SponsorServer.hostOf(n)}"
    }

    /** 重置为官方清单：清自定义、恢复所有开关、清「当前」。 */
    fun reset(): String {
        SponsorServer.enableAll()
        Prefs.putLocal(Prefs.K_SPONSOR_SERVER_CUSTOM, "")
        Prefs.putLocal(Prefs.K_SPONSOR_SERVER_OFF, "")
        Prefs.putLocal(Prefs.K_SPONSOR_SERVER_ACTIVE, "")
        Prefs.putLocal(Prefs.K_SPONSOR_SERVER_ON_CUSTOM, true)
        Logger.i("sponsor", "server list reset to official")
        return "已重置为官方清单"
    }

    /**
     * 探活**全部候选**（后台线程，回调在主线程）。
     *
     * 判据：能拿到 HTTP 响应就算「活着」（404 = 服务端在，只是没这条数据）。
     * 连接异常/超时 = 不可用。
     */
    fun probeAll(onResult: (String) -> Unit) {
        val live = SponsorServer.candidates(SponsorServer.disabled(), SponsorServer.custom())
        if (live.isEmpty()) {
            onResult("没有可用节点")
            return
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        Thread({
            val parts = ArrayList<String>(live.size)
            var firstOk: String? = null
            for (base in live) {
                val ok = probeOne(base)
                parts.add("${SponsorServer.hostOf(base)}=${if (ok) "ok" else "fail"}")
                if (ok && firstOk == null) firstOk = base
            }
            if (firstOk != null) SponsorServer.markOk(firstOk)
            val text = parts.joinToString(" · ")
            handler.post { runCatching { onResult(text) } }
        }, "bilipnp-server-probe").apply { isDaemon = true }.start()
    }

    /** 单点探活（阻塞，仅后台线程调用）。 */
    private fun probeOne(base: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val u = URL(base + PROBE_PATH)
            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = PROBE_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("origin", SponsorServer.normalize(SponsorServer.OFFICIAL_MAIN)!!)
            }
            val code = conn.responseCode
            code in 200..499
        } catch (t: Throwable) {
            Logger.d("sponsor", "probe ${SponsorServer.hostOf(base)} failed: ${t.javaClass.simpleName}")
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}