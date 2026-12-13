package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「空降助手」**账户与提交面**的数据层（2026-12-12 从 `SponsorFeature` 拆出）。
 *
 * 拆分理由：`SponsorFeature` 原本 6,004 行 / 308 KB，把播放身份、首页/空间/搜索标签扫描、
 * 缩略图角标、弹幕跳过、手动跳段 UI、账户网络动作全塞在一个 `object` 里。这一块与
 * 播放心跳/视图扫描**完全无关**（只依赖 Prefs + HTTP 客户端 + 三个文案工具），
 * 是最容易整体搬走的一段。
 *
 * 调用方：`SponsorFeature` 保留同名薄转发（`SponsorAccountAction` / `SponsorMenu` /
 * `SponsorUi` 一行都不用改）。
 *
 * 红线（与全模块一致）：
 * - 私有 ID 只用于出站请求，不落日志、不进 UI 摘要；
 * - 联网动作先过 `sponsor.net` 与私有 ID 两道门；
 * - 同一动作连点两次用 CAS 拦在**起线程之前**（对抗审查 F1）。
 */
internal object SponsorAccountApi {

    /**
     * 两道门与并发文案的单一来源。
     *
     * ⚠️ `SponsorFeature` 里保留了同值的 `const val`（`const` 不能跨对象引用），
     * `SponsorAccountActionTest` 会断言两者相等 —— 改文案要两处一起改。
     */
    const val MSG_NET_OFF = "空降网络未开启"

    /**
     * 2026-12-13：「允许联网获取片段」开关已按用户要求删除，网络**恒允许**。
     *
     * `MSG_NET_OFF` 保留（`SponsorAccountAction` 仍引用它做常量断言），但不再由本对象产生；
     * 唯一的结构性前置条件只剩「空降助手总开关」，文案单列一条以免误报成网络问题。
     */
    const val MSG_MASTER_OFF = "空降助手总开关未开启"
    const val MSG_NO_ID = "未配置有效的私有 ID"
    const val MSG_BUSY = "上一个请求还在进行，请稍候"

    // 同一个动作连点两次会起两个线程、发两次请求（并叠两个对话框）——对抗审查 F1。
    // 门控在**起线程之前**用 CAS 过一遍，成功后 finally 复位。
    private val contribInFlight = AtomicBoolean(false)
    private val usernameInFlight = AtomicBoolean(false)
    private val submitInFlight = AtomicBoolean(false)
    private val voteInFlight = AtomicBoolean(false)
    private val userInfoInFlight = AtomicBoolean(false)

