package com.bilipnp.app.feature.unlock

import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.util.Logger
import java.lang.ref.WeakReference
import java.util.ArrayDeque

/**
 * **覆盖层注册表**（2026-11-06）—— [UnlockOverlay] 的对外唯一入口。
 *
 * ## 为什么要有这一层
 *
 * 覆盖层本身是「一次性资源」：一个 WebView、一个定时器、一个挂在宿主播放器里的 View。
 * 而「谁去挂它」有好几处可能：
 *
 * - 播放页 Fragment 的 `onViewCreated` / `onCreateView` 的 after（拿到返回的 View）；
 * - 播放器控制层的 widget 装配（`PlayerInsetControllerWidget;->c0(...)`）；
 * - 后续的「解析按钮」模块（用户点中一条线路时才真正启动）。
 *
 * 如果每个调用点都自己 `new` 一个覆盖层，就会出现**两个 WebView 同时拉同一条流**
 * （采集站会当成盗链，两边一起卡）。所以这里做成极小的单例，只保存三样东西：
 *
 * 1. 宿主容器引用（弱引用，防 Activity 泄漏）；
 * 2. 当前线路（url / referer / title）；
 * 3. 外部挂进来的几个回调（换源弹窗、弹幕开关、官方暂停/恢复）。
 *
 * 其余状态全部留在 [UnlockOverlay] 里。
 *
 * ## 宿主容器怎么拿（dex 实证，见 docs/播放器覆盖层调研.md §1.2 / §1.5）
 *
 * 官方播放器 View 就是 `tv.danmaku.biliplayerimpl.panel.c`（`FrameLayout`，黑底，
 * `MATCH_PARENT`，`getView()` 返回自身）。所以只要**拿到播放页 Fragment 的 View**，
 * 在它的子树里按类名找这个 FrameLayout 就行 —— 不用 hook `panel/c` 内部任何东西。
 *
 * 调用方典型的两种接法：
 *
 * ```kotlin
 * // A. 已经拿到 Fragment 的 View（onViewCreated 的 after）
 * UnlockOverlayRegistry.attachFromFragmentView(view, view.context)
 *
 * // B. 自己已经找到容器（例如 dump 过 View 树）
 * UnlockOverlayRegistry.attach(container, ctx)
 *
 * // 用户点中某条线路
 * UnlockOverlayRegistry.play(line.url, line.referer, "番剧名 第3集")
 *
 * // 退出 / 换集 / Fragment 销毁
 * UnlockOverlayRegistry.detach()
 * ```
 *
 * 所有入口都吞异常（`runCatching`）：宿主是 B 站主进程，任何异常冒出去都会变成闪退。
 */
internal object UnlockOverlayRegistry {

    private const val TAG = "unlock.overlay"

    /** 官方播放器容器的类名（dex 实证；混淆名，版本升级后可能变，所以下面还有兜底）。 */
    private const val PANEL_CLASS = "tv.danmaku.biliplayerimpl.panel.c"

    /** 兜底判据：类名里带这些片段的 `FrameLayout` 也认。 */
    private val PANEL_HINTS = arrayOf("biliplayerimpl", "biliplayerv2.panel")

    /** 遍历 View 树的上限：播放页子树一般几十个节点，200 足够且能防病态结构。 */
    private const val MAX_NODES = 200

    /** 一条线路。`title` 约定为 `番剧名 第N集`（「线路」按钮靠它反推搜索词）。 */
    internal data class Line(
        val url: String,
        val referer: String?,
        val title: String,
    )

    private var hostRef: WeakReference<ViewGroup>? = null

    @Volatile
    private var line: Line? = null

    // ------------------------------------------------------------------ 外部回调
    //
    // 全是「可选挂钩」：没挂就退回本模块自己的默认实现，挂了就完全交给对方。

    @Volatile
    private var switchHandler: ((Context, String) -> Unit)? = null

