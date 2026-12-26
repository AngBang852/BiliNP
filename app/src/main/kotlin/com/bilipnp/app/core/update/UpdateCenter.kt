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

/**
 * 更新检查器（2026-12-17）。
 *
 * ## 检查与安装分工
 *
 * 这里负责拉取并**验签**更新清单（[UpdateFeed.parseVerified]）、比较版本与缓存结论；
 * 用户确认后由 [UpdateInstaller] 下载、校验 SHA-256，再交给系统安装器，仍由用户点击安装。
 * 三种注入形态不会静默替换宿主或模块 APK。
 *
 * ## 检查时机
 *
 * | 触发 | 节流 | 失败退避 |
 * | --- | --- | --- |
 * | 模块 App 冷启动（延迟 3s，后台线程） | 成功一次管 6h | 6h（不拿坏网络反复戳） |
 * | 用户点「检查更新」 | 无（永远真查） | 无（用户主动，立即重试） |
 *
 * 节流只作用于**自动**检查：否则一天开十次 App 就是十次外网请求，且没有任何新信息。
 * 6h 而不是 24h：同一轮还要拉**公告**（`update/announcement.json`），公告比版本更讲时效。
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
    private const val K_SOURCE = "source"
    private const val K_IGNORED = "ignored.code"
    private const val K_ANN_BODY = "announcement.body"
    private const val K_ANN_READ = "announcement.read"

    /** 自动检查间隔：成功一次 6h 内不再查（公告与更新同一轮）。 */
    private const val AUTO_INTERVAL_MS = 6L * 60 * 60 * 1000
    /** 失败退避：6h。 */
    private const val FAIL_BACKOFF_MS = 6L * 60 * 60 * 1000
    /** 冷启动后延迟多久开始查（不跟首帧抢 CPU）。 */
    private const val START_DELAY_MS = 3_000L
    /** 一次检查的总预算。 */
    private const val TOTAL_BUDGET_MS = 12_000L
    /** 公告拉取的单独预算（更新清单可能已用掉总预算）。 */
    private const val ANN_BUDGET_MS = 8_000L
    /** 单条清单的体积上限（正常 < 4KB，64KB 足够挡住被污染的响应）。 */
    private const val MAX_BODY = 64 * 1024

    enum class Phase { IDLE, CHECKING, UPTODATE, AVAILABLE, FAILED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val update: UpdateFeed.Update? = null,
        val checkedAt: Long = 0L,
        val message: String = "",
        val manual: Boolean = false,
        /** 当前有效公告（已过滤过期，按清单顺序）。 */
        val announcements: List<AnnouncementFeed.Item> = emptyList(),
        /** 最新一条未读公告；null = 没有要提示的公告。 */
        val pendingAnnouncement: AnnouncementFeed.Item? = null,
    ) {
        val hasUpdate: Boolean get() = phase == Phase.AVAILABLE && update != null
    }

    @Volatile
    private var state = State()

    @Volatile
    private var autoScheduled = false

    /** 手动检查在自动检查进行中触发时，等当前请求结束再补跑一次。 */
    @Volatile
    private var manualQueued = false

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(State) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bilipnp-update").apply { isDaemon = true }
    }

    /** 界面注册回调（主线程）；注册时立即回一次当前状态。可注册多个（设置页 + 启动公告弹窗）。 */
    fun addListener(l: (State) -> Unit) {
        // 去重：AppearanceScreen 每次 render 都会 addListener（同一个实例），
        // 不去重会让同一次 dispatch 触发多遍 rebuildUpdate。
        if (!listeners.contains(l)) listeners.add(l)
        main.post { l(state) }
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    /** 兼容旧调用：只保留这一个监听器（新代码请用 [addListener]）。 */
    fun setListener(l: (State) -> Unit) {
        listeners.clear()
        addListener(l)
    }

    fun clearListener(l: (State) -> Unit) = removeListener(l)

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
        // 只有上一次检查成功时才信任缓存清单。失败后 K_LAST_OK=false，
        // 即使旧版本遗留了 K_BODY，也不能在下次冷启动时把旧更新重新当成有效结果。
        val update = if (lastOk) UpdateFeed.parse(body, UpdateSources.CHANNEL) else null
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
        val announcements = AnnouncementFeed.parse(sp.getString(K_ANN_BODY, null)).orEmpty()
        val read = sp.getStringSet(K_ANN_READ, emptySet()).orEmpty()
        val pending = announcements.firstOrNull { it.id !in read }
        return State(phase, update, checkedAt, "", false, announcements, pending)
    }

    /** 首页提示文案；null = 不提示。 */
    fun noticeLabel(ctx: Context): String? =
        current(ctx).takeIf { it.hasUpdate }?.update?.let { "发现新版本 ${it.versionName} · 查看更新内容" }

    /** 未读公告（没有则为 null）。 */
    fun pendingAnnouncement(ctx: Context): AnnouncementFeed.Item? = current(ctx).pendingAnnouncement

    /** 首页公告提示文案；null = 不提示。 */
    fun announcementLabel(ctx: Context): String? =
        pendingAnnouncement(ctx)?.let { "公告：${it.title} · 点击查看" }

    /** 用户点「知道了」：按 id 记已读；更高优先级/新 id 的公告仍会提示。 */
    fun markAnnouncementRead(ctx: Context, id: String) {
        val app = ctx.applicationContext ?: ctx
        val sp = prefs(app)
        val read = (sp.getStringSet(K_ANN_READ, emptySet()) ?: emptySet()).toMutableSet()
        read.add(id)
        sp.edit().putStringSet(K_ANN_READ, read.toSet()).apply()
        val s = state
        val pending = s.announcements.firstOrNull { it.id !in read }
        state = s.copy(pendingAnnouncement = pending)
        dispatch()
        Logger.i(TAG, "announcement read id=$id")
    }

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

    /** 检查更新；[manual] 为 true 时清掉「忽略此版本」并排队等待当前检查结束。 */
    fun checkNow(ctx: Context, manual: Boolean = true) {
        val app = ctx.applicationContext ?: ctx
        if (manual) {
            runCatching { prefs(app).edit().putInt(K_IGNORED, 0).apply() }
            synchronized(this) {
                if (state.phase == Phase.CHECKING) {
                    manualQueued = true
                    return
                }
            }
        }
        launch(app, manual = manual)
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

    /** 「前往下载」：来源仓库 Release 页 → 清单直链 → 清单主页 → 内置频道，逐级回落。 */
    fun openDownload(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        // 用 current()：冷启动后还没进过设置页时，内存 state 仍是 IDLE，
        // 但 SP 里可能已有上次的清单 —— 直接读 state 会把用户送回频道页。
        val u = current(app).update
        val source = prefs(app).getString(K_SOURCE, null)
        val sourcePage = if (u != null) source?.let {
            UpdateSources.releasePageFor(it, u.versionName)
        } else null
        val url = sourcePage?.takeIf { UpdateFeed.isAllowedLink(it) }
            ?: u?.download?.url?.takeIf { it.isNotEmpty() }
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
            state = state.copy(phase = Phase.CHECKING, message = "正在检查更新", manual = manual)
        }
        dispatch()
        io.execute {
            val started = SystemClock.elapsedRealtime()
            var best: UpdateFeed.Update? = null
            var bestBody = ""
            var bestSource: String? = null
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
                val sig = runCatching {
                    HttpText.getText(
                        "$url.sig",
                        headers = mapOf("Cache-Control" to "no-cache"),
                        connectTimeoutMs = 3_500,
                        readTimeoutMs = 5_000,
                        maxBytes = 1024,
                    )
                }.getOrNull()
                val parsed = UpdateFeed.parseVerified(body, sig, UpdateSources.CHANNEL)
                if (parsed == null) {
                    reason = "更新清单签名或格式无效"
                    Logger.w(TAG, "feed rejected (signature/format) url=${hostOf(url)}")
                    continue
                }
                if (best == null || parsed.versionCode > best.versionCode) {
                    best = parsed
                    bestBody = body
                    bestSource = url
                }
                // 继续问完其余源：三个仓库可能短暂不同步，取 versionCode 最大的那份，
                // 并记录来源 URL，供「前往下载」跳到对应仓库。
                if (UpdateFeed.isNewer(parsed.versionCode, local) && UpdateFeed.shouldNotice(parsed.versionCode, ignored)) {
                    reason = ""
                }
            }
            // 公告与更新同一轮拉：独立预算（更新源全挂时不能把公告也拖死）。
            val annBody = fetchAnnouncements()
            finish(ctx, manual, best, bestBody, reason, annBody, bestSource)
        }
    }

    /** 公告取第一个成功解析的源（三仓库同步推送，内容一致；不比较新旧）。 */
    private fun fetchAnnouncements(): String? {
        val started = SystemClock.elapsedRealtime()
        for (url in UpdateSources.announcementFeeds()) {
            if (SystemClock.elapsedRealtime() - started > ANN_BUDGET_MS) break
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
            val sig = runCatching {
                HttpText.getText(
                    "$url.sig",
                    headers = mapOf("Cache-Control" to "no-cache"),
                    connectTimeoutMs = 3_500,
                    readTimeoutMs = 5_000,
                    maxBytes = 1024,
                )
            }.getOrNull()
            if (!UpdateSigning.verifyPinned(body, sig)) {
                Logger.w(TAG, "announcement rejected (signature) url=${hostOf(url)}")
                continue
            }
            if (AnnouncementFeed.parse(body) == null) {
                Logger.w(TAG, "announcement rejected url=${hostOf(url)}")
                continue
            }
            return body
        }
        return null
    }

    private fun finish(
        ctx: Context,
        manual: Boolean,
        update: UpdateFeed.Update?,
        body: String,
        reason: String,
        annBody: String?,
        sourceUrl: String?,
    ) {
        // 手动检查插队：丢弃这一轮中间结论，立刻按 manual 重新查，避免界面先弹一次旧的「已是最新/已忽略」
        val rerunManual = synchronized(this) {
            val queued = manualQueued
            manualQueued = false
            queued
        }
        if (rerunManual) {
            state = state.copy(phase = Phase.IDLE)
            launch(ctx.applicationContext ?: ctx, manual = true)
            return
        }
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
        val announcements = AnnouncementFeed.parse(
            annBody ?: sp.getString(K_ANN_BODY, null),
        ).orEmpty()
        val read = sp.getStringSet(K_ANN_READ, emptySet()).orEmpty()
        val pending = announcements.firstOrNull { it.id !in read }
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
            announcements = announcements,
            pendingAnnouncement = pending,
        )
        state = next
        val edit = sp.edit().putLong(K_CHECKED_AT, now).putBoolean(K_LAST_OK, update != null)
        if (update != null && body.isNotEmpty()) edit.putString(K_BODY, body) else edit.remove(K_BODY)
        if (update != null && !sourceUrl.isNullOrBlank()) edit.putString(K_SOURCE, sourceUrl) else edit.remove(K_SOURCE)
        if (annBody != null) edit.putString(K_ANN_BODY, annBody)
        edit.apply()
        Logger.i(TAG, "checked manual=$manual phase=$phase remote=${update?.versionCode ?: -1} local=$local ann=${announcements.size}")
        dispatch()
    }

    private fun dispatch() {
        val s = state
        main.post { for (l in listeners) l(s) }
    }

    private fun prefs(ctx: Context) =
        (ctx.applicationContext ?: ctx).getSharedPreferences(SP, Context.MODE_PRIVATE)

    /** 日志只打域名，不打完整 URL（查询串可能含签名参数）。 */
    private fun hostOf(url: String): String = runCatching { Uri.parse(url).host }.getOrNull() ?: "?"
}