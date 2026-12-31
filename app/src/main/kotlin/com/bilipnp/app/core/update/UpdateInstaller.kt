package com.bilipnp.app.core.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 模块 App 自身的更新安装器（2026-12-17）。
 *
 * 流程：清单 `download.url` → 跟随 https 白名单内的重定向下载 APK → 流式写临时文件 +
 * 进度回调 → SHA-256 校验（清单给了就必须一致）→ 检查确实是 APK → 改名落盘 →
 * 拉起**系统安装器**（用户点「安装」，覆盖同签名旧版）。
 *
 * ## 边界
 *
 * - **不做静默安装**：没有 root/系统签名也做不到；最终那一下永远由用户在系统界面点。
 * - **只对模块 App 自身**：LSPosed/Zygisk 用户装完即替换模块 APK（需重载模块 / 重开宿主）；
 *   免 root 补丁版是宿主 B 站的重新打包产物，跟这里无关，仍走「功能」页重新打包。
 * - **下载地址白名单**：沿用 `UpdateFeed.isAllowedLink`（https + 已知域名），重定向的每一跳都校验。
 * - **清单必须提供合法 sha256**：缺失或格式错误直接停止下载；给了就必须一致，不一致直接删文件。
 *   清单本身还需通过 [UpdateSigning] 的离线公钥签名校验，见 [UpdateFeed.parseVerified]。
 * - **不是 APK 就丢**：检查文件头 `PK\x03\x04`（zip/apk），防止把频道页 HTML / 404 页当安装包。
 *
 * 状态机与线程约定同 `PatchController`：单例 + 单线程执行器 + 主线程回调。
 */
internal object UpdateInstaller {

    private const val TAG = "update"
    private const val MAX_APK_BYTES = 300L * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    enum class Phase { IDLE, DOWNLOADING, VERIFYING, READY, FAILED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val progress: Int = -1,
        val message: String = "",
        val path: String? = null,
    )

    @Volatile
    private var state = State()

