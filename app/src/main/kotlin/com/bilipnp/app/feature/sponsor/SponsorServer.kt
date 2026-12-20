package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 「空降助手」的**服务器连接**策略（2026-11-04，。
 *
 * ## 与浏览器插件对齐的三层
 *
 * 插件（`bsbsb.top` 官方扩展）的设置里是这么分的：
 * - **主站**：官方下发、自动更新 → `https://bsbsb.top`；
 * - **备用地址**：官方下发的备用节点（真机里是 2 个），主站不可用时自动切换；
 * - **官方别名 / 官方镜像 / 自定义**：手填地址，走用户自己的中转。
 *
 * 本模块按同样的结构实现，只是**清单是编译期常量**（没有官方「下发」接口可用），
 * 用户能：启用/停用每个备用、填一个自定义地址、一键重置回官方清单。
 *
 * ## 三条硬约束（都不能为了灵活性丢掉）
 *
 * 1. **只允许清单里的 base**：`SponsorClient` 每次请求都会把 host 拿来跟
 *    [allowedHosts] 比对，不在清单里的 URL 直接拒绝（模块跑在宿主进程里，
 *    宿主的 `usesCleartextTraffic=true` 对本模块同样生效，不能靠清单文件兜底）。
 * 2. **失败自动降级**：一个节点连不上就按清单顺序换下一个，成功过的节点记成
 *    `active`，下次优先用它（避免每次都从坏节点开始等超时）。
 * 3. **不做后台轮询**：探活只在「用户点检测」和「请求失败」时发生，
 *    静默联网不在本功能的设计里。
 */
internal object SponsorServer {

    /**
     * 官方主站。
     *
     * ★★ 2026-12-13 实测：**原主站 `https://bsbsb.top` 已停止服务** ——
     *   官方公告《项目停止维护公告》（2026-12-04）写明「配套服务端已经彻底停止」，
     *   `/api/skipSegments/…` 与 `/api/videoLabels/…` 均返回 **404**；备用 `bsbsb.cc` 的
     *   **SSL 握手直接失败**（证书/域名已下线）。
     *
     *   现在的主站是社区接续项目 **「我将如闪电般空降」`https://bsb.prts.cc`**：
     *   同一套 API 契约（`/api/skipSegments/<hash4>`、`/api/videoLabels/<hash4>` 均 200，
     *   返回 `videoID` / `segments[].category` / `actionType` / `segment` / `UUID`，字段与本模块解析器完全对齐）。
     */
    const val OFFICIAL_MAIN = "https://bsb.prts.cc"

    /**
     * 备用节点（顺序即优先级）。
     *
     * **清空**。
     *
     * 两个原官方节点都已实测不可用（详见 [OFFICIAL_MAIN] 的 KDoc）：
     * - `bsbsb.top` 服务端彻底停止（404）；
     * - `bsbsb.cc` SSL 握手失败。
     *
     * 留着它们只会让「主站失败 → 逐个试备用」白白多花 10 秒以上（cc 是 SSL 超时），
     * 而且试完依然是失败 —— 不如直接暴露「当前只有主站」这个事实。
     *
     * 将来若有新的可用节点：加到本列表即可（`candidates()` / `allowedHosts()` 都会自动带上）。
     *
     * ★ 2026-12-04 安全批1：原来的 `http://103.236.70.57:9876`（明文 http 的官方别名）
     *   **已移除** —— `vote` / `setUsername` / `userInfo` 会把私有 ID 拼在 URL 里发出去，
     *   落到明文节点就是凭据明文出站。`SponsorClient.post` 另有一道「只放行 https」的闸。
     */
    val OFFICIAL_BACKUPS: List<String> = emptyList()

    // ---- 纯函数（JVM 可测）------------------------------------------------------

