package com.bilipnp.app.core.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.bilipnp.app.BuildConfig
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 更新检查器（2026-12-17）。
 *
 * ## 只提示，不更新
 *
 * 这里**只读一份 JSON**：拿版本号、更新内容、下载页地址。没有 APK 下载、没有静默安装、
 * 没有「检查完顺手替换自己」——点「前往下载」只是打开浏览器/Telegram，装不装由用户在系统安装器里决定。
 * 模块是 LSPosed / Zygisk / 免 root 补丁版三种安装形态，任何自动安装都会踩到「签名不同」或
 * 「宿主包被替换」的坑，所以更新动作天然属于人。
 *
 * ## 检查时机
 *
 * | 触发 | 节流 | 失败退避 |
 * | --- | --- | --- |
 * | 模块 App 冷启动（延迟 3s，后台线程） | 成功一次管 24h | 6h（不拿坏网络反复戳） |
 * | 用户点「检查更新」 | 无（永远真查） | 无（用户主动，立即重试） |
 *
 * 节流只作用于**自动**检查：否则一天开十次 App 就是十次外网请求，且没有任何新信息。
 *
 * ## 多源取最大值
 *
 * 清单可能被镜像缓存（jsDelivr 有 TTL）。只取「第一个成功的源」会漏掉刚发的版本，
 * 所以：先按顺序问，**已发现更新就停**（省流量）；一路都是旧版本时继续问其余源，
 * 取 versionCode 最大的那份。总预算 12s，超预算即收手，不把界面卡在「正在检查」。
 *
 * ## 状态与线程
 *
 * 单例 + 单线程执行器；所有回调都 post 到主线程（与 `PatchController` 同一套约定）。
 * 结论会落到**当前进程**的 `bilipnp_update` SP：模块 App 与宿主进程各存各的 ——
 * 宿主内菜单只显示自己进程的缓存，绝不在 B 站进程里自动发请求。
 */
internal object UpdateCenter {

    private const val TAG = "update"
    private const val SP = "bilipnp_update"
    private const val K_CHECKED_AT = "checked.at"
    private const val K_LAST_OK = "last.ok"
    private const val K_BODY = "body"
    private const val K_IGNORED = "ignored.code"

    /** 自动检查间隔：成功一次 24h 内不再查。 */
    private const val AUTO_INTERVAL_MS = 24L * 60 * 60 * 1000
    /** 失败退避：6h。 */
    private const val FAIL_BACKOFF_MS = 6L * 60 * 60 * 1000
    /** 冷启动后延迟多久开始查（不跟首帧抢 CPU）。 */
    private const val START_DELAY_MS = 3_000L
    /** 一次检查的总预算。 */
    private const val TOTAL_BUDGET_MS = 12_000L
    /** 单条清单的体积上限（正常 < 4KB，64KB 足够挡住被污染的响应）。 */
    private const val MAX_BODY = 64 * 1024

    enum class Phase { IDLE, CHECKING, UPTODATE, AVAILABLE, FAILED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val update: UpdateFeed.Update? = null,
        val checkedAt: Long = 0L,
        val message: String = "",
        val manual: Boolean = false,
    ) {
        val hasUpdate: Boolean get() = phase == Phase.AVAILABLE && update != null
    }

    @Volatile
    private var state = State()

    @Volatile
    private var autoScheduled = false

