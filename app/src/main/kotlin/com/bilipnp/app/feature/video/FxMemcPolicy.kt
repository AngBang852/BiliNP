package com.bilipnp.app.feature.video

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.RoamFeature

/**
 * 视频补帧（MEMC）的**纯逻辑**半边：档位解析、闸门判定、文案。
 *
 * ## 实现口径（先说清楚它是什么，别让文案骗人）
 *
 * 本功能**不是光流插帧**，是宿主 IJK 渲染链上的**时序帧混合**：
 * 每一帧上屏之后，再把上一帧以 [alpha] 的权重用 `GL_SRC_ALPHA / GL_ONE_MINUS_SRC_ALPHA`
 * 叠回去，得到 `alpha * prev + (1 - alpha) * cur` —— 也就是时间轴上两帧之间的「中间态」。
 * 24/30fps 的横向摇镜、快速平移会明显变顺，代价是快速运动的边缘有轻微拖影。
 *
 * 为什么不做真插帧：真插帧要向宿主渲染线程**多喂一次 present**（30→60 需要每秒多 30 次
 * swap），宿主 `IjkExternalRenderThread` 的节拍由 `onFrameAvailable` 驱动、且
 * `releaseFrame()` 是内部私有方法，从钩子里强推会打乱它的丢帧策略（`isValidRend()` 有 8ms 硬门），
 * 风险远大于收益。帧混合不需要改节拍，命中率 100%，任何宿主版本只要还有
 * `IJKPlayerExternalRender.drawFrame(I, J)` 就能用。
 *
 * ## 为什么钩 `drawFrame` 而不是滤镜链
 *
 * 宿主 `IJKPlayerExternalRender.drawFrame(int texture, long ptsUS)` 是**每帧上屏的唯一出口**：
 * 它内部更新 OES 帧缓冲 → 走 `mOESRetrieval` 的滤镜链 → 终端渲染器画到窗口 Surface。
 * 钩住它、在 `chain.proceed()` **之后**补一次覆盖绘制，拿到的就是「已经过全部宿主滤镜
 * （HDR 映射 / 增强 / 裁剪）的成品帧」，我们的混合不会污染宿主的任何状态。
 *
 * 反过来，往滤镜链里插自定义 `BiliFilter` 虽然也能做，但要自己管 FBO 生命周期，
 * 而且链路重建（`onSurfaceDestroyed` → `buildFilterChain`）时会被清掉，
 * 维护成本比这条高一个量级。
 *
 * ## 与解码模式的关系
 *
 * 只对 **MediaCodec / IJK 外部渲染**这条链有效。宿主走纯软解 + 直接写 Surface
 * （`mEnableExternalRender == false`）时 `drawFrame` 根本不会被调用，钩子自然不触发，
 * 设置页如实写「当前片源未走外部渲染」。
 */
internal object FxMemcPolicy {

    /** 装钩站点号（`HookRegistry` 用）。避开 compat 的 site0 / roam 的 200+ 直播站点。 */
    const val SITE = 230
    const val SITE_RESET = 231
    /**
     * 探针站点（site232）：钩宿主 `IjkMediaPlayer#enableExternalRender()V`。
     *
     * 存在理由：补帧钩的是 `IJKPlayerExternalRender.drawFrame`，而这条链**只在宿主
     * 显式开启外部渲染时才存在**。9.21 的播放器重构过（`UgcPlayerFragment` 在 9.20 就消失），
     * 如果 UGC 播放不再走外部渲染，drawFrame 永远不会被调用 —— 钩子「ARMED」但零命中，
     * 表现就是「开关开了没效果」。这条探针就是回答这个问题的最小代价手段：
     * 有 `enableExternalRender called` 日志 ⇒ 链在，补帧该有反应；
     * 没有 ⇒ 9.21 换了渲染路径，补帧必须换锚点。
     */
    const val SITE_PROBE = 232

    const val SIG_PROBE = "FxMemc(IjkMediaPlayer.enableExternalRender)"