    /**
     * 规范化一个 base 地址：去空白、去尾部 `/`、**缺协议时补 `https://`**（不补 http）。
     *
     * @return 规范化后的 base；空串或形态非法（无主机）返回 `null`
     */
    fun normalize(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        // ★ 2026-11-04 单测抓到的坑：`ftp://example.com` 会被下面「补 https://」那段
        //   拼成 `https://ftp://example.com`，然后当作合法地址放行。
        //   ⇒ **已经带 `://` 的，协议不在白名单里就直接拒绝**，不补前缀。
        val explicitScheme = v.substringBefore("://", "")
        if (v.contains("://") && explicitScheme.lowercase() !in setOf("http", "https")) return null
        val withScheme = when {
            v.startsWith("http://", true) || v.startsWith("https://", true) -> v
            v.startsWith("//") -> "https:$v"
            else -> "https://$v"
        }
        val trimmed = withScheme.trimEnd('/')
        // 至少要是 `scheme://host` 且 host 非空
        val idx = trimmed.indexOf("://")
        if (idx <= 0) return null
        val scheme = trimmed.substring(0, idx).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val rest = trimmed.substring(idx + 3)
        if (rest.isEmpty() || rest.startsWith("/")) return null
        return "$scheme://$rest"
    }

    /** 从 base 里取 host（含端口），取不到返回空串。 */
    fun hostOf(base: String?): String {
        val v = base?.trim().orEmpty()
        val idx = v.indexOf("://")
        if (idx <= 0) return ""
        return v.substring(idx + 3).substringBefore('/')
    }

    /**
     * 组装候选清单：**主站 → 未停用的备用 → 自定义**（去重、去空）。
     *
     * @param disabled 被用户停用的 base（规范化后比对）
     * @param custom   自定义地址（可空）
     */
    fun candidates(disabled: Set<String>, custom: String?): List<String> {
        val out = ArrayList<String>(4)
        fun add(raw: String?) {
            val n = normalize(raw) ?: return
            if (n in disabled) return
            // 已停服的节点：不再作为候选（否则 200 + "Service unavailable" 会把请求钉死在上面）
            if (hostOf(n) in DEAD_HOSTS) return
            if (out.any { it.equals(n, ignoreCase = true) }) return
            out.add(n)
        }
        add(OFFICIAL_MAIN)
        OFFICIAL_BACKUPS.forEach { add(it) }
        add(custom)
        return out
    }

    /**
     * 已确认停服的节点（返回 200 + 纯文本，不再提供数据）。
     *
     * `bsbsb.top` 是 9.21 时代的主站，2026-12 起只回 `Service unavailable`；
     * 它可能仍被用户配置成「自定义节点」或残留在 active 里，按 host 直接排除。
     */
    private val DEAD_HOSTS = setOf("bsbsb.top")

    /** 全清单（含被停用的，设置页要用它列出每一行）。 */
    fun all(custom: String?): List<String> {
        val out = ArrayList<String>(4)
        (listOf(OFFICIAL_MAIN) + OFFICIAL_BACKUPS).forEach {
            normalize(it)?.let { n -> if (out.none { o -> o.equals(n, true) }) out.add(n) }
        }
        normalize(custom)?.let { n -> if (out.none { o -> o.equals(n, true) }) out.add(n) }
        return out
    }

    /** 这个 base 是否官方（主站或官方备用）。 */
    fun isOfficial(base: String?): Boolean {
        val n = normalize(base) ?: return false
        return n == normalize(OFFICIAL_MAIN) ||
            OFFICIAL_BACKUPS.any { normalize(it).equals(n, ignoreCase = true) }
    }

    /**
     * 某项在设置页里的名字。
     *
     * 2026-12-13：原实现对 `bsbsb.cc` 是**硬编码** `-> "备用 1"`，备用清空后它还挂着，
     * 会把一个已经不是官方节点的地址显示成「备用 1」。现在改成**按清单索引算**，
     * 以后加减备用节点不用再动这里。
     */
    fun labelOf(base: String): String {
        val n = normalize(base) ?: return "自定义"
        if (n == normalize(OFFICIAL_MAIN)) return "主站"
        val idx = OFFICIAL_BACKUPS.indexOfFirst { normalize(it) == n }
        return if (idx >= 0) "备用 ${idx + 1}" else "自定义"
    }

    // ---- 运行期状态（Prefs 落盘）-------------------------------------------------

    /** 用户填的自定义地址（空 = 没有）。 */
    fun custom(): String = Prefs.string(Prefs.K_SPONSOR_SERVER_CUSTOM)

    /**
     * 某个节点的**开关键**。
     *
     * 官方备用按 host 生成（`sponsor.server.on.bsbsb.cc`）；
     * 自定义那格固定用 `sponsor.server.on.custom` —— 改地址不该丢开关状态。
     */
    fun enabledKey(base: String): String {
        val n = normalize(base) ?: return Prefs.K_SPONSOR_SERVER_ON_CUSTOM
        return if (isOfficial(n) && !n.equals(normalize(OFFICIAL_MAIN), true)) {
            Prefs.K_SPONSOR_SERVER_ON_PREFIX + hostOf(n)
        } else {
            Prefs.K_SPONSOR_SERVER_ON_CUSTOM
        }
    }

