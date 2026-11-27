package com.bilipnp.app.feature.roam

/**
 * ⚠️10「视频默认播放速度」的**应用半边**纯逻辑（site 7）。
 *
 * ### 上游到底干了什么（逐行取证）
 * `BiliRoamingX/patches/.../video/player/patch/DefaultPlaybackSpeedPatch.kt:31-54` 在
 * `PlayerOnPreparedFingerprint`（字符串 `"PlayerCoreServiceV2"` +
 * `"[ijk][callback]player onPrepared"`）命中方法的**第一条 `(F)V` INVOKE_VIRTUAL 之前**插：
 * `invoke-static {p1, v}, PlaybackSpeedPatch->defaultSpeed(IMediaPlayer,F)F`，即把 onPrepared
 * 时"要应用的倍速"改写成记住/默认的倍速。取值逻辑
 * （`integrations/.../PlaybackSpeedPatch.kt:64-79`）逐字为：
 * ```
 * val defaultSpeed = Settings.DefaultPlaybackSpeed()
 * return if (Settings.RememberPlaybackSpeed()) {
 *     val selectedSpeed = Settings.SelectedPlaybackSpeed()
 *     if (selectedSpeed == 0f && defaultSpeed != 0f) defaultSpeed
 *     else if (selectedSpeed != 0f) selectedSpeed
 *     else speed
 * } else if (defaultSpeed != 0f) defaultSpeed else speed
 * ```
 * 另有两条护栏：`defaultSpeed(player, speed)` 里 `player.videoSarNum <= 0` 时**不应用**
 * （只对视频生效，播客/纯音频不动），以及"同一 player 实例只应用一次"（上游用
 * `WeakReference<IMediaPlayer>` 缓存）。
 *
 * ### 7.4.0 的等价锚点（dexsql dataset-2 = apk740 全 18 dex 实证）
 * - `Ltv/danmaku/biliplayerimpl/core/r0;->u8(Ltv/danmaku/biliplayerimpl/core/r0;Ltv/danmaku/ijk/media/player/IMediaPlayer;)V`
 *   —— file_id=9（classes10.dex）、`access_flags=26`（private static final）、45 opcodes，
 *   **全 dex 里唯一带 `"[ijk][callback]player onPrepared"` 的方法**；其 callee 列表里同时有
 *   `Ltv/danmaku/biliplayerimpl/core/r0;->b(F)V`、`Ltv/danmaku/biliplayerv2/service/u$a;->a(...)F`
 *   （读当前倍速设定）、`Ltv/danmaku/ijk/media/player/IMediaPlayer` 相关调用。
 * - `Ltv/danmaku/biliplayerimpl/core/r0;->b(F)V` —— 同 dex、`access_flags=1`（public）、41 opcodes，
 *   callee 含 `Ltv/danmaku/biliplayerimpl/j;->k()Ltv/danmaku/biliplayerv2/service/setting/c;` +
 *   `…/setting/c;->putFloat(String,F)V`（把倍速写回宿主设置）、`…/core/j0;-><init>(F)V`、
 *   `Ltv/danmaku/videoplayer/coreV2/d;->a(IMediaPlayAdapter$Ops;Object)Object`（真正下发）。
 *   ⇒ 它就是 7.4.0 的"更新倍速"入口，即上游那条 `(F)V` INVOKE_VIRTUAL 的落点。
 *
 * ### 本模块怎么等价实现（不代理网络、不改字节码）
 * 装两个运行期钩：[PlaybackSpeedFeature] 在 `u8`（onPrepared）**前后**置一次性标志，
 * 再在 `b(F)V` 上判断"本次调用是否由 onPrepared 发起"，是则把入参改写成
 * [resolve] 的结果。这样菜单里用户手动选 1x 不会被覆盖（上游插桩点只在 onPrepared 路径，
 * 这里用一次性标志把语义收敛到同一条路径）。
 *
 * ### 存储口径
 * - 记住的倍速：`roam.playback_speed.value`，**Float 的 raw-bits Long**（0L = 未记录），
 *   与「记忆」半边（`RoamFeature.resolvePlaybackSpeedAsync`）写入口径完全一致。
 * - 默认倍速：`roam.playback_speed_default`，**字符串**（`Prefs` 的值域只放行
 *   String/Set/Boolean/Int/Long，浮点必须存字符串；参照 `K_ROAM_COVER_RATIO`）。
 *   档位里的 `"0"` = 不覆盖（上游的 `0f` 哨兵值）。
 */
internal object PlaybackSpeedPolicy {

    const val SITE = 7

    /**
     * 播放器倍速实现类。
     *
     * ★ 9.20.0 适配（dexsql dataset-2 实测）：旧 `tv.danmaku.biliplayerimpl.core.r0`
     * 整类消失；继任者 `com.bilibili.player.tangram.basic.PlaySpeedManagerImpl`：
     * - `a()` → 当前倍速 float
     * - `b(F, Continuation)` → 设置倍速（suspend，参数 0 就是 float）
     * - `g()` → 倍速 Flow
     */
    const val PLAYER_CLASS = "com.bilibili.player.tangram.basic.PlaySpeedManagerImpl"

    /** onPrepared 回调（9.20 无同形方法，如实 MISSED，由 LongPress/默认倍速的 b(F) 路径兜底）。 */
    const val METHOD_ON_PREPARED = "u8"

    /** 更新倍速（上游那条 `(F)V` INVOKE_VIRTUAL 的落点）。 */
    const val METHOD_UPDATE_SPEED = "b"

    /** 纯音频判定（上游 `player.videoSarNum`）。 */
    const val METHOD_VIDEO_SAR_NUM = "getVideoSarNum"

