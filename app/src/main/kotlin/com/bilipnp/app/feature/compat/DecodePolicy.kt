package com.bilipnp.app.feature.compat

import java.util.Locale

/**
 * Smart Auto 解码策略 —— **纯决策引擎**，语义独立重写自 bili-part-fix 的
 * `DecoderPolicy.java`（7040300 与 7420400 共用同一策略；本模块 v1 只做 7.4.0，
 * 策略本体与版本无关）。
 *
 * 决策面（全部 fail-open 到宿主）：
 * - 范围不是普通 UGC → 宿主；
 * - Auto 模式下流元数据不全 → 宿主（先于 HDR/DRM 判定，日志可区分"流没解析到"与真安全决策）；
 * - DRM：只有确认 CLEAR 才继续；PROTECTED 与**读不到（UNKNOWN）**一律回宿主；
 * - HDR/Dolby：非 SDR（含 UNKNOWN）→ 宿主 —— 用户模式（V3/软解）**也不越过**这条安全线；
 * - 运行期已知坏解码器 → 软解；
 * - 宿主偏硬解：能力 SUPPORTED → 硬解；UNKNOWN → 宿主；UNSUPPORTED → **仍回宿主**
 *   （OEM 能力表可能漏报，IJK 有原生回退，不得仅凭尺寸/帧率抢在宿主前面）；
 * - 宿主偏软解：只有"原因=旧版排位 + HIGH 置信 + 同流运行期成功 + 现代解码器匹配"四条
 *   同时成立才纠正为硬解，否则保留宿主决策。
 */
object DecodePolicy {

    // ---- 模式（宿主 SP `bili_part_fix` / key `decoder_mode` 的存储值） ------------

    enum class CodecMode(val storedValue: String) {
        AUTO("auto"),
        V3_HW("v3_hw"),
        SOFTWARE("software");

        companion object {
            fun fromStoredValue(value: String?): CodecMode =
                entries.firstOrNull { it.storedValue == value } ?: AUTO
        }
    }

    enum class DecoderDecision { USE_HOST, PREFER_HARDWARE, PREFER_SOFTWARE }

    enum class DecisionConfidence { NONE, LOW, MEDIUM, HIGH }

    enum class DecisionReason {
        HOST_SCOPE_UNSUPPORTED, DRM_HOST_SAFE, HDR_HOST_SAFE, USER_V3, USER_SOFTWARE,
        STREAM_UNKNOWN, HW_SUPPORTED, HW_UNSUPPORTED, CAPABILITY_UNKNOWN,
        RUNTIME_KNOWN_BAD, HOST_DECISION_PRESERVED, LEGACY_POLICY_CONFLICT,
    }

    enum class DecoderScope { NORMAL_UGC, HOST_UNSUPPORTED }

    enum class VideoCodec(val mime: String) {
        AVC("video/avc"), HEVC("video/hevc"), UNKNOWN("");

        companion object {
            fun fromMime(mime: String?): VideoCodec =
                entries.firstOrNull { it.mime == mime } ?: UNKNOWN
        }
    }

    enum class HdrState { SDR, HDR, UNKNOWN }

    /** 三态 DRM 读数：读失败必须保持 UNKNOWN 并回宿主，绝不能塌缩成 CLEAR。 */
    enum class ProtectionState { CLEAR, PROTECTED, UNKNOWN }

    enum class Support { SUPPORTED, UNSUPPORTED, UNKNOWN }

    data class CapabilityAssessment(
        val support: Support,
        val decoderName: String,
        val detail: String,
    ) {
        companion object {
            fun unknown(detail: String): CapabilityAssessment =
                CapabilityAssessment(Support.UNKNOWN, "", detail)
        }
    }

    fun interface CapabilityProvider {
        fun assess(stream: StreamInfo): CapabilityAssessment
    }

    fun interface FailureMemory {
        fun isKnownBad(stream: StreamInfo, decoderName: String): Boolean
    }

    enum class LegacyReason { NONE, LEGACY_CODEC_RANK, BLACKLIST_UNKNOWN_RATIONALE, OTHER_UNKNOWN }

