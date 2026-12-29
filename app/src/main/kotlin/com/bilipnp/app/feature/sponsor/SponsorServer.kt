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
     * 官方节点清单里除主站以外的节点（顺序即优先级）。
     *
     * ★★ 2026-12-29 实测（服务端 v2.2.1）：
     * - `bsb.prts.cc` 仍是主站，但 `/api/skipSegments/<hash4>` **不再稳定返回 200**：
     *   约 4 成请求会回 `302 Moved Temporarily`，`Location` 指向官方镜像之一
     *   （实测 `bsb.liangyixiao.top` / `bsb.wufeng.site` / `mirror.yqu.moe`）。
     *   模块此前禁止跟随重定向且备用清单为空 → 这些请求直接变成「0 条片段」。
     * - 服务端新增了官方节点清单接口：`GET /api/mirror/nodes`（插件用）与
     *   `GET /api/mirror/list`（官网镜像页用），返回 `type=primary|mirror` 的 `url`。
     *   下面这份就是 2026-12-29 从 `/api/mirror/nodes` 取到的 `online=true & ready=true` 节点
     *   （`bsb.prts.cc` 已作为主站单列，`rebsb-compatible.192325.xyz` 当时 offline 未收录）。
     * - 顺序按真机（SM-S9180，同一 Wi-Fi）实测延迟从低到高：
     *   liangyixiao 0.29s → yqu.moe 0.44s → wufeng 2.5s → mugendaimewtype 3.3s；
     *   `bsb.tongle.dev` / `120-25-171-215.sslip.io` 当时 TLS 握手被重置（000），
     *   仍按官方清单收在最后（节点恢复后可用；探活/降级会自动跳过死节点）。
     * - `bsb.mugendaimewtype.com` 在官方清单里也是 `type=primary`（第二个主站），
     *   对本模块而言与备用等价：同样是候选 + 允许重定向落点。
     *
     * 注意：**全部是 https**。`vote` / `setUsername` / `userInfo` 会把私有 ID 拼在 URL 上，
     * 不允许再出现明文 http 的官方节点（安全批1）。
     */
    val OFFICIAL_BACKUPS: List<String> = listOf(
        "https://bsb.liangyixiao.top",
        "https://mirror.yqu.moe",
        "https://bsb.wufeng.site",
        "https://bsb.mugendaimewtype.com",
        "https://bsb.tongle.dev",
        "https://120-25-171-215.sslip.io",
    )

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
     * 一个节点失败后，返回**下一个**候选（按清单顺序循环）；只剩自己一个候选时返回 `null`。
     *
     * ★ 2026-12-29：备用清单重新有了 6 个官方镜像，且 `active` 可能是其中任意一个
     *   （上次成功/探活选中的）。旧实现「不循环、到表尾就 null」会让排在表尾的节点
     *   一旦失败就再也试不到主站。现在绕回表头继续（调用方按 MAX_FAILOVER 限制总次数）。
     */
    fun nextAfter(base: String): String? {
        val list = candidates(disabled(), custom())
        if (list.isEmpty()) return null
        val n = normalize(base)
        val i = list.indexOfFirst { it.equals(n, true) }
        if (i < 0) return list.firstOrNull()
        if (list.size == 1) return null
        return list[(i + 1) % list.size]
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