    /** 私有用户 ID（空串 = 未配置）。只用于出站请求。 */
    private fun userIdOrEmpty(): String = Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID).trim()

    // ---- 本地统计 --------------------------------------------------------------

    /** 本地统计一行话（总量 + 按分类分列）；`SponsorAccountAction` 直接拿去当对话框正文。 */
    fun localStatsText(): String {
        val count = Prefs.long(Prefs.K_SPONSOR_STATS_COUNT).coerceAtLeast(0L)
        val savedMs = Prefs.long(Prefs.K_SPONSOR_STATS_SAVED_MS).coerceAtLeast(0L)
        val raw = Prefs.string(Prefs.K_SPONSOR_STATS_BY_CATEGORY)
        val byCat = SponsorStats.format(raw)
        val head = "累计跳过 $count 次 / 节省约 ${savedMs / 1000L} 秒"
        val body = if (byCat.isEmpty()) "$head\n（暂无按分类数据）" else "$head\n\n按分类：\n$byCat"
        // 对账：分类合计与总量不一致时**说出来**，而不是让分叉静默存在（对抗审查 F2）。
        // 已知来源：早期版本未分类记账、或某次分类键写入被键域校验拒掉。
        val sum = SponsorStats.total(raw)
        if (sum.count == count && sum.savedMs == savedMs) return body
        return body + "\n\n（分类合计 ${sum.count} 次 / ${SponsorStats.seconds(sum.savedMs)} 秒，" +
            "比总量少 ${count - sum.count} 次 / ${SponsorStats.seconds((savedMs - sum.savedMs).coerceAtLeast(0L))} 秒：" +
            "多出的差额来自早期版本或某次写入未通过校验）"
    }

    /** 清空本地统计（三键一起清）。 */
    fun resetLocalStats() {
        runCatching {
            Prefs.putLocal(Prefs.K_SPONSOR_STATS_COUNT, 0L)
            Prefs.putLocal(Prefs.K_SPONSOR_STATS_SAVED_MS, 0L)
            Prefs.putLocal(Prefs.K_SPONSOR_STATS_BY_CATEGORY, "")
        }.onFailure { Logger.w("sponsor", "stats reset: ${it.javaClass.simpleName}") }
    }

    // ---- 账号面 ----------------------------------------------------------------

    /**
     * 设置公开用户名（上游 `SponsorBlockClient.setUsername(userId, username)` 语义）。
     *
     * 门控顺序与提交一致：网络关 → 无有效私有 ID → 才发请求。
     * 空用户名 = 清除（服务端接受空串即取消用户名）。
     */
    fun setUsername(username: String, onResult: (String) -> Unit) {
        val userId = userIdOrEmpty()
        val name = username.trim()
        when {
            !SponsorIdentity.isValid(userId) -> onResult(MSG_NO_ID)
            !usernameInFlight.compareAndSet(false, true) -> onResult(MSG_BUSY)
            else -> Thread({
                try {
                    val r = SponsorClient.setUsername(userId, name)
                    val text = if (r.successful) {
                        Prefs.putLocal(Prefs.K_SPONSOR_USERNAME, name)
                        if (name.isEmpty()) "已清除公开用户名" else "已设置为「$name」"
                    } else {
                        "设置失败（HTTP ${r.statusCode}）"
                    }
                    onResult(text)
                } finally {
                    usernameInFlight.set(false)
                }
            }, "bilipnp-sponsor-username").apply { isDaemon = true }.start()
        }
    }

    /**
     * 贡献数据的前置门。`null` = 可以拉取；否则返回用户可读原因。
     *
     * 单独暴露出来是为了让菜单层**先问一句**（Toast），免得把「空降网络未开启」这种
     * 错误句当成「贡献数据」对话框的正文弹出来（对抗审查 F5）。
     */
    fun contributionGate(): String? = when {
        !SponsorIdentity.isValid(userIdOrEmpty()) -> MSG_NO_ID
        else -> null
    }

    /**
     * 拉取本账号的贡献数据（上游 `getViewsForUser` + `getSavedTimeForUser`）。
     *
     * 结果写 [Prefs.K_SPONSOR_CONTRIBUTION_CACHE]（一行文本），菜单在离线时也能显示上次的值。
     */
    fun fetchContribution(onResult: (String) -> Unit) {
        contributionGate()?.let { onResult(it); return }
        if (!contribInFlight.compareAndSet(false, true)) {
            onResult(MSG_BUSY)
            return
        }
        val userId = userIdOrEmpty()
        Thread({
            try {
                val text = SponsorClient.fetchUserStats(userId).fold(
                    onSuccess = { s ->
                        val minutes = s.minutesSaved.coerceAtLeast(0.0).toLong()
                        val line = "已帮助 ${s.viewCount} 人次 / 节省约 $minutes 分钟"
                        Prefs.putLocal(Prefs.K_SPONSOR_CONTRIBUTION_CACHE, line)
                        line
                    },
                    onFailure = { e ->
                        Logger.w("sponsor", "contribution fetch failed: ${e.javaClass.simpleName}")
                        failureText(e)
                    },
                )
                onResult(text)
            } finally {
                contribInFlight.set(false)
            }
        }, "bilipnp-sponsor-contrib").apply { isDaemon = true }.start()
    }

    /** 把异常翻译成用户能读的一行话；类名只进日志（对抗审查 F11）。实现见 [SponsorMessages]。 */
    fun failureText(e: Throwable): String = SponsorMessages.failureText(e)

    /**
     * 拉取用户公开资料（`GET /api/userInfo`，2026-10-31 补）。
     *
     * 与 [fetchContribution] 的区别：这个能拿到**声誉 / VIP / 警告数 / 片段数**，
     * 原来那两个接口（views / savedTime）只有两个数字。
     *
     * 结果写 [Prefs.K_SPONSOR_USER_INFO_CACHE]（多行文本），菜单离线也能显示上次的值。
     */
    fun fetchUserInfo(onResult: (String) -> Unit) {
        contributionGate()?.let { onResult(it); return }
        if (!userInfoInFlight.compareAndSet(false, true)) {
            onResult(MSG_BUSY)
            return
        }
        val userId = userIdOrEmpty()
        Thread({
            try {
                val text = SponsorClient.fetchUserInfo(userId).fold(
                    onSuccess = { info ->
                        val body = userInfoText(info)
                        Prefs.putLocal(Prefs.K_SPONSOR_USER_INFO_CACHE, body)
                        body
                    },
                    onFailure = { e ->
                        Logger.w("sponsor", "userInfo failed: ${e.javaClass.simpleName}")
                        failureText(e)
                    },
                )
                onResult(text)
            } finally {
                userInfoInFlight.set(false)
            }
        }, "bilipnp-sponsor-userinfo").apply { isDaemon = true }.start()
    }

    /**
     * 资料正文（纯函数，单测覆盖）。
     *
     * 隐私口径：`publicId` 是派生值、本来就可以公开，但仍然**只显示前 16 位**——
     * 菜单里一行放不下 64 位十六进制，截断也不损失可用性。
     */
    fun userInfoText(info: SponsorClient.UserInfo): String {
        val sb = StringBuilder()
        // ★ 2026-11-01 用户：「用户资料里的用户名显示的有字符名字，公开用户名是空白，
        //   这个到底怎么回事，你说删了，但还显示在啊。」
        //
        // 两件事同时发生，都是真的：
        // ① 我删了「用户名：」这一行，但**旧的 SP 缓存没清**，菜单显示的还是上一次的正文；
        // ② 那串「字符名字」其实是**公开 ID**——官方 API 文档明确写
        //    `userName: string, // Public userID if not set`，
        //    没设用户名时服务端拿公开 ID 当 userName 返回。
        //
        // ⇒ 现在：只有**真的设过用户名**才显示那一行；并且顺手把公开 ID 也从正文移除
        //   （菜单里已经有一行「公开 ID（派生）」了，这里再显示就是重复）。
        if (info.hasRealUserName) {
            sb.append("用户名：").append(info.userName.trim()).append('\n')
        }
        sb.append("声誉：").append(String.format(java.util.Locale.US, "%.1f", info.reputation)).append('\n')
        sb.append("VIP：").append(if (info.vip > 0) "是（等级 ${info.vip}）" else "否").append('\n')
        sb.append("提交片段：").append(info.segmentCount).append(" 个")
        if (info.ignoredSegmentCount > 0L) sb.append("（另有 ${info.ignoredSegmentCount} 个被忽略）")
        sb.append('\n')
        sb.append("被采用：").append(info.viewCount).append(" 人次\n")
        sb.append("节省：").append(String.format(java.util.Locale.US, "%.0f", info.minutesSaved)).append(" 分钟")
        if (info.warnings > 0) {
            sb.append("\n\n⚠ 警告 ${info.warnings} 条")
            if (info.warningReason.isNotBlank()) sb.append("：").append(info.warningReason)
        }
        return sb.toString()
    }

    // ---- 提交与投票 ------------------------------------------------------------

    /** 提交片段（网络线程）；结果文案经 [onResult] 回调（UI 弹提示）。 */
    fun submitSegment(
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
        onResult: (String) -> Unit,
    ) {
        val userId = userIdOrEmpty()
        val bvid = SponsorFeature.lastBvid
        val cid = SponsorFeature.lastCid
        when {
            !SponsorFeature.enabled() -> onResult(MSG_MASTER_OFF)
            !SponsorIdentity.isValid(userId) -> onResult(MSG_NO_ID)
            bvid.isEmpty() || cid <= 0L || SponsorFeature.whitelisted() ->
                onResult("当前没有可提交的视频")
            durationMs <= 0 || endMs > durationMs -> onResult("片段超出视频时长")
            startMs < 0 || endMs.toLong() - startMs < SegmentDraft.MIN_DURATION_MS ->
                onResult("片段时间无效")
            !submitInFlight.compareAndSet(false, true) -> onResult(MSG_BUSY)
            else -> Thread({
                try {
                    val r = SponsorClient.submitSegment(
                        bvid, cid.toString(), userId, category, startMs, endMs, durationMs,
                    )
                    onResult(if (r.successful) "提交成功" else "提交失败（HTTP ${r.statusCode}）")
                } finally {
                    submitInFlight.set(false)
                }
            }, "bilipnp-sponsor-submit").apply { isDaemon = true }.start()
        }
    }

    /** 片段投票（type：1=赞 0=踩，上游 voteOnSponsorTime 语义）。 */
    fun vote(uuid: String, up: Boolean, onResult: (String) -> Unit) {
        val userId = userIdOrEmpty()
        when {
            !SponsorIdentity.isValid(userId) -> onResult(MSG_NO_ID)
            !voteInFlight.compareAndSet(false, true) -> onResult(MSG_BUSY)
            else -> Thread({
                try {
                    val r = SponsorClient.vote(uuid, userId, if (up) 1 else 0)
                    onResult(if (r.successful) "投票成功" else "投票失败（HTTP ${r.statusCode}）")
                } finally {
                    voteInFlight.set(false)
                }
            }, "bilipnp-sponsor-vote").apply { isDaemon = true }.start()
        }
    }
}
