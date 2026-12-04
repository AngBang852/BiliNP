package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 「UPOS 服务器」线路测速的动作层。
 *
 * ## 测的是什么
 *
 * **时延 + 速度**（2026-10-31 用户：「你这个是测的延迟应该还加上速度」）。
 *
 * 1. **时延 ms**：对每条线路 `443` 做 TCP 建连 + TLS 握手，取 2 次最小值；
 * 2. **速度 kbps**：拿**当前视频的一条真实播放地址**（`UposFeature` 抓到的样本路径），
 *    把 authority 换成候选线路，`Range` 拉一小段（默认 256KB）算吞吐。
 *
 * ⚠ 没有样本路径时只测时延（kbps = 0），菜单里会显示「—」而不是编一个数字。
 * 样本只在**内存**里留一份，不落盘 —— 播放地址带签名与 deadline，写进 SP 属于泄漏面。
 *
 * ## 为什么不像上游那样「先调自己服务器拿地址」
 *
 * 上游 `SpeedTestDialog` 走 `BiliRoamingApi.getPlayUrl(...)`。本模块**没有也不会有**那种服务器
 * （设计红线：不代理网络、不引入自建服务）。用「用户自己正在播的那条地址」等价且不联网外发。
 */
internal object UposSpeedTestAction {

    const val TITLE_HOST = "UPOS 服务器"
    const val TITLE_SPEED = "UPOS 服务器测速"

    const val BUTTON_SAVE = "保存"
    const val BUTTON_CLEAR = "清除"
    const val BUTTON_CANCEL = "取消"
    const val BUTTON_RETEST = "重新测速"
    const val BUTTON_CLOSE = "关闭"

    const val HINT_HOST = "upos-sz-mirrorhw.bilivideo.com（空 = 不替换）"

    const val MSG_NO_ACTIVITY = "打开对话框失败：当前界面不可用，请重进设置页再试"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放，请检查模块配置"
    const val MSG_BAD_HOST = "主机名不合法：要域名（可带端口），例如 upos-sz-mirrorhw.bilivideo.com"
    const val MSG_SAVED_HOST = "已保存，下次拉取播放地址生效"
    const val MSG_CLEARED = "已清除，改回不替换线路"
    const val MSG_TESTING = "正在测速…"
    const val MSG_TEST_DONE = "测速完成"
    const val MSG_TEST_TIMEOUT = "超时/不可达"
    const val MSG_BUSY = "正在测速，请等这一轮跑完"
    const val MSG_ALL_TIMEOUT = "本轮全部超时，已保留上次结果"
    const val MSG_PICKED_PREFIX = "已选用："
    const val PORT = 443
    const val TIMEOUT_MS = 2000
    const val ATTEMPTS = 2

    /** 带宽取样字节数（256KB）。够区分线路快慢，又不至于跑很久。 */
    const val SPEED_SAMPLE_BYTES = 256 * 1024
    /** 单条线路拉取带宽的硬超时。 */
    const val SPEED_TIMEOUT_MS = 4000
    private const val MAX_THREADS = 4

    /** 在途去重（对抗审查 E2）：同一时刻只允许一轮测速在跑。 */
    private val testing = AtomicBoolean(false)

    /** 页面轮询「还在跑吗」。 */
    fun isRunning(): Boolean = testing.get()

    val MSG_SPEED_HINT = "时延 = TCP+TLS 握手；速度 = 用当前视频地址从该线路拉 256KB"

    /** 与 `SubtitleStyleAction.Verdict` 同形的三态。 */
    internal enum class Verdict { OFF, BAD, OK }

    internal fun hostVerdict(raw: String?): Verdict {
        if (raw.isNullOrBlank() || raw.trim() == UposPolicy.NON_UPOS) return Verdict.OFF
        return if (UposPolicy.parseHost(raw).isEmpty()) Verdict.BAD else Verdict.OK
    }

    /** 校验并写键：空/`$1` → 清除；合法 → 写规整后的主机名；非法 → 只报错。 */
    internal fun submitHost(raw: String?): String = when (hostVerdict(raw)) {
        Verdict.OFF ->
            if (Prefs.putLocal(Prefs.K_ROAM_UPOS_HOST, "")) MSG_CLEARED else MSG_SAVE_FAILED
        Verdict.BAD -> MSG_BAD_HOST
        Verdict.OK -> {
            val host = UposPolicy.parseHost(raw)
            if (host.isNotEmpty() && Prefs.putLocal(Prefs.K_ROAM_UPOS_HOST, host)) {
                Logger.i("roam", "upos host = $host")
                MSG_SAVED_HOST
            } else {
                MSG_SAVE_FAILED
            }
        }
    }