    @Volatile
    private var danmakuHandler: ((Boolean) -> Unit)? = null

    @Volatile
    private var pauseOfficial: (() -> Unit)? = null

    @Volatile
    private var resumeOfficial: (() -> Unit)? = null

    // ================================================================== 入口

    /** 挂上覆盖层（[hostPlayer] 必须是宿主播放器容器，不是 Activity 根布局）。 */
    fun attach(hostPlayer: ViewGroup, ctx: Context) {
        runCatching {
            hostRef = WeakReference(hostPlayer)
            UnlockOverlay.attach(hostPlayer, ctx)
            // 官方解码器还在跑：能暂停就暂停（省电/省带宽）。
            // 没挂这个回调也不影响「看不见 + 点不到」。
            runCatching { pauseOfficial?.invoke() }
            Logger.i(TAG, "attach ok active=" + UnlockOverlay.isAttached())
        }.onFailure { Logger.w(TAG, "attach: " + it.javaClass.simpleName) }
    }


    /**
     * 换线路 / 首次播放：把地址交给覆盖层。
     *
     * @return true = 覆盖层已接管（或宿主刚挂上、即将开播）；false = 还没挂宿主，
     *   线路只是记下来了 —— 调用方要给用户可见反馈（2026-11-07 修「点线路没反应」：
     *   旧版这里和 [UnlockOverlay.play] 都是静默返回，用户完全看不出发生了什么）。
     */
    fun play(url: String, referer: String?, title: String): Boolean {
        if (url.isBlank()) {
            Logger.w(TAG, "play: empty url")
            return false
        }
        line = Line(url, referer, title)
        if (host() == null) {
            // 还没挂宿主（例如「解析按钮」先于 Fragment onViewCreated 触发）：
            // 线路记下来，等 attach 时覆盖层会自动拿它开播
            Logger.w(TAG, "play: 覆盖层未挂载，线路已记录待 attach")
        }
        return runCatching { UnlockOverlay.play(url, referer, title) }
            .onFailure { Logger.w(TAG, "play: " + it.javaClass.simpleName) }
            .getOrDefault(false)
    }

    /** 拆掉覆盖层，官方播放器恢复可见。 */
    fun detach() {
        runCatching {
            UnlockOverlay.detach()
            hostRef = null
        }.onFailure { Logger.w(TAG, "detach: " + it.javaClass.simpleName) }
    }

    /** 覆盖层自己关掉时回调（用户点了「退出」按钮）：清状态 + 恢复官方解码器。 */
    internal fun onOverlayDetached() {
        hostRef = null
        runCatching { resumeOfficial?.invoke() }
    }

    /** 「线路」按钮：有外部实现就交给它，否则由覆盖层自己弹（见 UnlockOverlay）。 */
    fun switchLine(ctx: Context) {
        val h = switchHandler
        if (h == null) {
            Logger.i(TAG, "switchLine: 无外部实现，走覆盖层内置线路列表")
            return
        }
        runCatching { h(ctx, line?.title.orEmpty()) }
            .onFailure { Logger.w(TAG, "switchLine: " + it.javaClass.simpleName) }
    }

    // ================================================================== 状态查询

    fun host(): ViewGroup? = hostRef?.get()

    fun current(): Line? = line

    /**
     * 灌入选集上下文（哪部剧、第几集、哪条线路）——上一集/下一集/自动连播靠它计算。
     */
    fun setEpisodeContext(keyword: String, episode: Int, ruleName: String, epId: Long = 0L) {
        runCatching { UnlockOverlay.setEpisodeContext(keyword, episode, ruleName, epId) }
            .onFailure { Logger.w(TAG, "episode ctx: " + it.javaClass.simpleName) }
    }

