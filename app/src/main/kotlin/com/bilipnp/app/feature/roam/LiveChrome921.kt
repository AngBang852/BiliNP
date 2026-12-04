package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 直播间新版浮窗的**视图层**净化（2026-12-02 用户点名四项）：
 *
 * - 礼物星球：`cl_gift_star` / `rl_gift_star` / `lw_gift_star` / `ll_gift_star_task` 等；
 * - 星座王（右上角）：`ll_star_knight*` / `svga_star_knight`；
 * - 星耀赛动态卡片（右下角）：`glory_container`；
 * - 红包（左上角）：`red_packet*` / `cny_red_packet_*`。
 *
 * 在 `LiveRoomActivityV3` 前台时挂 pre-draw，按 `LivePurifyPolicy` 勾选把对应 view 置 GONE。
 * 与 `LiveJson921Feature`（数据层置 null）互补：数据层不生效的 Compose/独立视图由这里兜。
 */
internal object LiveChrome921 {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 212
    private const val SIG = "roam.live_purify_views(9.21)"
    private const val ACTIVITY = "com.bilibili.bililive.room.ui.roomv3.LiveRoomActivityV3"
    private const val PKG = "tv.danmaku.bili"

    private val GIFT_PLANET = listOf(
        "cl_gift_star", "rl_gift_star", "lw_gift_star", "ll_gift_star_task",
        "fl_gift_star_desc", "iv_gift_star_bg", "iv_gift_star_icon", "iv_gift_star_logo",
        "ic_gift_star_task", "ic_gift_star_cp_task",
    )
    private val CONSTELLATION = listOf(
        "ll_star_knight", "ll_star_knight_pendant_view", "ll_star_knight_default",
        "ll_star_knight_cp", "svga_star_knight",
    )
    private val STAR_GLORY = listOf("glory_container")
    private val RED_PACKET = listOf(
        "red_packet", "red_packet_container", "red_packet_layout", "cny_red_packet_mock_view",
        "iv_cny_red_packet_bubble", "iv_cny_red_packet_icon", "iv_cny_red_packet_txt",
        "tv_cny_red_packet_number", "tv_cny_red_packet_timer",
    )