    /** 宿主播放器类（9.16 ~ 9.21 均在位；软解/硬解都从它走）。 */
    const val CLASS_IJK_PLAYER = "tv.danmaku.ijk.media.player.IjkMediaPlayer"

    const val METHOD_ENABLE_EXTERNAL_RENDER = "enableExternalRender"

    const val SIG = "FxMemc(IJKPlayerExternalRender.drawFrame)"
    const val SIG_RESET = "FxMemc(IJKPlayerExternalRender.onSurfaceDestroyed)"

    /** 宿主侧锚点类（9.16 / 9.18 / 9.20 / 9.21 均实测在位，7.4.0 同名）。 */
    const val CLASS_EXTERNAL_RENDER =
        "tv.danmaku.ijk.media.player.render.output.IJKPlayerExternalRender"

    /** 其中读 HDR 状态的对象（用来判断「这条链在跑 HDR 映射，别混」）。 */
    const val FIELD_OES_RETRIEVAL = "mOESRetrieval"

    const val METHOD_DRAW_FRAME = "drawFrame"
    const val METHOD_ON_SURFACE_DESTROYED = "onSurfaceDestroyed"

    // ---- 菜单档位（顺序必须与 VALUES 一一对应）--------------------------------

    /** 混合强度（上一帧的权重）。0 = 不混。 */
    val ALPHA_LABELS = arrayOf<CharSequence>("关闭混合", "轻微 25%", "标准 35%", "强力 50%")
    val ALPHA_VALUES = arrayOf<CharSequence>("0", "25", "35", "50")

    /** 插帧方式：光流（默认）/ 纯帧混合。 */
    val MODE_LABELS = arrayOf<CharSequence>("光流（画质最好）", "帧混合（最省电）")
    val MODE_VALUES = arrayOf<CharSequence>("flow", "blend")

    const val MODE_FLOW = "flow"
    const val MODE_BLEND = "blend"

    /** 源帧率下限：低于它的片源不补（12fps 手绘动画补完会变成「诡异的顺滑」）。 */
    val FPS_LABELS = arrayOf<CharSequence>("不限制", "≥ 20 fps", "≥ 24 fps", "≥ 30 fps")
    val FPS_VALUES = arrayOf<CharSequence>("0", "20", "24", "30")

    /** 未配置时的档位（必须与 [Prefs.DEFAULTS] 里的两条字符串一致）。 */
    const val DEFAULT_ALPHA = "35"
    const val DEFAULT_FPS = "20"
    const val DEFAULT_MODE = MODE_FLOW

    /**
     * 源帧率高于此值就不插帧。
     *
     * 60fps 片源在 60Hz 屏上插帧 = 每秒 120 次 swap，BufferQueue（3 缓冲）必然排队，
     * 结果是掉帧。48 是"24/30 补、48/60 不补"的分界。
     */
    const val HIGH_FPS_LIMIT = 48f

    private const val TAG = "fx memc"

    fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_MEMC_ON)

    /** 当前档位的混合权重（0f = 不混合，调用方据此直接跳过）。 */
    // ★ 显式给默认值：`Prefs.string` 的单参重载**不读 DEFAULTS**（只有 bool/int/long 会读），
    //   不传默认值的话「没配置过」会拿到空串 ⇒ 落回"关闭混合"，与 DEFAULTS 里的 35 不一致。
    fun alpha(): Float = parseAlpha(Prefs.string(Prefs.K_ROAM_MEMC_ALPHA, DEFAULT_ALPHA))

    /** 当前档位的源帧率下限（0 = 不限制）。 */
    fun minFps(): Int = parseFps(Prefs.string(Prefs.K_ROAM_MEMC_FPS, DEFAULT_FPS))

    /**
     * `"0"` / `"25"` / `"35"` / `"50"` → `0f` / `0.25f` / `0.35f` / `0.5f`。
     *
     * 上限压到 0.5：**再高就不是补帧，是把画面糊成一坨**（0.5 时新旧帧各占一半，
     * 已经是「视觉上还能接受」的极限）。
     */
    fun parseAlpha(raw: String?): Float {
        val pct = raw?.trim()?.toIntOrNull() ?: 35
        return pct.coerceIn(0, 50) / 100f
    }

    fun parseFps(raw: String?): Int = (raw?.trim()?.toIntOrNull() ?: 0).coerceIn(0, 120)

    /**
     * 当前选择的插帧方式。
     *
     * 只认 `flow` / `blend` 两个值；配置里是脏值（手改错、旧版本残留）时回落到 `flow` ——
     * 宁可画质优先，也不要在用户不知情的情况下退成低画质档。
     */
    fun mode(): String = parseMode(Prefs.string(Prefs.K_ROAM_MEMC_MODE, DEFAULT_MODE))

    fun parseMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        MODE_BLEND -> MODE_BLEND
        else -> MODE_FLOW
    }

    /** true = 走光流 warp；false = 纯帧混合。 */
    fun useFlow(): Boolean = mode() == MODE_FLOW

    /** 圆点行当前值 → 显示文案（配置里是脏值时回落到首档）。 */
    fun labelOf(values: Array<CharSequence>, labels: Array<CharSequence>, current: String): String {
        val i = values.indexOfFirst { it.toString() == current }
        return if (i in labels.indices) labels[i].toString() else labels.first().toString()
    }

    // ---- 闸门 ----------------------------------------------------------------

    /** 单帧判定的结论。每个取值都对应一条**可在日志里读到的原因**，不做静默跳过。 */
    internal enum class Gate(val text: String) {
        APPLY("blend"),
        OFF("off"),
        ALPHA_ZERO("alpha=0"),
        HDR("hdr/dolby chain"),
        LOW_FPS("source fps below floor"),
        HIGH_FPS("source already high fps"),
        NO_FPS("fps unknown yet"),
        ;

        val applying: Boolean get() = this == APPLY
    }

    /**
     * 单帧闸门。**纯函数**（不读 Prefs、不碰 GL），单测直接喂参数。
     *
     * @param enabled 总开关（含 roam 总闸）
     * @param alpha 混合权重
     * @param srcFps 估计的源帧率（0 = 还没测出来）
     * @param minFps 源帧率下限（0 = 不限制）
     * @param hdr 宿主当前是否在跑 HDR / 杜比映射
     */
    fun gate(
        enabled: Boolean,
        alpha: Float,
        srcFps: Float,
        minFps: Int,
        hdr: Boolean,
    ): Gate = when {
        !enabled -> Gate.OFF
        hdr -> Gate.HDR
        alpha <= 0f -> Gate.ALPHA_ZERO
        srcFps <= 0f -> Gate.NO_FPS
        minFps > 0 && srcFps < minFps -> Gate.LOW_FPS
        // 源本身就是高帧率时不补：再来一次 swap 只会把 BufferQueue 堵满，
        // 表现是掉帧而不是更顺。
        srcFps >= HIGH_FPS_LIMIT -> Gate.HIGH_FPS
        else -> Gate.APPLY
    }

    /**
     * 源帧率估计：用相邻两帧 PTS 的差算瞬时帧率，再做指数平滑。
     *
     * 拖进度条会造成 PTS 跳变（可能出现几百万微秒的差），所以超出 `[1, 240]` 的
     * 瞬时值一律丢弃 —— 那不是帧率，那是 seek。
     *
     * @param prevFps 上一拍的平滑值（0 = 首次）
     * @param prevPtsUs 上一帧 PTS（微秒；≤0 = 首次）
     * @param ptsUs 本帧 PTS
     * @return 新的平滑帧率；样本无效时原样返回 [prevFps]
     */
    fun nextFps(prevFps: Float, prevPtsUs: Long, ptsUs: Long): Float {
        if (prevPtsUs <= 0L || ptsUs <= prevPtsUs) return prevFps
        val dtUs = ptsUs - prevPtsUs
        val inst = 1_000_000f / dtUs.toFloat()
        if (inst < 1f || inst > 240f) return prevFps
        return if (prevFps <= 0f) inst else prevFps * 0.8f + inst * 0.2f
    }

    // ---- 文案 ----------------------------------------------------------------

    fun summary(): String = buildString {
        append("强度 ")
        append(labelOf(ALPHA_VALUES, ALPHA_LABELS, Prefs.string(Prefs.K_ROAM_MEMC_ALPHA, DEFAULT_ALPHA)))
        append(" · ")
        append(labelOf(FPS_VALUES, FPS_LABELS, Prefs.string(Prefs.K_ROAM_MEMC_FPS, DEFAULT_FPS)))
        append(" · ")
        append(labelOf(MODE_VALUES, MODE_LABELS, Prefs.string(Prefs.K_ROAM_MEMC_MODE, DEFAULT_MODE)))
    }

    /** 设置页状态行正文：把「装没装上 / 补了多少帧 / 为什么停」一次说清。 */
    fun statusText(): String = FxMemcFeature.statusLine()

    // ---- 帧差闸门（2026-12-21）------------------------------------------------

    /** 帧差分类：正常插帧 / 静态帧跳过 / 场景切换跳过。 */
    enum class FrameDiff { NORMAL, STATIC, CUT }

    /** 静态帧阈值（放大后的均值）：mean < 0.005（0.02/4）且 max < 0.06。 */
    const val DIFF_STATIC_MEAN = 0.02f
    const val DIFF_STATIC_MAX = 0.06f

    /** 场景切换阈值（放大后的均值）：mean > 0.16（0.64/4）。 */
    const val DIFF_CUT_MEAN = 0.64f

    /**
     * 输入为帧差 shader 的输出：`scaledMean` = 均值×4（R/255），`maxDiff` = 最大单点差（B/255）。
     * 纯函数，JVM 单测直接喂参数。负值（未测到）一律按 NORMAL，不拦。
     */
    fun classifyFrameDiff(scaledMean: Float, maxDiff: Float): FrameDiff = when {
        scaledMean >= DIFF_CUT_MEAN -> FrameDiff.CUT
        scaledMean >= 0f && scaledMean < DIFF_STATIC_MEAN && maxDiff < DIFF_STATIC_MAX -> FrameDiff.STATIC
        else -> FrameDiff.NORMAL
    }

    // ---- 静态帧休眠（2026-12-21）------------------------------------------------

    /** 连续这么多帧静态后进入休眠。 */
    const val STATIC_SLEEP_STREAK = 8

    /** 休眠后每隔这么多帧探测一次帧差（其余帧连 glReadPixels 都不做，直接跳过插帧）。 */
    const val STATIC_PROBE_EVERY = 8

    /**
     * 静态帧休眠状态机（纯逻辑，JVM 单测直接测）：
     * - 连续 [STATIC_SLEEP_STREAK] 次实测为 STATIC → 进入休眠，每 [STATIC_PROBE_EVERY] 帧才探测一次；
     * - 任意一次非 STATIC（NORMAL / CUT）→ 立即退出休眠、计数清零。
     */
    class StaticSleepGate {
        var streak = 0
            private set
        var countdown = 0
            private set

        /** true = 本帧不测帧差、直接按静态跳过（休眠中）。 */
        fun shouldSleep(): Boolean {
            if (streak >= STATIC_SLEEP_STREAK && countdown > 0) {
                countdown--
                return true
            }
            return false
        }

        /** 喂入一次实测的帧差分类。 */
        fun onMeasured(kind: FrameDiff) {
            if (kind == FrameDiff.STATIC) {
                streak++
                countdown = if (streak >= STATIC_SLEEP_STREAK) STATIC_PROBE_EVERY - 1 else 0
            } else {
                streak = 0
                countdown = 0
            }
        }

        fun reset() {
            streak = 0
            countdown = 0
        }
    }

    internal const val LOG_TAG = TAG
}
