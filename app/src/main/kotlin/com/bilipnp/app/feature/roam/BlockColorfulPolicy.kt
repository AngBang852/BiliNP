package com.bilipnp.app.feature.roam

/**
 * 清单行 200「过滤渐变色弹幕」的纯逻辑（site 52）。
 *
 * ## 为什么原判 MISSED、现在又能做
 *
 * 上游走的是 `getColorfulSrcList`（把彩色弹幕的来源列表清空），该通路在 7.4.0
 * **确实已被删除**（全 dex `name LIKE '%ColorfulSrc%'` = 0 命中）—— 原结论"协议缺字段"
 * 到此为止是对的。
 *
 * 但 7.4.0 自带**官方开关**：`DanmuPlayerConfig;->getPlayerDanmakuBlockcolorful()Z`
 * （dexsql dataset-2 实测：接口声明在 file_id=9，实体实现在 file_id=12 = classes13.dex，
 * 2 opcodes 的 Kotlin val getter；`DanmuDefaultPlayerConfig` 与 `$Builder` 各有一份）。
 * 宿主自己就在调这条通路（`Ltv/danmaku/biliplayerv2/service/kvo/a;->c(String,Object)V`、
 * `->a(DanmuPlayerViewConfig,…,Z)V`、`Ltv/danmaku/biliplayerv2/router/PlayerBootstrapUtils;->p(Task)`，
 * 均 file_id=9），所以把 getter 恒置 true 就等于打开"过滤渐变色弹幕"，
 * **不需要**上游那套来源列表操作。
 *
 * ## 与上游的差异（如实写明）
 *
 * 上游是"把彩色弹幕来源列表清空"，本项是"打开官方的彩色弹幕屏蔽开关"：
 * 效果等价（彩色弹幕不再显示），机制不同，且**依赖宿主真的按这个布尔过滤**——
 * 这一点属真机验证范围，不在 JVM 单测里假装覆盖。
 */
object BlockColorfulPolicy {

    const val SITE = 52

    /** 播放器侧配置（实体实现在 classes13.dex）。 */
    const val HOST_CLASS = "com.bapis.bilibili.community.service.dm.v1.DanmuPlayerConfig"

    /** 兜底：默认配置（宿主在拿不到播放器配置时会读它）。 */
    const val HOST_CLASS_FALLBACK =
        "com.bapis.bilibili.community.service.dm.v1.DanmuDefaultPlayerConfig"

    const val METHOD_GET_BLOCK_COLORFUL = "getPlayerDanmakuBlockcolorful"

    const val SIG = "roam.block_colorful_dm(DanmuPlayerConfig.getPlayerDanmakuBlockcolorful)"
    const val SIG_FALLBACK =
        "roam.block_colorful_dm(DanmuDefaultPlayerConfig.getPlayerDanmakuBlockcolorful)"

    const val TITLE = "过滤渐变色弹幕"

    const val SUMMARY =
        "把宿主的 DanmuPlayerConfig.playerDanmakuBlockcolorful 恒置 true（7.4.0 的官方开关；" +
            "上游的彩色弹幕来源列表通路已被删除）"

    /** 恒置的值：true = 过滤彩色/渐变弹幕。 */
    const val DESIRED = true

    /** 设置页摘要用的一行话。 */
    fun describe(enabled: Boolean): String =
        if (enabled) {
            "已开启：$METHOD_GET_BLOCK_COLORFUL 恒返回 $DESIRED"
        } else {
            "已关闭：跟随宿主自己的彩色弹幕设置"
        }
}