    // 2026-12-02 用户新增：底部/侧边按钮
    // ⚠ 绝不能碰 `interaction_container` / `interaction_top_container` —— 那是弹幕/聊天区，
    //   上一版误加导致整个聊天被隐藏。
    private val INTERACT = listOf("ll_interaction", "rv_interaction", "iv_interaction_entry")
    private val POPULARITY = listOf(
        "rank_count_popularity_entrance", "rank_count_ll", "rank_sum_popularity_tv", "rank_sum_tv",
        // 2026-12-02 真机：底栏右侧的快捷送礼位（服务端可下发成「人气」票入口）
        "fr_speedy_send_gift",
    )
    private val GIFT = listOf(
        "live_send_gift", "gift_icon", "gift_icon_selected", "send_gift_layout",
        "ll_select_send_gift_user_panel_entrance",
        // 2026-12-02 真机：底栏输入框右侧的快捷送礼按钮（`iv_gift_icon` 是它的图标）
        "fr_speedy_send_gift",
    )
    /** 粉丝团：未关注时显示的是关注按钮，已关注才变成粉丝团 —— 两个都隐藏。 */
    private val FANS_CLUB = listOf(
        "live_bottom_fans_club_action", "live_bottom_fans_club_icon_container",
        "live_bottom_fans_club_icon", "live_bottom_fans_club_level", "live_bottom_fans_club_plus",
        "live_bottom_follow_action", "live_bottom_follow_slot", "live_bottom_follow_pill",
        "live_bottom_follow_plus", "live_bottom_follow_tick",
        "fans_layout", "fans_ll", "fans_medal_bar", "fans_medal_component",
    )
    private val SHOPPING = listOf(
        "container_shop", "iv_shopping_activity_tag", "iv_shopping_activity_before_tag",
        "tv_goto_shop_content", "container_goods_info", "container_hot_sale",
    )
    /** 商品卡片（净化直播间浮窗 · 商品卡片）。 */
    private val GOODS_CARD = listOf(
        "container_goods_info", "list_goods_card_view", "lrgc_goods_card_view",
        "product_info_container", "product_info_content", "shopping_container",
        "shopping_cart_container", "shopping_cart_layout", "shopping_cart_icon",
        "shopping_cart_text", "shopping_cart_title", "shopping_card_bottom_view",
    )
    // 2026-12-02 修正：`more_entrance_layout` 是**底部输入框左侧的「更多」按钮**
    // （真机 view 树：bottom_controllers_group 内，input_layout 左边），隐藏它会把
    // 输入框左边的按钮一起干掉 —— 用户反馈的「输入框左边按钮没了」就是它。
    // 顶部「更多直播」是 Lynx 卡片里的 `rh8`，contentDescription =
    // `second-line-more-live-entry`（真机 2026-12-02 22:29 实证），按 desc 匹配。
    private val MORE = listOf("live_more", "live_more_icon", "more_entrance_layout_h", "more_entrance_h")
    private val MORE_DESC = listOf("more-live-entry")
    /** 小花花按钮（直播间「送小花花」快捷入口）。 */
    // 2026-12-02 实证：9.21 资源表里唯一的 flower id 是 `iv_opt_inline_live_flower`。
    private val FLOWER = listOf(
        "iv_opt_inline_live_flower",
        "iv_flower", "flower_icon", "flower_layout", "send_flower_layout",
        "live_send_flower", "btn_send_flower", "cl_flower",
    )
    /** 「帮我玩」：游戏直播间的互动玩法入口（一起玩/帮玩），id 候选 + 文案兜底。 */
    private val HELP_PLAY = listOf(
        "root_play_together", "live_play_together_motion_layout", "banner_play_together",
    )
    private val HELP_PLAY_TEXT = listOf("帮我玩", "一起玩")
    /**
     * 连麦（2026-12-02 用户新增）：连麦入口 / 连麦状态栏 / 连麦座位。
     *
     * 9.21 的连麦 UI 全部在 `blink` / `multi_link` 命名空间下（资源表实证）：
     * `fr_multi_link_bottom_status_bar`、`layout_panel_bottom_multi_link_bar`、
     * `blink_multi_link_*`、`live_multi_link_seat_view`（布局）。
     * 连麦入口本身没有稳定 id 时，`LiveOuterPanel921Feature` 按 title「连麦/连线」兜底。
     */
    private val LINK_MIC = listOf(
        "fr_multi_link_bottom_status_bar", "layout_panel_bottom_multi_link_bar",
        "blink_multi_link_anchor_avatar", "blink_multi_link_optimal_display_area",
        "blink_multi_link_optimal_display_area_vs", "blink_multi_link_seat_mask",
        "blink_multi_link_seat_mask_avatar", "blink_iv_multi_link_voice_state",
        "blink_iv_multi_link_follow",
    )

    /**
     * 排行榜（2026-12-02 用户新增）：顶部第二行的「热门榜 / 人气第 N」。
     *
     * 真机实证：这一行是 `ll_lynx_top_left_second_line` → LynxView（榜单标签由 Lynx 自绘，
     * 原生树里只有「更多直播」的 `rh8`）。所以隐藏整行容器；原生备用入口
     * `hot_rank_view` / `pop_rank_view` / `function_rank_entrance_view` 一并隐藏。
     */
    private val RANK = listOf(
        "ll_lynx_top_left_second_line",
        "hot_rank_view", "pop_rank_view", "function_rank_entrance_view",
        "fl_rank", "rank_count_ll", "rank_count_popularity_entrance",
    )

