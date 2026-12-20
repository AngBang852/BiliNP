package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 动态页「最常访问」UP 主更新红点净化。
 *
 * ## 数据来源
 *
 * 关注页顶部的「最常访问」列表来自 `DynAllReply.upList` / `DynAllPersonalReply.upList`，
 * 每个元素是 `com.bapis.bilibili.app.dynamic.v2.UpListItem`：
 *
 * | 字段 | 含义 |
 * | --- | --- |
 * | `hasUpdate` | UP 主有新动态（头像右下红点的开关） |
 * | `updateIcon` / `updateIconType` | 更新角标图标 |
 * | `textBadge` | 文字角标（如「3」） |
 *
 * ## 为什么在读取侧做
 *
 * proto 消息是不可变的，列表还会被 ViewModel 缓存、下拉刷新复用；在回包处重建
 * `UpListItem` 需要 `toBuilder()` 全量复制 170 个方法对应的字段，成本高且容易踩到
 * `clear/addAll` 名字差异。这几个 getter 是 UI 唯一的取值入口，**按开关返回空值**
 * 既不影响未读数/进房逻辑，也不改宿主对象，切换开关立即生效（无需重启）。
 *
 * 只在 `getHasUpdate` 为真时才动手；开关关闭时直接放行原值。
 */
internal object DynFrequentRedDotFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 221
    private const val SIG = "roam.dyn.hide_frequent_reddot(UpListItem)"
    private const val UP_ITEM = "com.bapis.bilibili.app.dynamic.v2.UpListItem"

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_DYN_HIDE_FREQUENT_REDDOT)

    internal fun install(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(UP_ITEM, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$UP_ITEM not found")
            return
        }
        var hooked = false
        var failure: Throwable? = null
        // hasUpdate：红点开关
        runCatching {
            val m = cls.getDeclaredMethod("getHasUpdate")
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG#hasUpdate"))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (enabled() && original != false) false else original
                }
            hooked = true
        }.onFailure {
            failure = it
            Logger.w("roam", "freq_reddot hasUpdate hook failed: ${it.javaClass.simpleName}")
        }

        // ⚠️ 只动 `hasUpdate`。`getUpdateIcon()` / `getTextBadge()` 返回的是 protobuf 默认实例
        //   （永不返回 null），宿主侧直接 `.xxx()` 链式取值；我们返回 null 会让关注页在
        //   渲染「最常访问」时 NPE，整页加载失败（2026-12-20 真机实测）。
        //   如果宿主独立用 updateIcon/textBadge 渲染角标，只清 hasUpdate 可能仍会残留角标，
        //   需要真机确认。

        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = hooked,
            reason = if (hooked) "frequent-visit update badge stripped at read time (1 getter)"
            else "getHasUpdate hook() failed: ${failure?.javaClass?.simpleName ?: "unknown"}",
        )
        Logger.i("roam", "freq_reddot armed=$hooked")
    }
}
