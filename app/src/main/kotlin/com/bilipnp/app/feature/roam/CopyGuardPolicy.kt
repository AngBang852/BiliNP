package com.bilipnp.app.feature.roam

/**
 * 复制治理的**纯逻辑层**（无 Android 依赖 → 可 JVM 单测）。
 *
 * ## 为什么这里不复刻上游的锚点
 * 上游 `comment_copy`（去除长按复制）/ `comment_copy_enhance`（长按自由复制）/
 * `copy_comment`（评论自由复制）在哔哩漫游里是 **6 组 opcode 形状指纹 + synthetic 字段**
 * （`BaseCommentCopyFingerprint` 变体），针对的是评论模块那些**无法用 DexKit 字符串锚点
 * 表达**的类。7.4.0 上该模块名也确实与上游 FQCN 不同：
 * `com.bilibili.app.comment3.ui.widget.menu.CommentMoreMenuItemHolder` **18 个 dex 全量字节扫描
 * 0 命中**（`CommentMoreMenuItemHolder` / `comment3` 均不存在），7.4.0 只有 `com.bilibili.app.comment2`。
 *
 * ⇒ 本模块改用**框架级锚点 + 调用栈分类**（技术方案 §5.1.2 方法学修正：字符串池在位 ≠ 类定义在位，
 * 凡上游结构性指纹一律重建等价锚点）：
 *
 * 1. `android.content.ClipboardManager.setPrimaryClip(ClipData)` —— 所有复制的**唯一汇聚点**，
 *    Android 框架公开 API，跨版本稳定（7.4.0 全覆盖，见下 [LONG_PRESS_PREFIXES] 的来源）；
 * 2. `android.widget.TextView.onTextContextMenuItem(int)` —— 平台文本选择菜单的「复制」项，
 *    命中的就是**精确的长按→选择→复制**路径，不需要任何猜测。
 *
 * 本文件只做两件事：**判定来源**（[classify]）与**给出处置**（[decide]）。
 *
 * ## LONG_PRESS_PREFIXES 的证据来源（不是猜的）
 * 对 7.4.0 的 18 个 dex 做 `dexdump -d` 后，扫描全部 `ClipboardManager.setPrimaryClip`
 * 调用点（真实指令级，非字符串池），得到 18 处写入点，按语义分三类：
 *
 * - **文本长按 / 菜单复制（本功能治理对象）**：`EllipsizingTextView`（动态卡文本，
 *   `com.bilibili.ad.adview.following.widget`）、`ChatMsgFragment`（直播间聊天）、
 *   `BangumiChatMsgFragment`（番剧聊天）、`column.web`（专栏）、`pangu.region`（分区页）、
 *   `ContributionsFragment`（音乐投稿）、`HelpFragment`（帮助页）、`video.section.info`（视频简介）、
 *   `comm.supermenu`（评论/动态长按菜单框架）；
 * - **明确放行**：播放器进度控件 5 个（长按复制"当前进度"是**善意**行为）、
 *   `fasthybrid`（H5 桥）、`netdiagnose`、`cheese`（课堂）、`androidx.preference`
 *   （设置页长按复制摘要 —— 模块自己的设置页也走这条）；
 * - **通用工具 / 无法判定**：`com.bilibili.droid.ClipboardHelper`（分享面板也用它）、
 *   其余未列出的类 → [CopyOrigin.UNKNOWN] → **放行**（不猜、不误伤）。
 *
 * 处置规则见 [decide]：本模块**只吞掉"长按文本复制"这一类**，
 * 链接类文本（http/https/bilibili://）永不拦截 —— 复制分享链接是刚需，不能被治理掉。
 */
enum class CopyOrigin {
    /** 长按文本 / 文本选择菜单触发的复制（治理对象）。 */
    LONG_PRESS_TEXT,

    /** 明确放行的来源（播放器进度、H5 桥、设置页摘要…）。 */
    OTHER,

