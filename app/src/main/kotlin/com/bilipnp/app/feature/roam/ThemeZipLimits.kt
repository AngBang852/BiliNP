package com.bilipnp.app.feature.roam

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Hard limits for reading a single decompressed ZIP entry before parsing metadata. */
internal object ThemeZipLimits {

    /** Theme metadata is normally a few KiB. Never call readBytes() on an untrusted entry. */
    const val MAX_META_BYTES = 256L * 1024

    class EntryTooLargeException(limit: Long) : IOException("entry exceeds $limit bytes")

    @Throws(IOException::class)
    fun readEntryCapped(input: InputStream, limit: Long): ByteArray {
        require(limit > 0L) { "limit must be positive" }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > limit) throw EntryTooLargeException(limit)
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
