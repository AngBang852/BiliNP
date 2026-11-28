package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.JsonHookFeature
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「我的页样式」的**渲染点强制**（site137）。
 *
 * ## 为什么还要这一处（2026-10-20 真机：重启生效一瞬间又变回去）
 *
 * 原来的做法是在 fastjson 解析出口改 `AccountMine.sectionListV2[].style`：
 * 日志能证明写入成功（`mine_style patched=4 sections=4`），真机也确实**短暂生效**，
 * 但页面随后又被一次刷新覆盖回宿主原样 —— 说明"数据可能来自多处"，改解析出口只能赢第一帧。
 *
 * 所以把强制点挪到**页面真正拿数据渲染的那一刻**：钩「我的」页 Holder 的绑定入口
 * `tv.danmaku.bili.ui.main2.mine.holder.t#k2(MenuGroup)`，在 `chain.proceed()` **之前**把
 * 该 `MenuGroup.style` 写成用户选定的值。这样不管这份数据是解析出来的、还是从缓存/网络另一条路来的，
 * 渲染时看到的都是我们的值（下面的 `o2` 正是用它决定 `GridLayoutManager` 列数与 `Item.type`）。
 *
 * 取值口径同 [JsonHookFeature.drawerStyleValue]：按钮 = 1（四列）、列表 = 2（单列）、默认 = 不改。
 */
internal object MineStyleFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 137
    internal const val SIG = "roam.drawer_style(holder bind)"

    /** Holder 绑定入口（`t.smali:1320`，public，参数是 MenuGroup）。 */
    internal const val HOLDER_CLASS = "tv.danmaku.bili.ui.main2.mine.holder.t"
    internal const val HOLDER_BIND = "k2"

    private val forced = AtomicBoolean(false)
    private val moduleForced = AtomicBoolean(false)

    /** install 级幂等守卫（2026-10-22：Module.kt 会早装一次、registerFeatures 再装一次）。 */
    private val installedGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!installedGuard.compareAndSet(false, true)) return
        val cls = runCatching { Class.forName(HOLDER_CLASS, false, cl) }.getOrNull()
        val m = cls?.declaredMethods?.firstOrNull {
            it.name == HOLDER_BIND && it.parameterCount == 1 &&
                it.parameterTypes[0].name.endsWith("MenuGroup")
        }
        if (m == null) {
            HookRegistry.register(
                F, SITE, SIG, resolved = false, armed = false,
                reason = "$HOLDER_CLASS#$HOLDER_BIND(MenuGroup) not found",
            )
            return
        }
        m.isAccessible = true
        val armed = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val menuGroup = chain.getArg(0)
                    val value = JsonHookFeature.drawerStyleValue(Prefs.string(Prefs.K_ROAM_DRAWER_STYLE))
                    if (menuGroup != null && value != null) {
                        val title = runCatching {
                            menuGroup.javaClass.getField("title").get(menuGroup) as? String
                        }.getOrNull()
                        runCatching {
                            menuGroup.javaClass.getField("style").set(menuGroup, value)
                            if (forced.compareAndSet(false, true)) {
                                Logger.i("roam", "mine_style forced at bind: style=$value")
                            }
                        }
                        // ★ 2026-10-21 真机取证：`style` 只给列数，视图类型由 `moduleType` 决定。
                        //   按钮档要让「更多服务」用真宫格布局（图标在上/文字在下/无箭头），
                        //   必须把它的 moduleType 换成「我的服务」那个值（实测 4，由解析出口量好后放这）。
                        val gridType = JsonHookFeature.gridModuleType
                        if (value == JsonHookFeature.STYLE_VALUE_BUTTON &&
                            title == JsonHookFeature.MINE_GRID_SECTION_TITLE && gridType != 0
                        ) {
                            runCatching {
                                menuGroup.javaClass.getField("moduleType").set(menuGroup, gridType)
                                if (moduleForced.compareAndSet(false, true)) {
                                    Logger.i("roam", "mine_style moduleType=$gridType forced at bind for [$title]")
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "force MenuGroup.style at 我的页 holder bind" else "hook() rejected by framework",
        )
        Logger.i("roam", "mine_style bind armed=$armed site=$SITE")
        MineV2Compat.install(xp, cl)
    }
}