    const val SIG_ON_PREPARED = "roam.playback_speed.apply(onPrepared)"
    const val SIG_UPDATE_SPEED = "roam.playback_speed.apply(updateSpeed)"

    const val TITLE = "视频默认播放速度"
    const val SUMMARY =
        "新开播时把倍速设成记住的值（没记住则用默认倍速）。应用点与上游一致：onPrepared 那一次。" +
            "同一 player 只应用一次；纯音频/播客不应用。"

    const val MIN_SPEED = 0.25f
    const val MAX_SPEED = 5.0f

    /** 哨兵：`"0"` = 不覆盖（上游 `0f`）。 */
    const val NONE = "0"

    /** 默认倍速档位（字符串，与 [Prefs] 存储口径一致）。 */
    val SPEED_VALUES: Array<String> =
        arrayOf("0", "0.5", "0.75", "1", "1.25", "1.5", "2", "2.5", "3")

    val SPEED_LABELS: Array<String> =
        arrayOf("不覆盖", "0.5x", "0.75x", "1x", "1.25x", "1.5x", "2x", "2.5x", "3x")

    /** `cycleRow` 的形参是 `Array<CharSequence>`（Kotlin 数组不变），故做一次显式转换。 */
    fun speedLabels(): Array<CharSequence> = Array<CharSequence>(SPEED_LABELS.size) { SPEED_LABELS[it] }

    /** 同上，给 `cycleRow` 用的值数组。 */
    fun speedValues(): Array<CharSequence> = Array<CharSequence>(SPEED_VALUES.size) { SPEED_VALUES[it] }

    /**
     * 解析默认倍速档位：`"0"`/空/垃圾 → `0f`（不覆盖），其余夹到
     * [MIN_SPEED]..[MAX_SPEED]。**刻意不用 `String.toFloat()`**：它接受 `"NaN"`/`"Infinity"`
     * 这类非有限值（`SubtitleStylePolicy.parseFloat` 的教训）。
     */
    fun parseSpeed(raw: String?): Float {
        val s = raw?.trim()?.replace(',', '.') ?: return 0f
        if (s.isEmpty()) return 0f
        val f = runCatching { s.toFloat() }.getOrNull() ?: return 0f
        if (f.isNaN() || f.isInfinite()) return 0f
        return if (f <= 0f) 0f else clampSpeed(f)
    }

    fun clampSpeed(speed: Float): Float = when {
        speed.isNaN() || speed.isInfinite() -> 0f
        speed < MIN_SPEED -> MIN_SPEED
        speed > MAX_SPEED -> MAX_SPEED
        else -> speed
    }

    /** 记住的倍速 → 存储值（raw bits）。`<= 0f`/非有限 → `0L`（未记录）。 */
    fun encodeRemembered(speed: Float): Long =
        if (speed <= 0f || speed.isNaN() || speed.isInfinite()) 0L
        else java.lang.Float.floatToRawIntBits(speed).toLong()

    /** 存储值 → 倍速。`0L`/垃圾位型 → `0f`（未记录）。 */
    fun decodeRemembered(raw: Long): Float {
        if (raw == 0L) return 0f
        val f = java.lang.Float.intBitsToFloat(raw.toInt())
        return if (f <= 0f || f.isNaN() || f.isInfinite()) 0f else clampSpeed(f)
    }

    /**
     * 上游 `defaultSpeed(speed)` 的等价（不含"同一 player 只应用一次"那条护栏，
     * 那条由 [PlaybackSpeedFeature] 的一次性标志承担）：
     * 记住的优先（`> 0`），其次默认档位（`> 0`），都没有 → `null`（保持宿主原值）。
     */
    fun resolve(rememberEnabled: Boolean, rememberedRaw: Long, defaultRaw: String?): Float? {
        if (rememberEnabled) {
            val remembered = decodeRemembered(rememberedRaw)
            if (remembered > 0f) return remembered
        }
        val fallback = parseSpeed(defaultRaw)
        return if (fallback > 0f) fallback else null
    }

    /**
     * 两个引用是不是同一个对象（上游 `PlaybackSpeedPatch.playerCache` 的实例去重语义）。
     *
     * 两侧任一为 null 一律判"不是同一个" —— 读不到实例时宁可多应用一次，
     * 也不要把用户的设置吞掉。
     */
    fun sameInstance(a: Any?, b: Any?): Boolean = a != null && b != null && a === b

    /** 是否值得改写入参：有目标、目标有效、且与宿主原值实质不同（1e-3 容差）。 */
    fun shouldApply(original: Float, target: Float?): Boolean {
        if (target == null || target <= 0f || target.isNaN() || target.isInfinite()) return false
        if (original.isNaN() || original.isInfinite()) return true
        return kotlin.math.abs(original - target) > 0.001f
    }

    /** 纯音频判定：上游 `player.videoSarNum <= 0` → 不应用。取不到值一律当作视频。 */
    fun isAudioOnly(videoSarNum: Int?): Boolean = videoSarNum != null && videoSarNum <= 0

    fun describe(rememberEnabled: Boolean, rememberedRaw: Long, defaultRaw: String?): String {
        val remembered = decodeRemembered(rememberedRaw)
        val fallback = parseSpeed(defaultRaw)
        if (!rememberEnabled && fallback <= 0f) return "未启用（倍速记忆关、默认倍速未设置）"
        val parts = mutableListOf<String>()
        if (rememberEnabled) {
            parts += if (remembered > 0f) "记住 ${trim(remembered)}x" else "尚未记住任何倍速"
        }
        parts += if (fallback > 0f) "默认 ${trim(fallback)}x" else "默认不覆盖"
        return "已启用：" + parts.joinToString(" · ")
    }

    private fun trim(speed: Float): String =
        if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString()
}
