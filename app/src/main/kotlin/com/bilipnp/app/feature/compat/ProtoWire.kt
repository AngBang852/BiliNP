package com.bilipnp.app.feature.compat

/**
 * 极简 protobuf wire 编解码（源自 bili-part-fix `ProtoWire` 的独立移植）。
 *
 * 只覆盖 wire type 0/1/2/5 的读取与 varint/length-delimited 的写入，
 * 目的不是替换宿主的完整 protobuf 栈，而是为「PlayViewUnite 手拼请求」
 * 提供一个零依赖的编解码层。字段序按首次出现保留，重复字段依次展开。
 */
internal object ProtoWire {

    /** 单条 wire 字段：字段号、wire 类型、varint 值、length-delimited 字节。 */
    internal class Field internal constructor(
        internal val number: Int,
        internal val wire: Int,
        internal val value: Long,
        internal val bytes: ByteArray,
    )

    internal const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_FIELD_NUMBER = 0x1fffffff
    private const val MAX_FIELDS = 8192

    internal class WireException(message: String) : IllegalArgumentException(message)

    /** 读取完整字段序列；任何畸形输入（截断/超长字段号/超限条数）直接抛错。 */
    fun read(raw: ByteArray): List<Field> {
        if (raw.size > MAX_BYTES) throw WireException("payload exceeds MAX_BYTES")
        val fields = ArrayList<Field>()
        var pos = 0
        while (pos < raw.size) {
            val (tag, next) = readVarint(raw, pos)
            val number = (tag ushr 3).toInt()
            val wire = (tag and 0x7).toInt()
            if (tag ushr 3 > MAX_FIELD_NUMBER || number <= 0 || number > MAX_FIELD_NUMBER) {
                throw WireException("invalid field number $number")
            }
            if (fields.size >= MAX_FIELDS) throw WireException("too many fields")
            pos = next
            when (wire) {
                0 -> {
                    val (value, after) = readVarint(raw, pos)
                    fields.add(Field(number, wire, value, ByteArray(0)))
                    pos = after
                }
                2 -> {
                    val (len, after) = readVarint(raw, pos)
                    if (len > raw.size - after) throw WireException("truncated length-delimited field")
                    val bytes = raw.copyOfRange(after, after + len.toInt())
                    fields.add(Field(number, wire, 0L, bytes))
                    pos = after + len.toInt()
                }
                1 -> {
                    if (raw.size - pos < 8) throw WireException("truncated fixed64")
                    fields.add(Field(number, wire, 0L, raw.copyOfRange(pos, pos + 8)))
                    pos += 8
                }
                5 -> {
                    if (raw.size - pos < 4) throw WireException("truncated fixed32")
                    fields.add(Field(number, wire, 0L, raw.copyOfRange(pos, pos + 4)))
                    pos += 4
                }
                else -> throw WireException("unsupported wire type $wire")
            }
        }
        return fields
    }

    /** 首个指定字段的嵌套字节（wire 2），缺失返回空数组。 */
    fun message(fields: List<Field>, number: Int): ByteArray =
        fields.firstOrNull { it.number == number && it.wire == 2 }?.bytes ?: ByteArray(0)

    /** 首个指定字段的 varint 值（wire 0），缺失返回 0。 */
    fun number(fields: List<Field>, number: Int): Long =
        fields.firstOrNull { it.number == number && it.wire == 0 }?.value ?: 0L

    /** 首个指定字段的 UTF-8 文本（wire 2），缺失返回空串。 */
    fun text(fields: List<Field>, number: Int): String =
        String(message(fields, number), Charsets.UTF_8)

    /** 累加式 writer；字段按调用顺序写出。 */
    internal class Writer {
        private val out = java.io.ByteArrayOutputStream()

        fun number(field: Int, value: Long): Writer {
            writeVarint((field.toLong() shl 3))
            writeVarint(value)
            return this
        }

        fun message(field: Int, payload: ByteArray): Writer {
            writeVarint((field.toLong() shl 3) or 2L)
            writeVarint(payload.size.toLong())
            out.write(payload)
            return this
        }

        fun text(field: Int, value: String): Writer = message(field, value.toByteArray(Charsets.UTF_8))

        fun bytes(): ByteArray = out.toByteArray()

        private fun writeVarint(value: Long) {
            var v = value
            while (v and 0x7f.inv() != 0L) {
                out.write(((v and 0x7f) or 0x80L).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
    }

    private fun readVarint(raw: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var pos = start
        while (true) {
            if (pos >= raw.size) throw WireException("truncated varint")
            val b = raw[pos].toInt() and 0x7f
            if (shift == 63 && b > 1) throw WireException("varint overflow")
            value = value or (b.toLong() shl shift)
            if (raw[pos].toInt() and 0x80 == 0) return value to pos + 1
            pos++
            shift += 7
            if (shift > 63) throw WireException("varint too long")
        }
    }
}