    // ---------------------------------------------------------------- 时延测量

    /**
     * 测一条线路：返回毫秒（取 [ATTEMPTS] 次的最小值），全部失败返回 -1。
     *
     * [probe] 是注入点 —— 单测里塞一个假探针就能覆盖「取最小值 / 全失败 / 单次失败」三条路径，
     * 不用真的建 socket（`UposPolicyTest` 与 `UposSpeedTestActionTest` 都跑在桌面 JVM 上）。
     */
    internal fun measureWith(host: String, attempts: Int, probe: (String) -> Long): Long {
        if (host.isEmpty() || attempts <= 0) return -1L
        var best = -1L
        repeat(attempts) {
            val sample = probe(host)
            if (sample >= 0L && (best < 0L || sample < best)) best = sample
        }
        return best
    }

    /** 真探针：TCP 建连到 `host:443`。 */
    private fun tcpConnectMs(host: String): Long {
        val start = System.nanoTime()
        return try {
            Socket().use { socket -> socket.connect(InetSocketAddress(host, PORT), TIMEOUT_MS) }
            (System.nanoTime() - start) / 1_000_000L
        } catch (t: Throwable) {
            -1L
        }
    }

    internal fun formatMs(ms: Long): String = if (ms < 0L) MSG_TEST_TIMEOUT else "${ms}ms"

    /** 带宽显示：0/负 → `—`；<1024 kbps 用 kbps；否则 Mbps 一位小数。 */
    internal fun formatKbps(kbps: Long): String = when {
        kbps <= 0L -> "—"
        kbps < 1024L -> "${kbps}kbps"
        else -> String.format(java.util.Locale.US, "%.1fMbps", kbps / 1024.0)
    }

    /** 一行显示：`34ms · 8.2Mbps`（没测到速度就只显示时延）。 */
    internal fun formatResult(ms: Long, kbps: Long): String =
        if (kbps > 0L) "${formatMs(ms)} · ${formatKbps(kbps)}" else formatMs(ms)

    // ---------------------------------------------------------------- 带宽测量