    @Volatile
    private var cancelled = false

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bilipnp-update-install").apply { isDaemon = true }
    }

    /** 当前状态（界面构建时读取）。 */
    fun state(): State = state

    fun addListener(l: (State) -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
        main.post { l(state) }
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    /** 开始下载清单里 `download.url` 指向的 APK。重复调用（下载中）会被忽略。 */
    fun start(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        val s = state
        if (s.phase == Phase.DOWNLOADING || s.phase == Phase.VERIFYING) return
        val u = UpdateCenter.current(app).update
        val url = u?.download?.url.orEmpty()
        if (u == null || url.isEmpty()) {
            publish(State(Phase.FAILED, -1, "清单没有提供 APK 下载直链"))
            return
        }
        cancelled = false
        publish(State(Phase.DOWNLOADING, 0, "准备下载…"))
        io.execute { runDownload(app, u, url) }
    }

    /** 取消下载（下一次读循环时生效）。 */
    fun cancel() {
        cancelled = true
    }

    /**
     * 用系统安装器打开已下载并校验通过的 APK。
     *
     * @return true = 已拉起系统安装界面；false = 条件不满足（权限页 / 文件缺失 / 启动失败）
     */
    fun install(activity: Activity): Boolean {
        val file = state.path?.let { File(it) }
        if (state.phase != Phase.READY || file == null || !file.exists()) return false
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    ),
                )
            }
            return false
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
            true
        }.onFailure { Logger.w(TAG, "install launch failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    private fun runDownload(ctx: Context, u: UpdateFeed.Update, url: String) {
        // 没有 SHA-256 就不自动下载/拉起安装：清单或 CDN 被污染时，至少不能把
        // 未校验的 APK 当成“校验通过”的更新交给用户。
        val expected = u.download?.sha256.orEmpty()
        if (expected.isEmpty()) {
            fail("更新清单未提供 SHA-256，已停止自动下载")
            return
        }
        val dir = File(ctx.filesDir, "update").apply { mkdirs() }
        val file = File(dir, "bilipnp-${u.versionCode}.apk")
        val tmp = File(dir, "bilipnp-${u.versionCode}.apk.part")
        runCatching { tmp.delete() }
        var conn: HttpURLConnection? = null
        try {
            var current = url
            var hops = 0
            while (true) {
                if (!UpdateFeed.isAllowedLink(current)) {
                    fail("下载地址不在白名单内")
                    return
                }
                val c = URL(current).openConnection() as? HttpURLConnection
                if (c == null) {
                    fail("不支持的下载地址")
                    return
                }
                conn = c
                c.instanceFollowRedirects = false
                c.connectTimeout = CONNECT_TIMEOUT_MS
                c.readTimeout = READ_TIMEOUT_MS
                c.setRequestProperty("Accept", "application/octet-stream")
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    conn = null
                    if (loc.isNullOrBlank() || hops >= 5) {
                        fail("重定向过多")
                        return
                    }
                    current = URL(URL(current), loc).toString()
                    hops++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    fail("下载失败：HTTP $code")
                    return
                }
                break
            }
            val live = conn ?: run {
                fail("下载连接丢失")
                return
            }
            val total = live.contentLengthLong
            if (total > MAX_APK_BYTES) {
                fail("安装包过大")
                return
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var lastPct = -1
            var read = 0L
            FileOutputStream(tmp).use { out ->
                live.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled) {
                            tmp.delete()
                            fail("已取消下载")
                            return
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        read += n
                        if (read > MAX_APK_BYTES) {
                            tmp.delete()
                            fail("安装包过大")
                            return
                        }
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        if (total > 0) {
                            val pct = ((read * 100) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                publish(State(Phase.DOWNLOADING, pct, "下载中 $pct%"))
                            }
                        }
                    }
                }
            }
            if (read <= 0L) {
                tmp.delete()
                fail("下载到空文件")
                return
            }
            publish(State(Phase.VERIFYING, 100, "校验中…"))
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!sha.equals(expected, ignoreCase = true)) {
                tmp.delete()
                fail("SHA-256 不匹配，已删除下载文件")
                return
            }
            if (!looksLikeApk(tmp)) {
                tmp.delete()
                fail("下载到的文件不是安装包")
                return
            }
            // 2026-12-30 审核修复（P3）：除 SHA-256 外再确认签名证书与当前已安装的模块一致 ——
            // 系统安装器虽也会拦不同签名的覆盖安装，但提前拦住能给出明确提示，
            // 并防「清单签名钥泄露 / 版本混淆」时把错包交到安装器。
            if (!sameSignerAsSelf(ctx, tmp)) {
                tmp.delete()
                fail("安装包签名与当前模块不一致，已删除下载文件")
                return
            }
            runCatching { file.delete() }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                fail("保存安装包失败")
                return
            }
            publish(
                State(
                    Phase.READY,
                    100,
                    "校验通过",
                    file.absolutePath,
                ),
            )
        } catch (t: Throwable) {
            fail("下载失败：${t.javaClass.simpleName}")
        } finally {
            runCatching { conn?.disconnect() }
            runCatching { if (tmp.exists() && state.phase != Phase.READY) tmp.delete() }
        }
    }

    /**
     * 下载到的 APK 与当前已安装模块是否同一签名证书集合（2026-12-30 审核修复 P3）。
     * 读不到任一方签名一律返回 false（fail-closed）。
     */
    @Suppress("DEPRECATION")
    private fun sameSignerAsSelf(ctx: Context, apk: File): Boolean = runCatching {
        val pm = ctx.packageManager
        val self: List<ByteArray> = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
                .signatures?.map { it.toByteArray() } ?: emptyList()
        }
        if (self.isEmpty()) return@runCatching false
        val archive: List<ByteArray> = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
                ?.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
                ?.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        if (archive.isEmpty()) return@runCatching false
        val md = MessageDigest.getInstance("SHA-256")
        fun fp(list: List<ByteArray>): Set<String> = list.map { raw ->
            md.digest(raw).joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        }.toSet()
        fp(self) == fp(archive)
    }.getOrDefault(false)

    private fun looksLikeApk(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val b = ByteArray(4)
            input.read(b) == 4 &&
                b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
                b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
        }
    }.getOrDefault(false)

    private fun fail(msg: String) {
        Logger.w(TAG, "install: $msg")
        publish(State(Phase.FAILED, -1, msg))
    }

    private fun publish(s: State) {
        state = s
        main.post { for (l in listeners) l(s) }
    }
}