    /** 本模块自己写的剪贴板 —— 必须放行，否则「复制全部」会被自己吞掉（自噬）。 */
    SELF,

    /** 表中未列出的来源 → 放行。 */
    UNKNOWN,
}

/**
 * 一次复制的处置结果。两个维度**互相独立**，不要合并成单一枚举：
 *
 * - [swallow]：是否**不执行**原始剪贴板写入；
 * - [showDialog]：是否弹「自由复制内容」对话框。
 *
 * 2026-12-03 合并为单开关后，两者总是同时为真；保留两个字段是为了诊断日志
 * 仍能区分「吞掉」与「弹框」两个动作，也方便将来扩展。
 */
data class CopyDecision(val swallow: Boolean, val showDialog: Boolean) {
    val isPass: Boolean get() = !swallow && !showDialog

    companion object {
        val PASS = CopyDecision(swallow = false, showDialog = false)
    }
}

object CopyGuardPolicy {

    /** 弹框正文上限：超长评论不把对话框撑爆（只影响展示，不影响拦截判定）。 */
    const val MAX_DIALOG_TEXT = 4000

    /** **代码包名**（不是 applicationId）—— 用于 `CopyGuardFeature.frames()` 的类名前缀判定。 */
    const val SELF_PACKAGE = "com.bilipnp.app"

    /** 明确的**放行**前缀（先于 [LONG_PRESS_PREFIXES] 判定，即放行表优先）。 */
    internal val ALLOW_PREFIXES: List<String> = listOf(
        // 播放器进度控件：长按复制"当前进度"是用户主动要的，不是误触
        "com.bilibili.playerbizcommon",
        "com.bilibili.bangumi.ui.page.detail.playerV2",
        "tv.danmaku.bili.videopage.player",
        "com.bilibili.ad.adview.imax",
        // H5 桥 / 诊断 / 课堂
        "com.bilibili.lib.fasthybrid",
        "com.bilibili.netdiagnose",
        "com.bilibili.cheese",
        // 设置页长按复制摘要（含本模块设置页）
        "androidx.preference",
        // 通用工具类：分享面板等处也在用，无法区分语义 → 放行
        "com.bilibili.droid.ClipboardHelper",
    )

    /** **长按文本复制**的来源前缀（7.4.0 指令级剪贴板写入点实测表 + 9.21 增量）。 */
    internal val LONG_PRESS_PREFIXES: List<String> = listOf(
        // 动态 / 广告卡正文（长按文本）
        "com.bilibili.ad.adview.following.widget.EllipsizingTextView",
        "com.bilibili.bplus.followingcard",
        // 私信 / 直播间聊天 / 番剧聊天
        "com.bilibili.chatroom.ui.ChatMsgFragment",
        "com.bilibili.bangumi.ui.page.detail.im.ui.BangumiChatMsgFragment",
        // 评论区 / 动态长按菜单框架
        "com.bilibili.app.comm.supermenu",
        "com.bilibili.app.comment2",
        "com.bilibili.app.comment3",
        // 专栏 / 分区页 / 音乐投稿 / 帮助页 / 视频简介
        "com.bilibili.column.web",
        "com.bilibili.app.pangu.region",
        "com.bilibili.music.podcast.legacy.fragment.ContributionsFragment",
        "com.bilibili.app.preferences.fragment.HelpFragment",
        "tv.danmaku.bili.ui.video.section.info",
        // 通用文本 TextView 选择路径（防漏网；此时栈里通常也有 android.widget.TextView）
        "android.widget.TextView",
        // ---- 9.21 增量（DEX 实证）----
        // ① 评论区已迁到 `kntr.common.comment` 的 Compose 卡片：
        //    `Lkntr/common/comment/card/ui/i#a` const-string「长按弹出更多操作菜单」、
        //    `Lcpu#b`「长按可直接回复这条评论」。
        //    评论菜单里点「复制」时，复制动作也在 comment 模块内发起，
        //    最终落 `android.content.ClipboardManager#setPrimaryClip`。
        "kntr.common.comment",
        // ② Compose 文本选择菜单的复制（等价于平台 `TextView.onTextContextMenuItem` 的精确路径）。
        //    动态详情页（Opus）正文是 Compose SelectionContainer，长按 → 选择 → 复制 走这里。
        "androidx.compose.foundation.text.selection",
        "androidx.compose.ui.platform",
        // ③ 动态详情页（Opus / followinglist）正文的复制入口。
        "com.bilibili.bplus.followinglist",
        "com.bilibili.bplus.followingcard",
    )