    /**
     * 让覆盖层贴住播放器画面矩形（覆盖层挂在 content 上时用）。
     *
     * 2026-11-07 用户两条硬要求：「不要全屏」「不能被官方控制栏透出来」。
     * 只能这样同时满足：**层级放最高（content），尺寸只占画面那块**。
     */
    fun bindToPlayer(player: View) {
        runCatching { UnlockOverlay.bindToPlayer(player) }
            .onFailure { Logger.w(TAG, "bindToPlayer: " + it.javaClass.simpleName) }
    }

    fun isActive(): Boolean = UnlockOverlay.isAttached()

    fun isActiveOn(view: View): Boolean = UnlockOverlay.ownsHost(view)

    fun rehost(hostPlayer: ViewGroup, ctx: Context) {
        UnlockOverlay.rehost(hostPlayer, ctx)
        hostRef = WeakReference(hostPlayer)
    }

    fun clearSelection() {
        UnlockOverlay.clearSelection()
        line = null
    }

    /** 宿主播放页 onPause：停掉我们自己的播放（否则系统会标成「后台播放音频」）。 */
    fun onHostPause() = UnlockOverlay.onHostPause()

    /** 宿主播放页 onResume：按暂停前的状态恢复。 */
    fun onHostResume() = UnlockOverlay.onHostResume()

    /** 菜单/日志用的一行摘要。 */
    fun summary(): String {
        val l = line ?: return if (isActive()) "覆盖层已挂，无线路" else "未启用"
        return (if (isActive()) "播放中" else "已停止") + "：" + l.title
    }

    // ================================================================== 回调挂载


    fun lineSwitcher(): ((Context, String) -> Unit)? = switchHandler


    internal fun onDanmaku(on: Boolean) {
        runCatching { danmakuHandler?.invoke(on) }
    }



    // ================================================================== 找容器

    /**
     * 在 View 子树里找宿主播放器容器（`panel/c`）。
     *
     * 三级判据，从准到宽：
     * 1. 类名**完全等于** `tv.danmaku.biliplayerimpl.panel.c`（dex 实证）；
     * 2. 类名里带 `biliplayerimpl` / `biliplayerv2.panel` 的 `FrameLayout`（宿主混淆名变了时的兜底）；
     * 3. 传进来的 View 自己就是 `ViewGroup`（Fragment 的 View 通常就是 `panel/c` 本身）。
     *
     * 全部 `runCatching`：View 树可能在遍历途中被宿主回收。
     */
    fun findPlayerContainer(rootView: View?): ViewGroup? {
        val top = rootView ?: return null
        return runCatching {
            val queue = ArrayDeque<View>()
            queue.addLast(top)
            var visited = 0
            var loose: ViewGroup? = null
            while (queue.isNotEmpty() && visited < MAX_NODES) {
                val v = queue.removeLast()
                visited++
                val name = runCatching { v.javaClass.name }.getOrDefault("")
                if (v is ViewGroup) {
                    if (name == PANEL_CLASS) return@runCatching v
                    if (loose == null && v is android.widget.FrameLayout &&
                        PANEL_HINTS.any { name.contains(it) }
                    ) {
                        loose = v
                    }
                    for (i in 0 until v.childCount) {
                        runCatching { queue.addLast(v.getChildAt(i)) }
                    }
                }
            }
            loose ?: (top as? ViewGroup)
        }.getOrNull()
    }

    /** 找不到容器时把看到的结构写进日志（最多 6 个类名，够定位判据哪里不对）。 */
    private fun describe(v: View?): String {
        val root = v ?: return "null"
        return runCatching {
            val sb = StringBuilder()
            sb.append(root.javaClass.name)
            if (root is ViewGroup) {
                sb.append("[").append(root.childCount).append("]")
                for (i in 0 until minOf(root.childCount, 6)) {
                    val c = runCatching { root.getChildAt(i) }.getOrNull() ?: continue
                    sb.append(" | ").append(c.javaClass.name)
                }
            }
            sb.toString()
        }.getOrDefault("?")
    }
}
