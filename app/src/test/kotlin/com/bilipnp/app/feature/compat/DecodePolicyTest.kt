package com.bilipnp.app.feature.compat

import com.bilipnp.app.feature.compat.DecodePolicy.CapabilityAssessment
import com.bilipnp.app.feature.compat.DecodePolicy.CapabilityProvider
import com.bilipnp.app.feature.compat.DecodePolicy.CodecMode
import com.bilipnp.app.feature.compat.DecodePolicy.DecisionConfidence
import com.bilipnp.app.feature.compat.DecodePolicy.DecisionReason
import com.bilipnp.app.feature.compat.DecodePolicy.DecoderDecision
import com.bilipnp.app.feature.compat.DecodePolicy.DecoderScope
import com.bilipnp.app.feature.compat.DecodePolicy.FailureMemory
import com.bilipnp.app.feature.compat.DecodePolicy.HdrState
import com.bilipnp.app.feature.compat.DecodePolicy.LegacyPolicyConflict
import com.bilipnp.app.feature.compat.DecodePolicy.LegacyReason
import com.bilipnp.app.feature.compat.DecodePolicy.ProtectionState
import com.bilipnp.app.feature.compat.DecodePolicy.StreamInfo
import com.bilipnp.app.feature.compat.DecodePolicy.Support
import com.bilipnp.app.feature.compat.DecodePolicy.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DecodePolicy] 的 JVM 单测 —— 语义对齐上游 `DecoderPolicyTest.java`
 * （20 个用例逐一移植，判定面即行为基线）。
 */
class DecodePolicyTest {

    private val noFailures = FailureMemory { _, _ -> false }

    private fun supported(codec: VideoCodec) = FixedCapability(
        Support.SUPPORTED,
        if (codec == VideoCodec.AVC) "c2.qti.avc.decoder" else "c2.qti.hevc.decoder",
    )

    private fun stream(codec: VideoCodec, width: Int, height: Int, fps: Float, hdr: HdrState) =
        StreamInfo(codec, 0, 0, width, height, fps, 0, hdr, ProtectionState.CLEAR, 80)

    private fun assertDecision(
        expectedDecision: DecoderDecision,
        expectedReason: DecisionReason,
        mode: CodecMode,
        scope: DecoderScope,
        stream: StreamInfo,
        capability: CapabilityProvider,
        failures: FailureMemory = noFailures,
        hostHardwarePreference: Boolean = true,
    ) {
        val r = DecodePolicy.decide(
            mode, scope, stream, capability, hostHardwarePreference, failures,
            LegacyPolicyConflict.none(),
        )
        assertEquals(expectedDecision, r.decision)
        assertEquals(expectedReason, r.reason)
    }

    private fun assertAutoCapability(
        codec: VideoCodec, width: Int, height: Int, fps: Float,
        support: Support, expected: DecoderDecision,
    ) {
        val r = DecodePolicy.decide(
            CodecMode.AUTO, DecoderScope.NORMAL_UGC,
            stream(codec, width, height, fps, HdrState.SDR),
            FixedCapability(support, "test.hw.decoder"),
            hostHardwarePreference = true, failureMemory = noFailures,
            legacyConflict = LegacyPolicyConflict.none(),
        )
        assertEquals(expected, r.decision)
    }

    // ---- fail-open 主线 ----