    /**
     * 用 [UposSample] 里那条真实路径，向 [host] 拉一小段算吞吐（kbps）。
     *
     * 换 authority 走 [UposPolicy.replaceUpos]，与真正改写播放地址**同一套逻辑** ——
     * 所以测出来的速度就是这条线路对这条视频的实际速度。
     * 失败/没样本 → 0（页面显示「—」，绝不编数字）。
     */
    private fun throughputKbps(host: String, samplePath: String): Long {
        if (samplePath.isEmpty()) return 0L
        // ★★ 2026-12-04 修（审核 P1-39）：原来只在**成功路径** `ssl.close()`，
        //   异常分支直接 return 0 ⇒ 每次失败的探测都泄漏一个 socket / fd
        //   （一轮 20 条线路最多泄 20 个）。改成局部 val + finally 统一关闭。
        //   同时删掉只赋值、从未读取的 `headerEnd`。
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            val rawSocket = Socket()
            raw = rawSocket
            rawSocket.connect(InetSocketAddress(host, PORT), TIMEOUT_MS)
            rawSocket.soTimeout = SPEED_TIMEOUT_MS
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val sslSocket = factory.createSocket(rawSocket, host, PORT, true) as SSLSocket
            ssl = sslSocket
            sslSocket.soTimeout = SPEED_TIMEOUT_MS
            sslSocket.startHandshake()
            val head = "GET $samplePath HTTP/1.1\r\n" +
                "Host: $host\r\n" +
                "Range: bytes=0-${SPEED_SAMPLE_BYTES - 1}\r\n" +
                "User-Agent: Mozilla/5.0\r\n" +
                "Connection: close\r\n\r\n"
            sslSocket.outputStream.write(head.toByteArray())
            sslSocket.outputStream.flush()
            val buf = ByteArray(16384)
            var total = 0
            val readStart = System.nanoTime()
            while (total < SPEED_SAMPLE_BYTES) {
                val n = sslSocket.inputStream.read(buf)
                if (n <= 0) break
                total += n
            }
            val elapsed = (System.nanoTime() - readStart) / 1_000_000L
            if (total <= 0 || elapsed <= 0L) 0L else (total.toLong() * 8L) / elapsed
        } catch (t: Throwable) {
            Logger.d("roam", "upos speed probe failed: ${t.javaClass.simpleName}")
            0L
        } finally {
            runCatching { ssl?.close() }
            // ssl 没建起来时（握手前就失败）底层 socket 还开着
            if (ssl == null) runCatching { raw?.close() }
        }
    }

    // ---------------------------------------------------------------- 弹框：服务器设置


    // ---------------------------------------------------------------- 弹框（旧路径保留）



    /**
     * **跑一轮完整测速（时延 + 速度）**，结果写进内存状态与 SP 缓存，完成后回调。
     *
     * 页面（原生菜单与 WebUI）都用这个：点了当场在列表行尾出结果，不弹窗。
     *
     * @param onDone 在**主线程**回调 `host -> (ms, kbps)`
     */
    fun testAsync(onDone: (Map<String, Pair<Long, Long>>) -> Unit) {
        if (!testing.compareAndSet(false, true)) return
        val sample = UposSample.path()
        val results = java.util.Collections.synchronizedMap(LinkedHashMap<String, Pair<Long, Long>>())
        val main = Handler(Looper.getMainLooper())
        val executor = Executors.newFixedThreadPool(MAX_THREADS)
        UposPolicy.HOSTS.forEach { entry ->
            executor.execute {
                val ms = measureWith(entry.host, ATTEMPTS) { tcpConnectMs(it) }
                val kbps = if (ms >= 0L) throughputKbps(entry.host, sample) else 0L
                results[entry.host] = ms to kbps
            }
        }
        executor.shutdown()
        Thread({
            while (!executor.isTerminated) {
                try {
                    Thread.sleep(40)
                } catch (_: InterruptedException) {
                    break
                }
            }
            testing.set(false)
            val snapshot = LinkedHashMap(results)
            val usable = snapshot.values.count { it.first >= 0L }
            if (usable > 0) {
                val encoded = UposPolicy.encodeSpeedFull(
                    snapshot.map { Triple(it.key, it.value.first, it.value.second) },
                )
                Prefs.putLocal(Prefs.K_ROAM_UPOS_SPEED_RESULT, encoded)
            }
            main.post { onDone(snapshot) }
        }, "upos-speed-run").start()
    }

    internal fun rowText(label: String, host: String, measured: String): String =
        if (label.isEmpty()) "$host  —  $measured" else "$label\n$host  —  $measured"

    private fun pick(host: String, onResult: (String) -> Unit, view: TextView) {
        val saved = submitHost(host)
        // 日志只记长度，不记用户手填的服务器全文（对抗审查 E4：可关联到个人的自建服务标识）。
        Logger.i("roam", "upos speedtest pick host(len=${host.length}) -> $saved")
        view.text = "$MSG_PICKED_PREFIX$host"
        onResult(MSG_PICKED_PREFIX + host)
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * (ctx.resources?.displayMetrics?.density ?: 1f)).toInt()

    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        var guard = 0
        while (c != null && guard++ < 8) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }
}

/**
 * 测速用的「真实播放地址样本」（**只在内存里**）。
 *
 * `UposFeature` 每次改写 playurl 响应时顺手记一条 `path?query`；
 * 测速时把 authority 换成候选线路去拉一小段，测的就是这条视频的真实速度。
 *
 * 为什么不落盘：播放地址带 `deadline` / `os` / `uparams` 等签名参数，
 * 写进 SharedPreferences 等于把可播放凭据留在盘上（与「密钥不上 UI」同一条红线）。
 */
internal object UposSample {

    @Volatile
    private var cached: String = ""

    /** 一条 `path?query`（不含 scheme/authority）；没有样本时为空串。 */
    fun path(): String = cached

    /** 从一条完整播放地址里截出 `path?query` 存起来。 */
    fun remember(url: String?) {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return
        val afterScheme = u.substringAfter("://", u)
        val slash = afterScheme.indexOf('/')
        if (slash <= 0 || slash >= afterScheme.length - 1) return
        val pathQuery = afterScheme.substring(slash)
        if (pathQuery.length < 8) return
        cached = pathQuery
    }

    fun clear() {
        cached = ""
    }
}