    private val listener = AtomicReference<((State) -> Unit)?>(null)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bilipnp-update").apply { isDaemon = true }
    }

    /** 界面注册回调（主线程）；注册时立即回一次当前状态。 */
    fun setListener(l: (State) -> Unit) {
        listener.set(l)
        main.post { if (listener.get() === l) l(state) }
    }

    fun clearListener(l: (State) -> Unit) {
        listener.compareAndSet(l, null)
    }

    /** 当前状态：本进程已有结论就用内存的，否则从 SP 还原（冷启动第一次进设置页）。 */
    fun current(ctx: Context): State {
        val s = state
        if (s.phase != Phase.IDLE) return s
        return snapshot(ctx).also { state = it }
    }

    /** 从 SP 还原上次结论（不联网）。 */
    fun snapshot(ctx: Context): State {
        val sp = prefs(ctx)
        val checkedAt = sp.getLong(K_CHECKED_AT, 0L)
        val lastOk = sp.getBoolean(K_LAST_OK, false)
        val body = sp.getString(K_BODY, null)
        val ignored = sp.getInt(K_IGNORED, 0)
        val update = UpdateFeed.parse(body, UpdateSources.CHANNEL)
        val local = BuildConfig.VERSION_CODE
        val phase = when {
            update == null -> when {
                checkedAt <= 0L -> Phase.IDLE
                // 上次检查失败（网络/清单全不可用）：不能显示「已是最新」——那是在说谎。
                lastOk -> Phase.UPTODATE
                else -> Phase.FAILED
            }
            UpdateFeed.isNewer(update.versionCode, local) &&
                UpdateFeed.shouldNotice(update.versionCode, ignored) -> Phase.AVAILABLE
            else -> Phase.UPTODATE
        }
        return State(phase, update, checkedAt, "", false)
    }

    /** 首页提示文案；null = 不提示。 */
    fun noticeLabel(ctx: Context): String? =
        current(ctx).takeIf { it.hasUpdate }?.update?.let { "发现新版本 ${it.versionName} · 查看更新内容" }

    /** 冷启动自动检查（模块 App 调用；宿主内菜单不要调）。 */
    fun autoCheck(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        if (autoScheduled) return
        autoScheduled = true
        val sp = prefs(app)
        val lastAt = sp.getLong(K_CHECKED_AT, 0L)
        val lastOk = sp.getBoolean(K_LAST_OK, false)
        val now = System.currentTimeMillis()
        val window = if (lastOk) AUTO_INTERVAL_MS else FAIL_BACKOFF_MS
        if (lastAt > 0L && now - lastAt in 0 until window) {
            // 还在节流窗口里：直接把上次结论发布给界面，不发请求。
            val cached = snapshot(app)
            state = cached
            Logger.i(TAG, "auto skip (throttled) phase=${cached.phase} age=${(now - lastAt) / 60000}min")
            return
        }
        main.postDelayed({ launch(app, manual = false) }, START_DELAY_MS)
    }

    /** 手动检查：忽略节流；正在检查时只回当前状态（不重复起请求）。 */
    fun checkNow(ctx: Context) {
        launch(ctx.applicationContext ?: ctx, manual = true)
    }

    /** 忽略当前版本（只压这一个 versionCode，更高版本还会提示）。 */
    fun ignore(ctx: Context) {
        val s = state
        val code = s.update?.versionCode ?: return
        val app = ctx.applicationContext ?: ctx
        prefs(app).edit().putInt(K_IGNORED, code).apply()
        state = s.copy(phase = Phase.UPTODATE, message = "已忽略 ${s.update?.versionName ?: code.toString()}")
        dispatch()
        Logger.i(TAG, "ignored versionCode=$code")
    }

    /** 「前往下载」：清单里的直链 → 清单主页 → 内置频道，逐级回落。 */
    fun openDownload(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        // 用 current()：冷启动后还没进过设置页时，内存 state 仍是 IDLE，
        // 但 SP 里可能已有上次的清单 —— 直接读 state 会把用户送回频道页。
        val u = current(app).update
        val url = u?.download?.url?.takeIf { it.isNotEmpty() }
            ?: u?.home?.takeIf { it.isNotEmpty() }
            ?: UpdateSources.home()
        open(app, url)
    }

    fun openHome(ctx: Context) = open(ctx.applicationContext ?: ctx, UpdateSources.home())

    private fun open(ctx: Context, url: String) {
        if (!UpdateFeed.isAllowedLink(url)) {
            Logger.w(TAG, "refuse link (not whitelisted)")
            return
        }
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Logger.w(TAG, "open link failed: ${it.javaClass.simpleName}") }
    }

    private fun launch(ctx: Context, manual: Boolean) {
        synchronized(this) {
            if (state.phase == Phase.CHECKING) return
            state = State(Phase.CHECKING, state.update, state.checkedAt, "正在检查更新", manual)
        }
        dispatch()
        io.execute {
            val started = SystemClock.elapsedRealtime()
            var best: UpdateFeed.Update? = null
            var bestBody = ""
            var reason = "更新源不可达"
            val ignored = prefs(ctx).getInt(K_IGNORED, 0)
            val local = BuildConfig.VERSION_CODE
            for (url in UpdateSources.feeds()) {
                if (SystemClock.elapsedRealtime() - started > TOTAL_BUDGET_MS) {
                    reason = "更新源响应超时"
                    break
                }
                val body = runCatching {
                    HttpText.getText(
                        url,
                        headers = mapOf("Cache-Control" to "no-cache"),
                        connectTimeoutMs = 3_500,
                        readTimeoutMs = 5_000,
                        maxBytes = MAX_BODY,
                    )
                }.getOrNull()
                if (body.isNullOrBlank()) continue
                val parsed = UpdateFeed.parse(body, UpdateSources.CHANNEL)
                if (parsed == null) {
                    reason = "清单格式不符"
                    Logger.w(TAG, "feed rejected url=${hostOf(url)}")
                    continue
                }
                if (best == null || parsed.versionCode > best.versionCode) {
                    best = parsed
                    bestBody = body
                }
                // 已经发现一个「要提示」的新版本：不必继续问其余源（它们不会更新）。
                if (UpdateFeed.isNewer(parsed.versionCode, local) && UpdateFeed.shouldNotice(parsed.versionCode, ignored)) {
                    reason = ""
                    break
                }
            }
            finish(ctx, manual, best, bestBody, reason)
        }
    }

    private fun finish(ctx: Context, manual: Boolean, update: UpdateFeed.Update?, body: String, reason: String) {
        val sp = prefs(ctx)
        val now = System.currentTimeMillis()
        val local = BuildConfig.VERSION_CODE
        val ignored = sp.getInt(K_IGNORED, 0)
        val available = update != null &&
            UpdateFeed.isNewer(update.versionCode, local) &&
            UpdateFeed.shouldNotice(update.versionCode, ignored)
        val phase = when {
            update == null -> Phase.FAILED
            available -> Phase.AVAILABLE
            else -> Phase.UPTODATE
        }
        val next = State(
            phase = phase,
            update = update,
            checkedAt = now,
            message = when (phase) {
                Phase.FAILED -> reason.ifBlank { "更新源不可达" }
                Phase.UPTODATE -> if (update != null && update.versionCode <= local) "已是最新" else "已忽略该版本"
                Phase.AVAILABLE -> ""
                else -> ""
            },
            manual = manual,
        )
        state = next
        val edit = sp.edit().putLong(K_CHECKED_AT, now).putBoolean(K_LAST_OK, update != null)
        if (update != null && body.isNotEmpty()) edit.putString(K_BODY, body)
        edit.apply()
        Logger.i(TAG, "checked manual=$manual phase=$phase remote=${update?.versionCode ?: -1} local=$local")
        dispatch()
    }

    private fun dispatch() {
        val s = state
        main.post { listener.get()?.invoke(s) }
    }

    private fun prefs(ctx: Context) =
        (ctx.applicationContext ?: ctx).getSharedPreferences(SP, Context.MODE_PRIVATE)

    /** 日志只打域名，不打完整 URL（查询串可能含签名参数）。 */
    private fun hostOf(url: String): String = runCatching { Uri.parse(url).host }.getOrNull() ?: "?"
}