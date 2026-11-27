package com.bilipnp.app.feature.roam

/**
 * 哔哩漫游 lite 的开关注册表 —— 纯逻辑，无 Android 依赖。
 *
 * 范围（用户定案 D4：漫游留在 v1；D1/D2：以 BiliRoamingX 功能集为基准、
 * 独立重写、保持 MIT）。本注册表只收录**数据层/体验层**功能，
 * 每一项对应一个未来要装的行为钩（BiliRoamingX 基准文件见括号）：
 *
 * - [COMMENT_COPY] 去除长按复制（上游 `comment_copy`，防误触）
 * - [COMMENT_COPY_ENHANCE] 长按自由复制（上游 `comment_copy_enhance`，依赖 [COMMENT_COPY]）
 * - [COPY_COMMENT] 评论自由复制（上游 `copy_comment`）
 * - [PLAYBACK_SPEED] 倍速记忆（RememberPlaybackSpeedPatch / OverridePlaybackSpeedPatch）
 * - [SUBTITLE_SAVE] 字幕导入/保存（SubtitleImportSavePatch）
 * - [HOME_FILTER] 首页推荐关键词过滤（FilterHomeRcmdByKeyword）
 * - [LIVE_FLOAT] 直播间自动浮窗抑制（ForbidLiveRoomAutoFloatPatch）
 * - [LIVE_QOE] 直播间 QoE 弹窗抑制（"block live room qoe popup"）
 *
 * ★ 法律红线（技术方案 §5.4.4 / 风险 R11，永不实现，也**永不出现键**）：
 *   播放鉴权改写 / 受限付费番剧改写 / 隐蔽代理 / CDN 回源改写。
 *   [RoamSettingsTest] 里有回归测试守护这条红线。
 */
enum class RoamToggle(
    val key: String,
    val label: String,
    val default: Boolean,
) {
    COMMENT_COPY("roam.comment_copy", "去除长按复制（防误触）", false),
    COMMENT_COPY_ENHANCE("roam.comment_copy_enhance", "长按自由复制", false),
    COPY_COMMENT("roam.copy_comment", "评论自由复制", false),
    PLAYBACK_SPEED("roam.playback_speed", "倍速记忆", false),
    SUBTITLE_SAVE("roam.subtitle_save", "字幕导入与保存", false),
    HOME_FILTER("roam.home_filter", "首页推荐关键词过滤", false),
    LIVE_FLOAT("roam.live_float", "抑制直播间自动浮窗", false),
    LIVE_QOE("roam.live_qoe", "抑制直播间 QoE 弹窗", false),
    ;

    companion object {
        private val byKey = entries.associateBy { it.key }

        fun fromKey(key: String?): RoamToggle? = key?.let { byKey[it] }
    }
}

object RoamSettings {

    val REGISTRY: List<RoamToggle> = RoamToggle.entries.toList()

    /**
     * 单个开关的生效值：总开关 × feature 开关 × 用户覆盖（缺省回落默认值）。
     * 三层任一为关即关 —— 避免"总开关关了子开关还在生效"。
     */
    fun effective(toggle: RoamToggle, master: Boolean, featureOn: Boolean, stored: Boolean?): Boolean =
        master && featureOn && (stored ?: toggle.default)

    /** 逐开关键解析存储值；键缺失/未知返回 null（调用方按默认处理并记诊断）。 */
    fun storedValue(key: String?, stored: Boolean?): Boolean? =
        if (key != null && RoamToggle.fromKey(key) != null) stored else null

    /** 诊断摘要（不落敏感内容，只有开关名与布尔）。 */
    fun summary(states: Map<RoamToggle, Boolean>): String =
        RoamToggle.entries.joinToString(",") { "${it.key}=${states[it]?.toString() ?: "?"}" }
}
