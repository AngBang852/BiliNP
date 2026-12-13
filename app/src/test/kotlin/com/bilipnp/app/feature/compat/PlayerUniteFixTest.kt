package com.bilipnp.app.feature.compat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PlayerUniteFix.mapArcConf] 号段映射 + 常量契约（纯 JVM）。 */
class PlayerUniteFixTest {

    private fun entry(modern: Int, payload: ByteArray = byteArrayOf(0x11, 0x22)): ByteArray =
        ProtoWire.Writer().number(1, modern.toLong()).message(2, payload).bytes()

    private fun source(vararg entries: ByteArray): ByteArray {
        val writer = ProtoWire.Writer()
        for (e in entries) writer.message(1, e)
        return writer.bytes()
    }

    private fun outputNumbers(raw: ByteArray): List<Int> =
        ProtoWire.read(raw).map { it.number }

    @Test
    fun mapArcConf_lowRangeShiftsByOne() {
        // 1..8 → +1（旧版 PlayArcConf 从 2 开始编号）
        val out = ProtoWire.read(PlayerUniteFix.mapArcConf(source(entry(1), entry(8))))
        assertEquals(listOf(2, 9), out.map { it.number })
    }

    @Test
    fun mapArcConf_nineMapsToOne() {
        assertEquals(listOf(1), outputNumbers(PlayerUniteFix.mapArcConf(source(entry(9)))))
    }

    @Test
    fun mapArcConf_middleRangePassThrough() {
        assertEquals(listOf(10, 28), outputNumbers(PlayerUniteFix.mapArcConf(source(entry(10), entry(28)))))
    }

    @Test
    fun mapArcConf_highRangeSpecials() {
        assertEquals(
            listOf(30, 31, 29),
            outputNumbers(PlayerUniteFix.mapArcConf(source(entry(29), entry(30), entry(34)))),
        )
    }

    @Test
    fun mapArcConf_unknownDropped() {
        // 35 超出旧版字段表；直挂的非 entry 字段（number!=1）同样被跳过。
        val raw = PlayerUniteFix.mapArcConf(
            ProtoWire.Writer().message(1, entry(35)).number(2, 5L).bytes(),
        )
        assertTrue(raw.isEmpty())
    }

    @Test
    fun mapArcConf_payloadPreserved() {
        val payload = byteArrayOf(0x55, 0x66, 0x77)
        val out = ProtoWire.read(PlayerUniteFix.mapArcConf(source(entry(3, payload))))
        assertEquals(1, out.size)
        assertEquals(4, out[0].number)
        assertArrayEquals(payload, out[0].bytes)
    }

    @Test
    fun constants_matchUpstreamContract() {
        assertEquals("bilibili.app.playerunite.v1.Player/PlayViewUnite", PlayerUniteFix.METHOD)
        assertEquals(87002L, PlayerUniteFix.UPGRADE_LIMIT_CODE)
        assertEquals(7700100, PlayerUniteFix.ADAPTER_BUILD)
        assertEquals("7.70.0", PlayerUniteFix.ADAPTER_VERSION)
        assertEquals(8L, PlayerUniteFix.TIMEOUT_SECONDS)
        assertEquals(
            listOf("app.bilibili.com", "grpc.biliapi.net", "grpc.biliapi.com"),
            PlayerUniteFix.UNITE_HOSTS,
        )
    }

    @Test
    fun anchorConstants_matchVerifiedDumps() {
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayURLMoss", PlayerUniteFix.PLAY_URL_MOSS)
        assertEquals("com.bilibili.lib.moss.api.MossService", PlayerUniteFix.MOSS_SERVICE)
        assertEquals("io.grpc.MethodDescriptor", PlayerUniteFix.GRPC_METHOD_DESCRIPTOR)
        assertEquals("io.grpc.protobuf.lite.b", PlayerUniteFix.PROTOBUF_LITE_MARSHALLER)
        assertEquals("com.bilibili.lib.moss.api.HeadersKt", PlayerUniteFix.HEADERS_KT)
        // 7.4.0 是 `com.bilibili.lib.moss.util.a`；9.20.0 起 interceptor 落在
        // `moss.internal.impl.okhttp.interceptor.a`（见 PlayerUniteFix 的 KDoc）。
        //
        // ⚠️ 2026-12-13 真机实测（SM-S9180 / 9.21.0 / vc=11）：
        //   `[roam] skin_json: ... com.bilibili.lib.moss.internal.impl.okhttp.interceptor.a
        //    not found on host` —— 这个类在 9.21 宿主上**已不存在**。
        //   也就是说本常量只是「9.20 时代的锚点」，实际链路已回落到
        //   `com.bilibili.lib.moss.utils.RuntimeHelper#getOkhttpWrapper`（日志 armed=true）。
        //   断言保留原值（常量确实如此），但**不要**据此认为 interceptor 路径可用。
        assertEquals(
            "com.bilibili.lib.moss.internal.impl.okhttp.interceptor.a",
            PlayerUniteFix.OKHTTP_INTERCEPTOR,
        )
        assertEquals("com.bilibili.lib.moss.api.a", PlayerUniteFix.GRPC_INTERCEPTOR)
        assertEquals("com.bilibili.lib.moss.api.a\$a", PlayerUniteFix.GRPC_INNER)
    }

    @Test
    fun headerTable_matchesUpstreamShape() {
        val table = PlayerUniteFix.HEADER_TABLE
        assertEquals(listOf("d", "i", "n", "j"), table.map { it.method })
        assertEquals(listOf(false, true, false, true), table.map { it.device })
        assertEquals(listOf(true, true, false, false), table.map { it.encoded })
        assertTrue(table.all { it.message == "com.bilibili.lib.moss.api.Metadata" || it.message == "com.bilibili.lib.moss.api.Device" })
    }
}
