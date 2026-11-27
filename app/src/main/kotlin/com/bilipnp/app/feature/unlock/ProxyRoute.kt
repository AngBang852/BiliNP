package com.bilipnp.app.feature.unlock

/**
 * 本地代理的路由**纯逻辑**（2026-11-08 审核修复 M-1）。
 *
 * 从 [UnlockProxy.handle] 里抽出来的原因：
 * 1. token 门禁是这条链路唯一的安全边界，必须能被 JVM 单测钉住
 *    （`handle` 需要真 socket，测不到）；
 * 2. 这里的 bug 代价极高 —— 少解析一段 token 就是整条换源播放 404，
 *    而症状只是"黑屏"，很难归因。
 *
 * 路由形态（`<token>` 是每进程随机的 128 bit 十六进制）：
 * ```
 * /<token>/p[?url=…&title=…]   → 内置播放页（player.html）
 * /<token>/hls.js              → hls.min.js（player.html 里是相对路径）
 * /<token>/m/<id>.m3u8         → 媒体列表（会被重写成新的 /m/ 与 /s/ 地址）
 * /<token>/s/<id>[.ext]        → 分片直传
 * /<token>/t/<id>.ts           → 拼好的 TS 流
 * ```
 */
internal sealed class ProxyRoute {
    /** 内置播放页。 */
    data object Player : ProxyRoute()

    /** hls.js 脚本。 */
    data object HlsJs : ProxyRoute()

    /** 任一媒体条目（列表 / 分片 / 拼流，具体走哪条由 `Entry` 自身字段决定）。 */
    data class Media(val id: Int) : ProxyRoute()

    /** 不匹配：token 错、路由未知、id 非法。一律对调用方回 404。 */
    data object NotFound : ProxyRoute()
}

internal object ProxyRouteParser {

    /**
     * 解析请求行里的 path。
     *
     * @param path 形如 `/<token>/p?url=…`
     * @param token 本进程的随机前缀；空串一律视为不匹配（防止"漏初始化"变成"全放行"）
     */
    fun parse(path: String, token: String): ProxyRoute {
        if (token.isEmpty()) return ProxyRoute.NotFound
        // ★ 必须先切掉 query：`/p?url=…` 若整段参与 split('/')，第二段会变成
        //   `p?url=…`，`when` 永远匹配不到 "p"（2026-11-08 写这层时踩到的真实坑）。
        val clean = path.substringBefore('?').substringBefore('#')
        val seg = clean.trimStart('/').split('/')
        if (seg.size < 2 || seg[0] != token) return ProxyRoute.NotFound
        return when (seg[1]) {
            "p" -> ProxyRoute.Player
            // player.html 里写的是相对路径 `src="hls.js"`，解析出来是 /<token>/hls.js；
            // 旧版页面用绝对 `/hls.js`，这里两个名字都认，避免页面与代码版本错配。
            "hls.js", "hls.min.js" -> ProxyRoute.HlsJs
            "m", "s", "t" -> {
                // 允许带扩展名（`.ts` / `.m4s`）：宿主播放器靠后缀判断容器类型。
                // id 从 1 开始（`UnlockProxy.seq`），0 / 负 / 非数字都算不匹配。
                val id = seg.getOrNull(2)?.substringBefore('.')?.toIntOrNull()
                if (id != null && id > 0) ProxyRoute.Media(id) else ProxyRoute.NotFound
            }
            else -> ProxyRoute.NotFound
        }
    }
}