    /**
     * 按调用栈分类来源。栈帧顺序 = 由内向外（最近的先）。
     *
     * 判定顺序：**放行表 → 治理表 → UNKNOWN**。
     * 放行表优先是刻意的：`ClipboardHelper` 这种"谁都在用"的类不应因某一条治理规则被误伤。
     *
     * ## 为什么不从栈推导 SELF（F1 修正）
     * 旧逻辑 `if (frames.any { it.startsWith(SELF_PACKAGE) }) return SELF` 有致命缺陷：
     * 钩子的拦截器 lambda 恒在调用栈里（`CopyGuardFeature` 的 `installClipboardHook` lambda），
     * 所以栈中**必然**出现本模块包名 → 恒返回 SELF → `decide` 见 `origin != LONG_PRESS_TEXT` →
     * 恒 PASS → `chain.proceed()` —— 「去除长按复制」主通道在真机上**永不放行**，功能形同虚设。
     *
     * 自噬判定改用**非栈信号**：`CopyGuardFeature` 写剪贴板时 label 固定为 `bilipnp-free-copy`，
     * 钩子读该 label 直接放行（见 [CopyGuardFeature.SELF_CLIP_LABEL]）。[CopyOrigin.SELF] 枚举值
     * 保留供 `decide` 的前置否决使用，但不再由 `classify` 从栈推导产生。
     *
     * @param frames 栈帧类名（`StackTraceElement.className`），已去掉前导本模块帧
     */
    fun classify(frames: List<String>): CopyOrigin {
        if (frames.any { f -> ALLOW_PREFIXES.any { f.startsWith(it) } }) return CopyOrigin.OTHER
        if (frames.any { f -> LONG_PRESS_PREFIXES.any { f.startsWith(it) } }) return CopyOrigin.LONG_PRESS_TEXT
        return CopyOrigin.UNKNOWN
    }

    /**
     * 链接类文本判定：**单行 + 以 scheme 开头 + 无空白**。
     *
     * 三条同时成立才算链接 —— 目的是不误伤"评论里带网址"（多行/含空白 → 仍按文本治理）。
     */
    fun isLinkLike(text: String?): Boolean {
        val t = text?.trim() ?: return false
        if (t.isEmpty()) return false
        if (t.any { it.isWhitespace() }) return false
        return LINK_PREFIXES.any { t.startsWith(it, ignoreCase = true) }
    }

    private val LINK_PREFIXES = listOf("http://", "https://", "bilibili://", "www.")

    /** 归一：去首尾空白；空串 → null；超长截断到 [MAX_DIALOG_TEXT]。 */
    fun normalize(text: CharSequence?): String? {
        val t = text?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return null
        return if (t.length > MAX_DIALOG_TEXT) t.substring(0, MAX_DIALOG_TEXT) else t
    }