    /** 该节点是否启用（**没写过 = 启用**）。 */
    fun isEnabled(base: String): Boolean {
        val n = normalize(base) ?: return false
        if (n.equals(normalize(OFFICIAL_MAIN), true)) return true   // 主站恒启用
        return Prefs.bool(enabledKey(n), true)
    }

    /** 打开/关闭一个节点。 */
    fun setEnabled(base: String, on: Boolean) {
        val n = normalize(base) ?: return
        if (n.equals(normalize(OFFICIAL_MAIN), true)) return
        Prefs.putLocal(enabledKey(n), on)
        Logger.i("sponsor", "server ${hostOf(n)} enabled=$on")
        // 关掉的正好是当前节点 ⇒ 复位，让下次请求从清单第一个重新挑
        if (!on && normalize(Prefs.string(Prefs.K_SPONSOR_SERVER_ACTIVE)) == n) {
            Prefs.putLocal(Prefs.K_SPONSOR_SERVER_ACTIVE, "")
        }
    }

    /**
     * 被停用的节点集合。
     *
     * 2026-11-04 起由**逐节点开关**推导（`sponsor.server.off` 那个换行列表是上一版实现，
     * 保留键位只是为了不破坏已存在的配置；这里同时把它当作「历史停用」兜底读一次）。
     */
    fun disabled(): Set<String> {
        val legacy = Prefs.parseTokens(Prefs.string(Prefs.K_SPONSOR_SERVER_OFF))
            .mapNotNull { normalize(it) }
            .toSet()
        return all(custom()).filterNot { isEnabled(it) }.toSet() + legacy
    }

    /** 恢复全部节点为启用（重置用）。 */
    fun enableAll() {
        val allNodes = listOf(OFFICIAL_MAIN) + OFFICIAL_BACKUPS + listOfNotNull(normalize(custom()))
        allNodes.forEach { setEnabled(it, true) }
    }

    /** 当前生效的 base（上次成功过的，否则清单第一个）。 */
    fun active(): String {
        val list = candidates(disabled(), custom())
        if (list.isEmpty()) return normalize(OFFICIAL_MAIN)!!
        val saved = normalize(Prefs.string(Prefs.K_SPONSOR_SERVER_ACTIVE))
        if (saved != null && list.any { it.equals(saved, true) }) {
            return list.first { it.equals(saved, true) }
        }
        return list.first()
    }

    /** 记一次成功（下次优先用它）。 */
    fun markOk(base: String) {
        val n = normalize(base) ?: return
        if (Prefs.string(Prefs.K_SPONSOR_SERVER_ACTIVE) != n) {
            Prefs.putLocal(Prefs.K_SPONSOR_SERVER_ACTIVE, n)
            Logger.i("sponsor", "server active -> $n")
        }
    }

    /**
     * 一个节点失败后，返回**下一个**候选；没有下一个返回 `null`。
     *
     * 只按「清单顺序里 current 之后的那一个」取，不做循环 —— 一轮都失败了
     * 就该让调用方放弃本次请求（而不是绕回来继续打同一个死节点）。
     */
    fun nextAfter(base: String): String? {
        val list = candidates(disabled(), custom())
        val n = normalize(base)
        val i = list.indexOfFirst { it.equals(n, true) }
        if (i < 0) return list.firstOrNull()
        return list.getOrNull(i + 1)
    }

    /** 这个 base 是否允许请求（在候选清单里）。 */
    fun allowed(base: String): Boolean {
        val n = normalize(base) ?: return false
        return candidates(disabled(), custom()).any { it.equals(n, true) }
    }

    /** 供 `SponsorClient` 做 host 白名单校验。 */
    fun allowedHosts(): Set<String> =
        candidates(disabled(), custom()).map { hostOf(it) }.filter { it.isNotEmpty() }.toSet()

    /** 设置页的一行摘要。 */
    fun summary(): String {
        val list = candidates(disabled(), custom())
        val act = active()
        return "当前 ${hostOf(act)} · 可用节点 ${list.size}/${all(custom()).size}"
    }
}