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
            // 2026-12-12 审核 P1-1：探针只在 debug 包写盘（发布包不落用户数据）。
            if (com.bilipnp.app.core.util.DebugMode.on) {
                val d = Prefs.appContext?.getExternalFilesDir("probe")
                if (d != null) java.io.File(d, "comment_bg.txt").appendText("self face = $name\n")
            }
        }
    }

    /**
     * 从本地配置恢复（进程重启后仍可用）。
     *
     * 2026-12-12 审核 P2-3：`restore()` / `isMine()` / `isFaceUrl()` / `refreshForAccount()`
     * 与 `ownerMid` 已删除 —— 它们的使用者 `CommentBgLocalHook`（评论背景）在 2026-12-11
     * 整体下线，之后全仓零调用。本对象现在只保留「记录自己的头像文件名」这一件事。
     */
    private const val K = "roam.self_face_file"
}