    /** 说明"宿主软解偏好为何已过时"的证据。 */
    data class LegacyPolicyConflict(
        val reason: LegacyReason,
        val legacyDecision: String,
        val modernDecoder: String,
        val sameStreamRuntimeSucceeded: Boolean,
        val confidence: DecisionConfidence,
    ) {
        fun isActionableFor(assessment: CapabilityAssessment?): Boolean {
            if (reason != LegacyReason.LEGACY_CODEC_RANK) return false
            if (confidence != DecisionConfidence.HIGH) return false
            if (!sameStreamRuntimeSucceeded) return false
            if (assessment == null || assessment.support != Support.SUPPORTED) return false
            return modernDecoder.isEmpty() ||
                modernDecoder.equals(assessment.decoderName, ignoreCase = true)
        }

        companion object {
            fun none(): LegacyPolicyConflict =
                LegacyPolicyConflict(LegacyReason.NONE, "", "", false, DecisionConfidence.NONE)
        }
    }

    /** 中立的流元数据（版本符号不下沉到本引擎 —— 架构评审 A4 的依赖方向）。 */
    data class StreamInfo(
        val codec: VideoCodec,
        val profile: Int,
        val level: Int,
        val width: Int,
        val height: Int,
        val fps: Float,
        val bitDepth: Int,
        val hdr: HdrState,
        val protection: ProtectionState,
        val qualityId: Int,
    ) {
        fun hasEssentialMetadata(): Boolean =
            codec != VideoCodec.UNKNOWN && width > 0 && height > 0 && fps > 0f

        /** 失败缓存键：按解码器 + 流形态分桶，避免逐条目爆炸。 */
        fun failureKey(decoderName: String): String = String.format(
            Locale.ROOT, "%s|%s|p%d|l%d|b%d|%dx%d|f%d|%s",
            decoderName, codec.mime, profile, level, bitDepth,
            bucket(width, 256), bucket(height, 128),
            bucket(Math.round(fps), 15), hdr,
        )

        private fun bucket(value: Int, step: Int): Int =
            if (value <= 0) 0 else ((value + step - 1) / step) * step

        companion object {
            fun unknown(): StreamInfo = StreamInfo(
                VideoCodec.UNKNOWN, 0, 0, 0, 0, 0f, 0,
                HdrState.UNKNOWN, ProtectionState.UNKNOWN, 0,
            )
        }
    }

    data class DecisionResult(
        val decision: DecoderDecision,
        val reason: DecisionReason,
        val confidence: DecisionConfidence,
        val capability: CapabilityAssessment,
        val failureCacheHit: Boolean,
    ) {
        companion object {
            fun of(decision: DecoderDecision, reason: DecisionReason): DecisionResult =
                DecisionResult(decision, reason, DecisionConfidence.NONE,
                    CapabilityAssessment.unknown("not queried"), false)

            fun of(
                decision: DecoderDecision,
                reason: DecisionReason,
                confidence: DecisionConfidence,
            ): DecisionResult = DecisionResult(decision, reason, confidence,
                CapabilityAssessment.unknown("not queried"), false)
        }
    }