    @Test
    fun unknownStreamUsesHost() {
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.STREAM_UNKNOWN,
            CodecMode.AUTO, DecoderScope.NORMAL_UGC, StreamInfo.unknown(),
            supported(VideoCodec.AVC))
    }

    @Test
    fun incompleteSdrStreamUsesHost() {
        val s = StreamInfo(VideoCodec.AVC, 0, 0, 0, 0, 0f, 0, HdrState.SDR, ProtectionState.CLEAR, 80)
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.STREAM_UNKNOWN,
            CodecMode.AUTO, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.AVC))
    }

    @Test
    fun probeFailureDoesNotBecomeUnsupported() {
        val s = stream(VideoCodec.AVC, 1920, 1080, 30f, HdrState.SDR)
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.CAPABILITY_UNKNOWN,
            CodecMode.AUTO, DecoderScope.NORMAL_UGC, s,
            FixedCapability(Support.UNKNOWN, "broken-probe"))
    }

    // ---- Auto：能力命中硬解，不命中回宿主 ----

    @Test
    fun avcSupportedUsesHardware() {
        assertAutoCapability(VideoCodec.AVC, 1920, 1080, 30f, Support.SUPPORTED, DecoderDecision.PREFER_HARDWARE)
    }

    @Test
    fun avcUnsupportedUsesSoftware() {
        assertAutoCapability(VideoCodec.AVC, 1920, 1080, 30f, Support.UNSUPPORTED, DecoderDecision.USE_HOST)
    }

    @Test
    fun hevcSupportedUsesHardware() {
        assertAutoCapability(VideoCodec.HEVC, 1920, 1080, 30f, Support.SUPPORTED, DecoderDecision.PREFER_HARDWARE)
    }

    @Test
    fun hevcUnsupportedUsesSoftware() {
        assertAutoCapability(VideoCodec.HEVC, 1920, 1080, 30f, Support.UNSUPPORTED, DecoderDecision.USE_HOST)
    }

    @Test
    fun fullHd60SupportedUsesHardware() {
        assertAutoCapability(VideoCodec.AVC, 1920, 1080, 60f, Support.SUPPORTED, DecoderDecision.PREFER_HARDWARE)
    }

    @Test
    fun fourK60SupportedUsesHardware() {
        assertAutoCapability(VideoCodec.HEVC, 3840, 2160, 60f, Support.SUPPORTED, DecoderDecision.PREFER_HARDWARE)
    }

    @Test
    fun fourK60ClearlyUnsupportedUsesSoftware() {
        assertAutoCapability(VideoCodec.HEVC, 3840, 2160, 60f, Support.UNSUPPORTED, DecoderDecision.USE_HOST)
    }

    // ---- 宿主软解决策：无证据不推翻，有铁证才纠正 ----

    @Test
    fun supportedStreamDoesNotOverrideUnexplainedHostSoftwarePreference() {
        val r = DecodePolicy.decide(
            CodecMode.AUTO, DecoderScope.NORMAL_UGC,
            stream(VideoCodec.AVC, 1920, 1080, 60f, HdrState.SDR),
            supported(VideoCodec.AVC), hostHardwarePreference = false,
            failureMemory = noFailures, legacyConflict = LegacyPolicyConflict.none(),
        )
        assertEquals(DecoderDecision.USE_HOST, r.decision)
        assertEquals(DecisionReason.HOST_DECISION_PRESERVED, r.reason)
        assertEquals(DecisionConfidence.NONE, r.confidence)
    }

    @Test
    fun provenLegacyRankConflictCanOverrideHostSoftwarePreference() {
        val conflict = LegacyPolicyConflict(
            LegacyReason.LEGACY_CODEC_RANK, "non-OMX rank rejected vendor C2",
            "c2.qti.avc.decoder", true, DecisionConfidence.HIGH,
        )
        val r = DecodePolicy.decide(
            CodecMode.AUTO, DecoderScope.NORMAL_UGC,
            stream(VideoCodec.AVC, 1920, 1080, 60f, HdrState.SDR),
            supported(VideoCodec.AVC), hostHardwarePreference = false,
            failureMemory = noFailures, legacyConflict = conflict,
        )
        assertEquals(DecoderDecision.PREFER_HARDWARE, r.decision)
        assertEquals(DecisionReason.LEGACY_POLICY_CONFLICT, r.reason)
        assertEquals(DecisionConfidence.HIGH, r.confidence)
    }

    @Test
    fun blacklistWithUnknownRationaleDoesNotOverrideHost() {
        val conflict = LegacyPolicyConflict(
            LegacyReason.BLACKLIST_UNKNOWN_RATIONALE, "cloud blacklist",
            "c2.qti.hevc.decoder", true, DecisionConfidence.HIGH,
        )
        val r = DecodePolicy.decide(
            CodecMode.AUTO, DecoderScope.NORMAL_UGC,
            stream(VideoCodec.HEVC, 1920, 1080, 30f, HdrState.SDR),
            supported(VideoCodec.HEVC), hostHardwarePreference = false,
            failureMemory = noFailures, legacyConflict = conflict,
        )
        assertEquals(DecoderDecision.USE_HOST, r.decision)
        assertEquals(DecisionReason.HOST_DECISION_PRESERVED, r.reason)
    }

    // ---- 运行期失败记忆 ----

    @Test
    fun runtimeKnownBadUsesSoftware() {
        val memory = SimpleFailureMemory()
        val s = stream(VideoCodec.HEVC, 3840, 2160, 60f, HdrState.SDR)
        memory.recordFailure(s, "c2.qti.hevc.decoder")
        val r = DecodePolicy.decide(
            CodecMode.AUTO, DecoderScope.NORMAL_UGC, s,
            supported(VideoCodec.HEVC), hostHardwarePreference = true,
            failureMemory = memory, legacyConflict = LegacyPolicyConflict.none(),
        )
        assertEquals(DecoderDecision.PREFER_SOFTWARE, r.decision)
        assertEquals(DecisionReason.RUNTIME_KNOWN_BAD, r.reason)
        assertTrue(r.failureCacheHit)
        assertEquals(1, memory.size())
    }

    // ---- HDR / DRM 安全线（用户模式也不越过） ----

    @Test
    fun hdrUnknownStaysWithHost() {
        val s = StreamInfo(VideoCodec.HEVC, 0, 0, 3840, 2160, 60f, 0, HdrState.UNKNOWN, ProtectionState.CLEAR, 80)
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.HDR_HOST_SAFE,
            CodecMode.AUTO, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.HEVC))
    }

    @Test
    fun hdrSoftwareModeStillPreservesHostSafetyPolicy() {
        val s = StreamInfo(VideoCodec.HEVC, 0, 0, 3840, 2160, 60f, 0, HdrState.HDR, ProtectionState.CLEAR, 80)
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.HDR_HOST_SAFE,
            CodecMode.SOFTWARE, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.HEVC))
    }

    // ---- 用户显式模式 ----

    @Test
    fun explicitV3BypassesSmartAuto() {
        val s = stream(VideoCodec.HEVC, 3840, 2160, 60f, HdrState.SDR)
        assertDecision(DecoderDecision.PREFER_HARDWARE, DecisionReason.USER_V3,
            CodecMode.V3_HW, DecoderScope.NORMAL_UGC, s,
            FixedCapability(Support.UNSUPPORTED, ""))
    }

    @Test
    fun explicitSoftwareBypassesSmartAuto() {
        val s = stream(VideoCodec.AVC, 1920, 1080, 30f, HdrState.SDR)
        assertDecision(DecoderDecision.PREFER_SOFTWARE, DecisionReason.USER_SOFTWARE,
            CodecMode.SOFTWARE, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.AVC))
    }

    // ---- 范围 ----

    @Test
    fun nonUgcScopeAlwaysUsesHost() {
        val s = stream(VideoCodec.AVC, 1920, 1080, 60f, HdrState.SDR)
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.HOST_SCOPE_UNSUPPORTED,
            CodecMode.V3_HW, DecoderScope.HOST_UNSUPPORTED, s, supported(VideoCodec.AVC))
    }

    // ---- DRM：三种模式全部 fail-open ----

    @Test
    fun drmAlwaysUsesHost() {
        val s = StreamInfo(VideoCodec.HEVC, 0, 0, 1920, 1080, 30f, 0,
            HdrState.SDR, ProtectionState.PROTECTED, 80)
        assertDecision(DecoderDecision.USE_HOST, DecisionReason.DRM_HOST_SAFE,
            CodecMode.V3_HW, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.HEVC))
    }

    @Test
    fun unknownProtectionStateUsesHost() {
        // 读失败必须与确认加密完全同构地回宿主，且对三种模式都成立
        val s = StreamInfo(VideoCodec.AVC, 0, 0, 1920, 1080, 30f, 0,
            HdrState.SDR, ProtectionState.UNKNOWN, 80)
        for (mode in CodecMode.entries) {
            assertDecision(DecoderDecision.USE_HOST, DecisionReason.DRM_HOST_SAFE,
                mode, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.AVC))
        }
    }

    @Test
    fun clearProtectionContinuesDecoderPolicy() {
        val s = StreamInfo(VideoCodec.AVC, 0, 0, 1920, 1080, 30f, 0,
            HdrState.SDR, ProtectionState.CLEAR, 80)
        assertDecision(DecoderDecision.PREFER_HARDWARE, DecisionReason.HW_SUPPORTED,
            CodecMode.AUTO, DecoderScope.NORMAL_UGC, s, supported(VideoCodec.AVC))
    }

    // ---- 存储值 / 工具 ----

    @Test
    fun invalidStoredValueFallsBackToAuto() {
        assertEquals(CodecMode.AUTO, CodecMode.fromStoredValue("future-or-corrupt-value"))
        assertEquals(CodecMode.AUTO, CodecMode.fromStoredValue(null))
        assertEquals(CodecMode.V3_HW, CodecMode.fromStoredValue("v3_hw"))
        assertEquals(CodecMode.SOFTWARE, CodecMode.fromStoredValue("software"))
    }

    @Test
    fun frameRateParsesIntegerAndRationalForms() {
        assertEquals(60f, DecodePolicy.parseFrameRate("60"), 0.001f)
        assertEquals(59.94f, DecodePolicy.parseFrameRate("60000/1001"), 0.01f)
        assertEquals(30f, DecodePolicy.parseFrameRate("30fps"), 0.001f)
        assertTrue(DecodePolicy.parseFrameRate("bad") == 0f)
        assertTrue(DecodePolicy.parseFrameRate(null) == 0f)
        assertTrue(DecodePolicy.parseFrameRate("10/0") == 0f)
    }

    @Test
    fun secureOnlyDecoderNamesAreExcludedFromOrdinaryUgc() {
        assertTrue(DecodePolicy.isSecureOnlyName("c2.qti.hevc.decoder.secure"))
        assertTrue(DecodePolicy.isSecureOnlyName("OMX.vendor.secure.avc.decoder"))
        assertFalse(DecodePolicy.isSecureOnlyName("c2.qti.hevc.decoder"))
        assertFalse(DecodePolicy.isSecureOnlyName(null))
    }

    @Test
    fun protectionReadMapsOnlyRealBooleans() {
        assertEquals(ProtectionState.PROTECTED, DecodePolicy.protectionState(FakeProtection(java.lang.Boolean.TRUE), "E"))
        assertEquals(ProtectionState.CLEAR, DecodePolicy.protectionState(FakeProtection(java.lang.Boolean.FALSE), "E"))
        // 非 Boolean 返回值不构成明文证据
        assertEquals(ProtectionState.UNKNOWN, DecodePolicy.protectionState(FakeProtection("not-a-boolean"), "E"))
        // 反射失败（方法缺失/改名）必须保持 UNKNOWN → 策略回宿主
        assertEquals(ProtectionState.UNKNOWN, DecodePolicy.protectionState(FakeProtection(java.lang.Boolean.FALSE), "missing"))
        assertEquals(ProtectionState.UNKNOWN, DecodePolicy.protectionState(null, "E"))
    }

    @Test
    fun capabilityProviderThrowFailsOpen() {
        val r = DecodePolicy.decide(
            CodecMode.AUTO, DecoderScope.NORMAL_UGC,
            stream(VideoCodec.AVC, 1920, 1080, 30f, HdrState.SDR),
            ThrowingCapability(), hostHardwarePreference = true,
            failureMemory = noFailures, legacyConflict = LegacyPolicyConflict.none(),
        )
        assertEquals(DecoderDecision.USE_HOST, r.decision)
        assertEquals(DecisionReason.CAPABILITY_UNKNOWN, r.reason)
    }

    // ---- 测试替身 ----

    class FixedCapability(private val support: Support, private val name: String) : CapabilityProvider {
        override fun assess(stream: StreamInfo): CapabilityAssessment =
            if (stream.codec == VideoCodec.UNKNOWN) CapabilityAssessment.unknown("stream MIME unknown")
            else CapabilityAssessment(support, name, "fixed")
    }

    class ThrowingCapability : CapabilityProvider {
        override fun assess(stream: StreamInfo): CapabilityAssessment =
            throw IllegalStateException("probe exploded")
    }

    class SimpleFailureMemory : FailureMemory {
        private val keys = HashSet<String>()
        fun recordFailure(stream: StreamInfo, decoderName: String) {
            keys += stream.failureKey(decoderName)
        }
        fun size(): Int = keys.size
        override fun isKnownBad(stream: StreamInfo, decoderName: String): Boolean =
            stream.failureKey(decoderName) in keys
    }

    /** 替代混淆 MediaResource 的保护状态 getter。 */
    class FakeProtection(private val value: Any?) {
        @Suppress("unused")
        fun E(): Any? = value
    }
}
