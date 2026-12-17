package com.bilipnp.app.core.util

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * 外部输入（网络响应、用户选择的文件、主题资源）的带上限读写工具。
 *
 * 这些输入来自服务器、用户文件或装扮包，长度不可信；直接 copyTo/readBytes
 * 会让超大响应占满内存或磁盘。调用方按场景传入明确上限。
 */
internal object SafeIo {

    private const val BUFFER_SIZE = 64 * 1024

    fun readBytesCapped(input: InputStream, maxBytes: Long): ByteArray {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > maxBytes - total) throw IOException("content exceeds limit: $maxBytes bytes")
            total += n
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun copyCapped(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > maxBytes - total) throw IOException("content exceeds limit: $maxBytes bytes")
            total += n
            output.write(buf, 0, n)
        }
        return total
    }
}
