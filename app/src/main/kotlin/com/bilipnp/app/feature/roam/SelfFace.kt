package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * **当前登录用户的头像地址（face URL）**（2026-12-08）。
 *
 * ## 为什么必须用它做身份
 *
 * 之前用「头像挂件 URL」当身份信号，结果**别人的卡片也被替换**了 ——
 * 因为挂件 URL 是**装扮套装共享**的，所有戴同款挂件的人都是同一个地址。
 *
 * 真正账号唯一的只有头像：`https://iX.hdslb.com/bfs/face/<hash>.jpg`。
 * 它从空间页 JSON 的 `AVATAR_LAYER` 里取（[SpaceCoverOverride] 已经在遍历那棵树）。
 *
 * 拿到 hash 后，图片层只要看到 `/bfs/face/<我的 hash>` 就知道
 * 「正在合成我这条评论」，紧随其后的卡图才是我的。
 */
internal object SelfFace {

    /** 我的头像文件名（`<hash>.jpg`），空串表示还没记录到。 */
    @Volatile
    var file: String = ""
        private set

    /** 记录我的头像地址（只认 `/bfs/face/` 下的）。 */
    fun record(url: String?) {
        if (url.isNullOrBlank()) return
        if (!url.contains("/bfs/face/")) return
        val name = url.substringBefore('?').substringAfterLast('/')
        if (name.isBlank() || !name.contains('.')) return
        if (name == file) return
        file = name
        runCatching {
            Prefs.putLocal(K, name)
            val d = Prefs.appContext?.getExternalFilesDir("probe")
            if (d != null) java.io.File(d, "comment_bg.txt").appendText("self face = $name\n")
        }
    }

    /** 从本地配置恢复（进程重启后仍可用）；没有就尝试从账号信息里读一次。 */
    fun restore() {
        if (file.isNotBlank()) return
        val v = runCatching { Prefs.string(K) }.getOrDefault("")
        if (v.isNotBlank()) {
            file = v
            return
        }
        // 兜底：账号信息里的 face（不同版本入口不同，逐个试）
        for (name in listOf(
            "com.bilibili.lib.accountinfo.AccountInfoRuntime",
            "com.bilibili.lib.accounts.AccountRuntime",
        )) {
            val face = runCatching {
                val cls = Class.forName(name, false, javaClass.classLoader)
                val inst = cls.getMethod("getAccountInfo").invoke(null)
                val info = inst?.javaClass?.getMethod("getAccountInfoFromCache")?.invoke(inst)
                info?.javaClass?.getMethod("getFace")?.invoke(info) as? String
            }.getOrNull()
            if (!face.isNullOrBlank() && face.contains("/bfs/face/")) {
                record(face)
                if (file.isNotBlank()) return
            }
        }
    }

    /** 这个 URL 是不是我的头像。 */
    fun isMine(url: String): Boolean {
        if (file.isBlank()) return false
        if (!url.contains("/bfs/face/")) return false
        // ★ 头像地址常带处理后缀（`@120w_120h.jpg` / `?x-oss-...`），必须去掉再比。
        val base = url.substringBefore('?').substringBefore('@')
        return base.endsWith(file)
    }

    /** 这个 URL 是不是头像（不判身份，诊断用）。 */
    fun isFaceUrl(url: String): Boolean = url.contains("/bfs/face/")

    /** 记下当时登录的 mid：**换号后自动失效重取**，不需要用户再进一次空间页。 */
    @Volatile
    private var ownerMid: String = ""

    /** 若当前登录账号和记录时不同，清掉缓存重新识别。 */
    fun refreshForAccount() {
        val mid = runCatching { SelfMid.get() }.getOrDefault("")
        if (mid.isBlank()) return
        if (ownerMid.isNotBlank() && ownerMid != mid) {
            file = ""
            ownerMid = mid
            runCatching { Prefs.putLocal(K, "") }
        } else if (ownerMid.isBlank()) {
            ownerMid = mid
        }
    }

    private const val K = "roam.self_face_file"
}
