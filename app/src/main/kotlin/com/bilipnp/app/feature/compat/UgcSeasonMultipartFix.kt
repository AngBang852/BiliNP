package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 批次2 site5「UGC 合集多 P 路由修复」（上游 bili-part-fix installDataSourceFix 语义移植）。
 *
 * 现象：合集（ugc_season）多 P 视频点分 P 时路由到合集数据源导致加载失败。
 * 修复：钩数据源路由方法 `w1(BiliVideoDetail, Bundle)`（7.4.0=7040300），
 * before 中把 `detail.ugcSeason` 暂存并置 null（路由改走普通分 P 数据源），
 * after 还原原值——宿主侧其余逻辑完全无感。
 *
 * 锚点（7.4.0 dump 全量实测 2026-10-14）：
 * - `tv.danmaku.bili.videopage.player.datasource.b`（classes10，dex10_dump:121919）
 *   `w1` 签名 `(Ltv/danmaku/bili/videopage/data/view/model/BiliVideoDetail;Landroid/os/Bundle;)V`；
 * - `BiliVideoDetail`（dex10_dump:113175）字段 `mPageList:Ljava/util/List;`、
 *   `ugcSeason:Ltv/danmaku/bili/videopage/data/view/model/BiliVideoDetail$UgcSeason;`。
 */
internal object UgcSeasonMultipartFix {

    private const val F = HookRegistry.FEATURE_COMPAT
    private const val SITE = 5

    internal const val DATA_SOURCE_CLASS = "tv.danmaku.bili.videopage.player.datasource.b"
    internal const val DETAIL_CLASS = "tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail"
    internal const val ROUTER_METHOD = "w1" // 7.4.0(7040300)；7.42.0 为 A1（上游 HostVersion）
    internal const val FIELD_SEASON = "ugcSeason"
    internal const val FIELD_PAGES = "mPageList"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$DATA_SOURCE_CLASS#$ROUTER_METHOD"
        if (!Prefs.bool(Prefs.K_COMPAT_UGC_SEASON_MULTIPART)) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false,
                reason = "disabled by user (compat.ugc_season_multipart=false)")
            return
        }
        val dataSource = runCatching { Class.forName(DATA_SOURCE_CLASS, false, cl) }.getOrNull()
        if (dataSource == null) {
            HookRegistry.register(F, SITE, sig, resolved = false, armed = false,
                reason = "datasource router class not found in host")
            return
        }
        val router = CompatReflect.findMethod(dataSource, ROUTER_METHOD, 2)
        if (router == null) {
            HookRegistry.register(F, SITE, sig, resolved = false, armed = false,
                reason = "method $ROUTER_METHOD(BiliVideoDetail,Bundle) not found")
            return
        }
        var armed = false
        runCatching {
            val id = HookRegistry.makeId(F, SITE, sig)
            xp.hook(router).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val detail = chain.args.getOrNull(0)
                    var stashed: Any? = null
                    if (detail != null && isMultipartSeason(detail)) {
                        stashed = CompatReflect.getField(detail, FIELD_SEASON)
                        if (stashed != null) {
                            CompatReflect.setField(detail, FIELD_SEASON, null)
                        } else {
                            stashed = null
                        }
                    }
                    try {
                        chain.proceed()
                    } finally {
                        if (stashed != null) {
                            runCatching { CompatReflect.setField(detail, FIELD_SEASON, stashed) }
                        }
                    }
                }
            armed = true
        }
        HookRegistry.register(
            F, SITE, sig, resolved = true, armed = armed,
            reason = if (armed) "$ROUTER_METHOD hooked; season hidden on route, restored after"
            else "hook failed (see log)",
        )
        Logger.i("compat", "ugc-season multipart fix armed=$armed")
    }

    // ---- 纯逻辑（JVM 单测守护） -------------------------------------------------------

    /** 多 P 合集形态：ugcSeason 非空 且 mPageList 为 List 且 size>1。 */
    internal fun isMultipartSeason(detail: Any): Boolean {
        val season = CompatReflect.getField(detail, FIELD_SEASON) ?: return false
        val pages = CompatReflect.getField(detail, FIELD_PAGES) as? List<*> ?: return false
        return season != null && pages.size > 1
    }
}
