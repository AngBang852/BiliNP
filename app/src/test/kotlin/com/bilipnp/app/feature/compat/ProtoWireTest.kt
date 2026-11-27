package com.bilipnp.app.feature.compat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ProtoWire] 纯 JVM 语义：写入 golden、读取往返、畸形输入拒绝。 */
class ProtoWireTest {

    @Test
    fun writerNumberGolden() {
        // protobuf 官方 varint 示例：field1=150 → 08 96 01
        assertArrayEquals(byteArrayOf(0x08, 0x96.toByte(), 0x01), ProtoWire.Writer().number(1, 150L).bytes())
    }

    @Test
    fun writerMessageAndTextGolden() {
        assertArrayEquals(
            byteArrayOf(0x12, 0x02, 0x01, 0x02, 0x1a, 0x02, 0x68, 0x69),
            ProtoWire.Writer().message(2, byteArrayOf(0x01, 0x02)).text(3, "hi").bytes(),
        )
    }

    @Test
    fun readNumberRoundtrip() {
        val raw = ProtoWire.Writer()
            .number(1, 0L).number(2, 1L).number(3, 127L).number(4, 128L)
            .number(5, Long.MAX_VALUE).number(6, -1L)
            .bytes()
        val fields = ProtoWire.read(raw)
        assertEquals(0L, ProtoWire.number(fields, 1))
        assertEquals(1L, ProtoWire.number(fields, 2))
        assertEquals(127L, ProtoWire.number(fields, 3))
        assertEquals(128L, ProtoWire.number(fields, 4))
        assertEquals(Long.MAX_VALUE, ProtoWire.number(fields, 5))
        assertEquals(-1L, ProtoWire.number(fields, 6)) // 负 int64 = 10 字节 varint
    }

    @Test
    fun readMessageTextRoundtrip() {
        val raw = ProtoWire.Writer()
            .message(1, ProtoWire.Writer().text(2, "弹幕").bytes())
            .text(3, "充电")
            .bytes()
        val fields = ProtoWire.read(raw)
        assertEquals("弹幕", ProtoWire.text(ProtoWire.read(ProtoWire.message(fields, 1)), 2))
        assertEquals("充电", ProtoWire.text(fields, 3))
    }

    @Test
    fun fixedWiresSkippedByLength() {
        val fields = ProtoWire.read(
            byteArrayOf(0x09, 1, 2, 3, 4, 5, 6, 7, 8, 0x0d, 1, 2, 3, 4),
        )
        assertEquals(1, fields[0].number)
        assertEquals(1, fields[0].wire)
        assertEquals(8, fields[0].bytes.size)
        assertEquals(1, fields[1].number)
        assertEquals(5, fields[1].wire)
        assertEquals(4, fields[1].bytes.size)
        assertEquals(0L, ProtoWire.number(fields, 1)) // 非 varint 字段不参与 number()
    }

    @Test
    fun missingFieldsDefaultEmpty() {
        val fields = ProtoWire.read(ProtoWire.Writer().number(9, 5L).bytes())
        assertArrayEquals(ByteArray(0), ProtoWire.message(fields, 1))
        assertEquals(0L, ProtoWire.number(fields, 1))
        assertEquals("", ProtoWire.text(fields, 1))
    }

    @Test
    fun truncatedVarintThrows() {
        assertThrows(ProtoWire.WireException::class.java) { ProtoWire.read(byteArrayOf(0x08)) }
    }

    @Test
    fun truncatedMessageThrows() {
        assertThrows(ProtoWire.WireException::class.java) { ProtoWire.read(byteArrayOf(0x12, 0x05, 0x01)) }
    }

    @Test
    fun oversizedFieldNumberThrows() {
        // tag = 0x7FFFFFFFF → 字段号 0xFFFFFFFF > 0x1fffffff
        assertThrows(ProtoWire.WireException::class.java) {
            ProtoWire.read(byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f))
        }
    }

    @Test
    fun unsupportedWireTypeThrows() {
        // tag 0x03 = field0/wire3（START_GROUP，本实现按非法处理）
        assertThrows(ProtoWire.WireException::class.java) { ProtoWire.read(byteArrayOf(0x03)) }
    }

    @Test
    fun maxBytesThrows() {
        assertThrows(ProtoWire.WireException::class.java) { ProtoWire.read(ByteArray(ProtoWire.MAX_BYTES + 1)) }
    }

    @Test
    fun maxBytesBoundaryAccepted() {
        // 精确 2MB 边界：tag(1)+len(3)+payload = 4+payload = MAX_BYTES。
        val payload = ByteArray(ProtoWire.MAX_BYTES - 4)
        payload[payload.size - 1] = 0x2a
        val raw = ProtoWire.Writer().message(1, payload).bytes()
        assertEquals(ProtoWire.MAX_BYTES, raw.size)
        val fields = ProtoWire.read(raw)
        assertEquals(1, fields.size)
        assertEquals(payload.size, fields[0].bytes.size)
        assertEquals(0x2a, fields[0].bytes[fields[0].bytes.size - 1].toInt())
        assertTrue(raw.size <= ProtoWire.MAX_BYTES)
    }

    @Test
    fun overMaxBytesFieldRejected() {
        // 单条 length-delimited 超出剩余字节 → 拒绝。
        assertThrows(ProtoWire.WireException::class.java) { ProtoWire.read(byteArrayOf(0x12, 0x7f)) }
    }
}