    internal fun install(xp: XposedInterface, cl: ClassLoader, ctx: Context) {
        val app = ctx.applicationContext as? Application
        if (app == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "no application context")
            return
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var decor: View? = null
            private var tree: ViewTreeObserver? = null
            private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            private val draw = ViewTreeObserver.OnPreDrawListener { render(); true }

            /**
             * `getIdentifier` 的结果缓存（name → id）。
             *
             * ★ 2026-12-04：`render()` 挂在 `OnPreDrawListener` 上**每帧**跑，一次要查
             * 60+ 个资源名。`getIdentifier` 是字符串查表（内部无缓存），每帧几十次纯属白烧，
             * 直播间滚动时直接掉帧。资源 id 在同一个 APK 里是常量，首次解析后缓存即可
             * （0 = 不存在，也缓存，免得每帧重复查一个永远不存在的名字）。
             */
            private val idCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

            private fun idOf(root: View, name: String): Int {
                idCache[name]?.let { return it }
                val id = runCatching { root.resources.getIdentifier(name, "id", PKG) }.getOrDefault(0)
                idCache[name] = id
                return id
            }

            /**
             * 两次 `render()` 的最小间隔。
             *
             * ★ 2026-12-04：原来没有任何节流 —— 每帧一次全树 BFS × 十余次。
             * 隐藏是「持续压住」而不是一次性动作（Lynx 会重建视图），所以 300ms 一次足够：
             * 重建后最多 300ms 补上，人眼不可见；而同文件里的 `hideByDesc`/`hideByText`/
             * `hideByClass` 早就各自有 1s 节流，只有主路径漏了。
             */
            private var lastRenderAt = 0L
            private val RENDER_INTERVAL_MS = 300L

            private fun render() {
                val root = decor ?: return
                if (!Prefs.bool(Prefs.K_MASTER)) return
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastRenderAt < RENDER_INTERVAL_MS) return
                lastRenderAt = now
                val picked = LivePurifyPolicy.current()
                if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_GIFT_PLANET)) {
                    hide(root, GIFT_PLANET)
                    hideByClass(root, "GiftStar", "GiftPlanet", "giftstar")
                }
                if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_ACTIVITY_CARD)) {
                    hide(root, CONSTELLATION)
                    hide(root, STAR_GLORY)
                    // 只碰右上角 Lynx 小卡片；`live_operation_banner_container` 是整块运营容器
                    // （覆盖弹幕/聊天区），隐藏它会把弹幕一起干掉 —— 明确排除。
                    hide(root, listOf("top_operation_right_lynx_container"))
                }
                if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_RED_PACKET)) {
                    hide(root, RED_PACKET)
                }
                if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_GOODS_CARD)) {
                    hide(root, GOODS_CARD)
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_INTERACT, false)) hide(root, INTERACT)
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_POPULARITY, false)) {
                    hide(root, POPULARITY)
                    // 横屏播放器的人气票/高能榜入口是另一套实例，按类名兜底。
                    hideByClass(root, "LiveRoomPopularityEntranceWidget", "LiveHighEnergyEntranceRankWidget")
                    // 横屏底栏的快捷送礼/人气票位（`ll_bottom_area` 第 9 个子，无 id，服务端下发图标）。
                    hideChild(root, "ll_bottom_area", 9)
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_GIFT, false)) {
                    hide(root, GIFT)
                    hideByClass(root, "SendGift", "SpeedySendGift")
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_FANS_CLUB, false)) {
                    hide(root, FANS_CLUB)
                    hideByClass(root, "LiveBottomFollowButtonView")
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_SHOPPING, false)) hide(root, SHOPPING)
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_MORE, false)) {
                    hide(root, MORE)
                    hideByDesc(root, MORE_DESC)
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_HELP_PLAY, false)) {
                    hide(root, HELP_PLAY)
                    hideByText(root, HELP_PLAY_TEXT)
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_LINK_MIC, false)) {
                    hide(root, LINK_MIC)
                    hideByClass(root, "MultiLink", "Blink")
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_RANK, false)) {
                    hide(root, RANK)
                    // 2026-12-03 02:23：横屏排行榜是 `ll_left_area` 的第一个子（LynxView，
                    // 榜单标签由 Lynx 自绘、无 id）。按结构隐藏该子，不碰 `fl_rank_lynx`（那是主播信息条）。
                    hideChild(root, "ll_left_area", 0)
                }
                if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_FLOWER, false)) {
                    hide(root, FLOWER)
                    hideByClass(root, "Flower")
                }
            }

            private var lastDescScan = 0L
            private var lastTextScan = 0L
            private var lastClassScan = 0L

            /**
             * 按 contentDescription 关键词隐藏（Lynx 卡片的稳定语义标识）。
             *
             * 9.21 顶部「更多直播」是 Lynx 渲染的 `rh8`（无 id），desc =
             * `second-line-more-live-entry`；Lynx 内部控件类名每次发版都可能变，desc 才是稳定锚点。
             * 1 秒节流，避免每帧全树遍历。
             */
            private fun hideByDesc(root: View, keywords: List<String>) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastDescScan < 1000) return
                lastDescScan = now
                val queue = ArrayDeque<View>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val view = queue.removeFirst()
                    val desc = view.contentDescription?.toString().orEmpty()
                    if (desc.isNotEmpty() && keywords.any { desc.contains(it, true) }) {
                        if (view.visibility != View.GONE) {
                            view.visibility = View.GONE
                            if (seen.add("desc:$desc")) Logger.i("roam", "live chrome: hid desc=$desc")
                        }
                        continue
                    }
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
                    }
                }
            }

            /** 按 TextView 文案关键词隐藏（原生按钮兜底；Lynx canvas 内容拿不到 text）。 */
            private fun hideByText(root: View, keywords: List<String>) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastTextScan < 1000) return
                lastTextScan = now
                // 弹幕列表里的文本是用户内容，不能按关键词隐藏（「一起玩」这种词会误伤）。
                val danmakuId = idOf(root, "recycler_v2")
                val queue = ArrayDeque<View>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val view = queue.removeFirst()
                    if (danmakuId != 0 && view.id == danmakuId) continue
                    val text = (view as? android.widget.TextView)?.text?.toString().orEmpty()
                    if (text.isNotEmpty() && keywords.any { text.contains(it) }) {
                        if (view.visibility != View.GONE) {
                            view.visibility = View.GONE
                            if (seen.add("text:$text")) Logger.i("roam", "live chrome: hid text=$text")
                        }
                        continue
                    }
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
                    }
                }
            }

            /** 按 view 类名关键字隐藏（Compose/Lynx 自定义控件没有稳定 id 时兜底）。1 秒节流。 */
            private fun hideByClass(root: View, vararg keywords: String) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastClassScan < 1000) return
                lastClassScan = now
                val queue = ArrayDeque<View>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val view = queue.removeFirst()
                    val name = view.javaClass.simpleName
                    if (keywords.any { name.contains(it, true) }) {
                        if (view.visibility != View.GONE) view.visibility = View.GONE
                        continue
                    }
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
                    }
                }
            }

            /**
             * 按 id 隐藏**所有匹配实例**。
             *
             * 2026-12-03 全屏修复：竖屏和横屏是两套 view 实例（同一个 id 在树里出现多次，
             * 例如 `send_gift_layout` / `live_bottom_follow_*`），原来的 `findViewById` 只拿第一个，
             * 横屏那套永远藏不掉。改成一次遍历、按 id 集合匹配。
             */
            private fun hide(root: View, names: List<String>) {
                val ids = HashSet<Int>(names.size)
                for (name in names) {
                    val id = idOf(root, name)
                    if (id == 0) {
                        if (seen.add("noid:$name")) Logger.i("roam", "live chrome: id missing $name")
                    } else {
                        ids.add(id)
                    }
                }
                if (ids.isEmpty()) return
                val queue = ArrayDeque<View>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val view = queue.removeFirst()
                    if (view.id in ids) {
                        if (view.visibility != View.GONE) {
                            view.visibility = View.GONE
                            val name = runCatching {
                                view.resources.getResourceEntryName(view.id)
                            }.getOrNull()
                            if (name != null && seen.add("hid:$name")) {
                                Logger.i("roam", "live chrome: hid $name")
                            }
                        }
                    }
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
                    }
                }
            }

            /** 隐藏某个 id 容器的第 index 个子（Lynx 自绘内容没有 id 时按结构隐藏）。 */
            private fun hideChild(root: View, parentIdName: String, index: Int) {
                val id = idOf(root, parentIdName)
                if (id == 0) {
                    if (seen.add("noid:$parentIdName")) Logger.i("roam", "live chrome: id missing $parentIdName")
                    return
                }
                val queue = ArrayDeque<View>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val view = queue.removeFirst()
                    if (view.id == id && view is android.view.ViewGroup && view.childCount > index) {
                        val child = view.getChildAt(index)
                        if (child.visibility != View.GONE) {
                            child.visibility = View.GONE
                            if (seen.add("child:$parentIdName#$index")) {
                                Logger.i("roam", "live chrome: hid $parentIdName#$index")
                            }
                        }
                    }
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
                    }
                }
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity.javaClass.name != ACTIVITY) return
                decor = activity.window.decorView
                tree = decor?.viewTreeObserver?.also { it.addOnPreDrawListener(draw) }
                render()
            }

            override fun onActivityPaused(activity: Activity) {
                if (decor !== activity.window.peekDecorView()) return
                tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw)
                tree = null
                decor = null
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        HookRegistry.register(F, SITE, SIG, true, true, "live purify views hidden by id")
        Logger.i("roam", "live_chrome921 installed")
    }
}
