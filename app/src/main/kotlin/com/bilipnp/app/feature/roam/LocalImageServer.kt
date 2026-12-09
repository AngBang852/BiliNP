package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.util.Logger
import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **极简本地图片服务**（2026-12-08）。
 *
 * ## 为什么需要它
 *
 * 评论卡片的图片走 `kntr.base.imageloader`：请求对象在**构造期**就按原始 http 地址
 * 决定了 `isNet()`，`takeImageUrl()` 只改返回值、改不了这个判定。
 * 所以返回 `file://` 会被当成网络地址去请求 ⇒ 必然失败 ⇒ 卡片只剩宿主画的编号。
 * 头像挂件一直好用，正是因为它换的是**另一个 http 地址**。
 *
 * 于是这里在宿主进程内起一个只监听 `127.0.0.1` 的极小 HTTP 服务，
 * 把本地文件用 http 暴露出去 —— 加载器照常走网络分支，拿到的就是我们的字节。
 *
 * 只在**本地自选图片**（没有官方 CDN 地址）时才会用到；装扮库素材直接返回 CDN 地址。
 */
internal object LocalImageServer {

    private const val TAG = "roam"

    @Volatile
    private var port = 0

    @Volatile
    private var current: File? = null

    private val started = AtomicBoolean(false)

    /** 把 [f] 暴露成 http 地址；失败返回 null（调用方退回原地址）。 */
    fun urlFor(f: File): String? {
        current = f
        if (port == 0 && !start()) return null
        if (port == 0) return null
        return "http://127.0.0.1:" + port + "/card.png?v=" + f.lastModified()
    }

    private fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return port != 0
        return runCatching {
            val ss = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
            port = ss.localPort
            Thread {
                while (true) {
                    val s = runCatching { ss.accept() }.getOrNull() ?: break
                    runCatching { serve(s) }
                    runCatching { s.close() }
                }
            }.apply { isDaemon = true; name = "bilipnp-img" }.start()
            Logger.i(TAG, "local image server on 127.0.0.1:" + port)
            true
        }.getOrElse {
            Logger.w(TAG, "local image server failed " + it.javaClass.simpleName)
            started.set(false)
            false
        }
    }

    private fun serve(s: Socket) {
        val input: InputStream = s.getInputStream()
        // 读掉请求头即可（不解析路径，只服务当前这一张）
        val buf = ByteArray(1024)
        runCatching { input.read(buf) }
        val f = current ?: return
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return
        runCatching {
            com.bilipnp.app.core.config.Prefs.appContext?.getExternalFilesDir("probe")
                ?.let { d -> File(d, "comment_bg.txt").appendText("server served " + bytes.size + " bytes\n") }
        }
        val head = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: " + mime(f.name) + "\r\n" +
            "Content-Length: " + bytes.size + "\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        val out = s.getOutputStream()
        out.write(head)
        out.write(bytes)
        out.flush()
    }

    private fun mime(name: String): String = when {
        name.endsWith(".webp", true) -> "image/webp"
        name.endsWith(".gif", true) -> "image/gif"
        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) -> "image/jpeg"
        else -> "image/png"
    }
}
