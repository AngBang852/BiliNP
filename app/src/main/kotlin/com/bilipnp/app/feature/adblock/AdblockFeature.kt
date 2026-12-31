package com.bilipnp.app.feature.adblock

import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.resolve.AnchorResolver
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoListFilter
import com.bilipnp.app.feature.roam.HiddenGateFeature
import com.bilipnp.app.feature.roam.HomeCardFilter
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 *
 * 锚点（7.4.0 逐个核验过，`docs/阶段记录-2026-10-13.md`）：site0-13 + 评论 site14-16
 * 全部在位（评论锚点 classes13 实测），仅以下路径缺失并如实登记 MISSED：
 * - `viewunite.v1.CM` / `viewunite.v1.RelatesFeedReply`（整包 0 描述符，架构评审 A5）
 * - `AdSegment$f`（来源 :440-448 自己注明 7.4.0 缺失，1.4.2 曾因此 abort 整条 installHooks）
 *
 * 行为红线：
 * 1. 过滤**永远新建列表**，绝不 in-place 修改宿主集合（验收 HIGH-5 前例：
 *    CfhPurge 原地删除导致 pager 错位、画面拉伸）。
 * 2. 只处理数据层；播放器内的广告位视图折叠走"bind 完成后 GONE + 压高度"，
 * 3. 谓词判定全部集中在 [AdFilter]（可单测），钩层只做反射接线。
 * 4. 每条判定失败按"非广告"处理（宁可漏放，不可误杀）。
 */
object AdblockFeature {



    // 2026-12-31 审核修复（P2-2）：各 site 实现整体搬到 AdblockSites.kt，这里只保留对外入口委托。
    fun install(xp: IHookBridge, cl: ClassLoader) = AdblockSites.install(xp, cl)
    fun installSplash(xp: IHookBridge, cl: ClassLoader) = AdblockSites.installSplash(xp, cl)

    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK)

    /**
     * 9.21 entryOnly 主进程单独安装「净化搜索结果」的 site11（CM 广告过滤）。
     * 不装整套 AdblockFeature，避免重复 site45/57 钩子。
     */
    fun installSearchResultClean(xp: IHookBridge, cl: ClassLoader) {
    }

    private fun isBrpcAd(item: Any, getItemCase: Method): Boolean = runCatching {
        val case = getItemCase.invoke(item)
        case is Enum<*> && AdFilter.isAdCaseName(case.name)
    }.getOrDefault(false)

    private fun isSearchAd(item: Any, getCase: Method): Boolean = runCatching {
        val case = getCase.invoke(item)
        case is Enum<*> && AdFilter.isCmName(case.name)
    }.getOrDefault(false)

}