    /**
     * 最终处置（2026-12-03 合并为单开关「长按自由复制」）。
     *
     * 开关开 + 来源是长按文本 + 文本非链接 ⇒ **吞掉原写入 + 弹「自由复制内容」框**；
     * 其余一律 [CopyDecision.PASS]。
     *
     * 前置否决：文本空 / 链接类 / 来源非 [CopyOrigin.LONG_PRESS_TEXT]。
     * 链接类永不拦截 —— 复制分享链接是刚需。
     */
    fun decide(
        enabled: Boolean,
        origin: CopyOrigin,
        text: CharSequence?,
    ): CopyDecision {
        if (!enabled) return CopyDecision.PASS
        val body = normalize(text) ?: return CopyDecision.PASS
        if (isLinkLike(body)) return CopyDecision.PASS
        if (origin != CopyOrigin.LONG_PRESS_TEXT) return CopyDecision.PASS
        return CopyDecision(swallow = true, showDialog = true)
    }

    /**
     * 长按意图时间窗（2026-12-04）：**不依赖混淆类名表**的判定入口。
     *
     * ## 为什么需要第二条判定通道
     * [decide] 依赖 [LONG_PRESS_PREFIXES] 这张**类名表**，而 9.21 的评论与动态详情页
     * 已经整体迁到 Compose（`kntr.common.comment`、`androidx.compose.*`），宿主自己的
     * 长按菜单也不再是 `bplus.followingcard`。类名表按版本必然漂移 —— 用户遇到的
     * 「评论里点复制还是直接复制」「动态详情页长按只是复制全部」两件事，根因都是
     * 来源被判成 [CopyOrigin.UNKNOWN] → 放行。
     *
     * 时间窗通道换个角度：**长按是用户动作，剪贴板写入是它的后果**。
     * 只要在 [LONG_PRESS_WINDOW_MS] 内发生过长按，且来源不在明确放行表里，
     * 这次写入就是长按派生的，按长按复制治理。类名完全不参与判定，跨版本不漂移。
     *
     * 窗口取 10 秒的依据：评论区长按 → 宿主菜单弹出 → 手指移到「复制」→ 点下去，
     * 正常操作 2~4 秒；动态详情页长按 → 复制全部 立即发生。10 秒足够覆盖慢手，
     * 又不会把「长按看菜单、十秒后再单独复制别处」误判进来。
     *
     * @param longPressAgeMs 距最近一次长按的毫秒数；负值表示当前会话没有长按记录
     */
    fun decideWithLongPress(
        enabled: Boolean,
        origin: CopyOrigin,
        text: CharSequence?,
        longPressAgeMs: Long,
    ): CopyDecision {
        if (!enabled) return CopyDecision.PASS
        val body = normalize(text) ?: return CopyDecision.PASS
        if (isLinkLike(body)) return CopyDecision.PASS
        // 明确放行（播放器进度 / H5 桥 / 设置页摘要 / 通用工具类）与自噬，一律不动。
        if (origin == CopyOrigin.OTHER || origin == CopyOrigin.SELF) return CopyDecision.PASS
        if (origin == CopyOrigin.LONG_PRESS_TEXT) return CopyDecision(swallow = true, showDialog = true)
        // UNKNOWN：只有确实刚长按过，才认定是长按派生写入。
        if (longPressAgeMs in 0..LONG_PRESS_WINDOW_MS) return CopyDecision(swallow = true, showDialog = true)
        return CopyDecision.PASS
    }

    /** 长按意图时间窗（毫秒）：距最近一次长按多久内的剪贴板写入算「长按派生」。 */
    const val LONG_PRESS_WINDOW_MS = 10_000L

    /** 对话框标题（对齐上游 `K5.d()`：标题「自由复制内容」）。 */
    const val DIALOG_TITLE = "自由复制内容"

    /** 对话框按钮文案（上游 positive=「分享」/neutral=「复制全部」/negative=cancel；本模块取复制+关闭）。 */
    const val BUTTON_COPY_ALL = "复制全部"
    const val BUTTON_CLOSE = "关闭"

    /** 诊断摘要，只记录判定结果，不落剪贴板内容（正文可能敏感）。 */
    fun describe(origin: CopyOrigin, decision: CopyDecision): String =
        "origin=$origin swallow=${decision.swallow} dialog=${decision.showDialog}"
}