    fun decide(
        mode: CodecMode?,
        scope: DecoderScope,
        stream: StreamInfo?,
        capabilityProvider: CapabilityProvider?,
        hostHardwarePreference: Boolean,
        failureMemory: FailureMemory?,
        legacyConflict: LegacyPolicyConflict?,
    ): DecisionResult {
        val safeMode = mode ?: CodecMode.AUTO
        val safeStream = stream ?: StreamInfo.unknown()

        if (scope != DecoderScope.NORMAL_UGC) {
            return DecisionResult.of(DecoderDecision.USE_HOST, DecisionReason.HOST_SCOPE_UNSUPPORTED)
        }
        // Auto：缺关键元数据是"回宿主"的第一原因；放在 HDR/DRM 判定之前，
        // 让日志能区分"流没解析到"与真正的安全决策。
        if (safeMode == CodecMode.AUTO && !safeStream.hasEssentialMetadata()) {
            return DecisionResult.of(DecoderDecision.USE_HOST, DecisionReason.STREAM_UNKNOWN)
        }
        // 只有确认 CLEAR 才继续；PROTECTED 和 UNKNOWN 都回宿主。
        if (safeStream.protection != ProtectionState.CLEAR) {
            return DecisionResult.of(DecoderDecision.USE_HOST, DecisionReason.DRM_HOST_SAFE)
        }
        // HDR/Dolby 在下游拥有渲染器与编解码覆盖权。
        if (safeStream.hdr != HdrState.SDR) {
            return DecisionResult.of(DecoderDecision.USE_HOST, DecisionReason.HDR_HOST_SAFE)
        }
        if (safeMode == CodecMode.V3_HW) {
            return DecisionResult.of(DecoderDecision.PREFER_HARDWARE, DecisionReason.USER_V3,
                DecisionConfidence.HIGH)
        }
        if (safeMode == CodecMode.SOFTWARE) {
            return DecisionResult.of(DecoderDecision.PREFER_SOFTWARE, DecisionReason.USER_SOFTWARE,
                DecisionConfidence.HIGH)
        }
        if (capabilityProvider == null) {
            return DecisionResult.of(DecoderDecision.USE_HOST, DecisionReason.STREAM_UNKNOWN)
        }

        val assessment: CapabilityAssessment = runCatching {
            capabilityProvider.assess(safeStream) ?: CapabilityAssessment.unknown("null capability result")
        }.getOrElse {
            CapabilityAssessment.unknown("capability provider threw ${it.javaClass.simpleName}")
        }

        val knownBad = failureMemory?.isKnownBad(safeStream, assessment.decoderName) == true
        if (knownBad) {
            return DecisionResult(
                DecoderDecision.PREFER_SOFTWARE, DecisionReason.RUNTIME_KNOWN_BAD,
                DecisionConfidence.HIGH, assessment, true,
            )
        }

        if (hostHardwarePreference) {
            return when (assessment.support) {
                Support.SUPPORTED -> DecisionResult(
                    DecoderDecision.PREFER_HARDWARE, DecisionReason.HW_SUPPORTED,
                    DecisionConfidence.NONE, assessment, false,
                )
                Support.UNKNOWN -> DecisionResult(
                    DecoderDecision.USE_HOST, DecisionReason.CAPABILITY_UNKNOWN,
                    DecisionConfidence.NONE, assessment, false,
                )
                // OEM 能力表可能漏报；IJK 保留原生回退，不得凭尺寸/帧率抢在宿主前面。
                Support.UNSUPPORTED -> DecisionResult(
                    DecoderDecision.USE_HOST, DecisionReason.HOST_DECISION_PRESERVED,
                    DecisionConfidence.NONE, assessment, false,
                )
            }
        }

        val conflict = legacyConflict ?: LegacyPolicyConflict.none()
        if (conflict.isActionableFor(assessment)) {
            return DecisionResult(
                DecoderDecision.PREFER_HARDWARE, DecisionReason.LEGACY_POLICY_CONFLICT,
                DecisionConfidence.HIGH, assessment, false,
            )
        }
        // 宿主软解决策保留，直到其确切原因被理解且被同流运行期证据推翻。
        return DecisionResult(
            DecoderDecision.USE_HOST,
            if (assessment.support == Support.UNKNOWN) DecisionReason.CAPABILITY_UNKNOWN
            else DecisionReason.HOST_DECISION_PRESERVED,
            DecisionConfidence.NONE, assessment, false,
        )
    }

    /** 安全解码器（DRM 专用）不得进入普通 UGC 候选。 */
    fun isSecureOnlyName(decoderName: String?): Boolean {
        val normalized = decoderName?.lowercase(Locale.US) ?: ""
        return normalized.endsWith(".secure") || normalized.contains(".secure.")
    }

    /** "60" / "60000/1001" / "bad" → 60f / 59.94f / 0f。 */
    fun parseFrameRate(value: String?): Float {
        if (value == null) return 0f
        return runCatching {
            val clean = value.trim().lowercase(Locale.ROOT).replace("fps", "").trim()
            val slash = clean.indexOf('/')
            if (slash > 0) {
                val numerator = clean.substring(0, slash).trim().toFloat()
                val denominator = clean.substring(slash + 1).trim().toFloat()
                if (denominator > 0f) numerator / denominator else 0f
            } else {
                clean.toFloat()
            }
        }.getOrDefault(0f)
    }

    /**
     * 保护状态只认真实 Boolean；非 Boolean 返回值与反射失败（方法缺失/改名）
     * 都必须保持 UNKNOWN，让策略回宿主而不是假设明文。
     */
    fun protectionState(target: Any?, method: String): ProtectionState {
        val value: Any? = runCatching {
            target?.javaClass?.methods?.firstOrNull { it.name == method }?.invoke(target)
        }.getOrNull()
        return when (value) {
            is Boolean -> if (value) ProtectionState.PROTECTED else ProtectionState.CLEAR
            else -> ProtectionState.UNKNOWN
        }
    }
}
