package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 直播间底部右侧「动态按钮面板」净化（2026-12-02）。
 *
 * 9.21 的直播间输入框右侧不是固定按钮，而是一个 **RecyclerView 面板**
 * `LiveOuterPanelViewV2`（真机 view 树：`live_outer_panel` → `rv_outer_panel`），
 * item 由服务端 `SettingInteractionData` 下发，每个房间不一样：
 *
 * - 王者荣耀等游戏房间 → 「帮」/「帮我玩」；
 * - 带货房间 → 购物车/商品；
 * - 互动玩法房间 → 互动指令。
 *
 * 因为 item 没有稳定 id（图标是 Fresco 图片、文案来自服务端），按 id 隐藏抓不住，
 * 所以在数据层过滤：`LiveOuterPanelViewV2#d(List<c951>)` 是面板设置 item 的唯一入口，
 * 按 item 的 `title` 关键词 + 用户勾选过滤。
 *
 * `c951.a` = `SettingInteractionData`（bizId / title / note / jumpUrl / typeId ...），
 * 反编译见 `_scratch/jadx-livepanel/`。
 */
internal object LiveOuterPanel921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 214
    private const val SIG = "roam.live_outer_panel(9.21 item filter)"
    private const val VIEW =
        "com.bilibili.bililive.room.ui.roomv3.settinginteractionpanel.widget.LiveOuterPanelViewV2"

    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 帮玩：服务端文案可能是「帮我玩」「帮玩」「帮打」。 */
    private val HELP_PLAY_KEYS = listOf("帮我玩", "帮玩", "帮打")
    /** 互动指令：部分房间的互动玩法入口。 */
    private val INTERACT_KEYS = listOf("互动指令", "互动")
    /** 购物车/带货：`直播带货`（带货房间）、`游戏服务`（游戏道具商城，图标就是购物车）。 */
    private val SHOPPING_KEYS = listOf("购物", "带货", "商品", "小黄车", "游戏服务")
    /** 连麦：服务端文案可能是「连麦」「连线」。 */
    private val LINK_MIC_KEYS = listOf("连麦", "连线")

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(VIEW, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$VIEW not found")
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == "d" && it.parameterCount == 1 &&
                it.parameterTypes[0] == java.util.List::class.java
        }
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "LiveOuterPanelViewV2#d(List) not found")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val list = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                    if (!Prefs.bool(Prefs.K_MASTER)) return@intercept chain.proceed()
                    val kept = ArrayList<Any?>(list.size)
                    var dropped = 0
                    for (item in list) {
                        val title = titleOf(item)
                        if (title != null && seen.add(title)) {
                            Logger.i("roam", "live_outer_panel item title=$title biz=${bizOf(item)} type=${typeOf(item)}")
                        }
                        if (shouldDrop(title)) dropped++ else kept.add(item)
                    }
                    if (dropped > 0) {
                        Logger.i("roam", "live_outer_panel filtered=$dropped kept=${kept.size}")
                        chain.proceed(arrayOf(kept))
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse {
            Logger.d("roam", "live_outer_panel arm failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "outer panel items filtered by title keyword; toggles checked at intercept"
            else "hook() rejected",
        )
        Logger.i("roam", "live_outer_panel921 armed=$armed")
    }

    private fun shouldDrop(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_HELP_PLAY, false) &&
            HELP_PLAY_KEYS.any { title.contains(it) }
        ) return true
        if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_INTERACT, false) &&
            INTERACT_KEYS.any { title.contains(it) }
        ) return true
        if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_SHOPPING, false) &&
            SHOPPING_KEYS.any { title.contains(it) }
        ) return true
        if (Prefs.bool(Prefs.K_ROAM_LIVE_HIDE_LINK_MIC, false) &&
            LINK_MIC_KEYS.any { title.contains(it) }
        ) return true
        return false
    }

    private fun dataOf(item: Any?): Any? = runCatching {
        val data = item!!.javaClass.getField("a").get(item)
        data
    }.getOrNull()

    private fun titleOf(item: Any?): String? = runCatching {
        val data = dataOf(item) ?: return@runCatching null
        data.javaClass.getField("title").get(data) as? String
    }.getOrNull()

    private fun bizOf(item: Any?): Int = runCatching {
        val data = dataOf(item) ?: return@runCatching -1
        data.javaClass.getField("bizId").get(data) as? Int ?: -1
    }.getOrDefault(-1)

    private fun typeOf(item: Any?): Int = runCatching {
        val data = dataOf(item) ?: return@runCatching -1
        data.javaClass.getField("typeId").get(data) as? Int ?: -1
    }.getOrDefault(-1)
}
