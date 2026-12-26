package com.bilipnp.app.feature.roam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ThemeZipLimitsTest {

    @Test
    fun acceptsMetadataAtLimit() {
        val raw = ByteArray(64) { it.toByte() }
        assertArrayEquals(raw, ThemeZipLimits.readEntryCapped(ByteArrayInputStream(raw), raw.size.toLong()))
    }

    @Test
    fun rejectsMetadataOverLimitBeforeMaterializingIt() {
        val raw = ByteArray((ThemeZipLimits.MAX_META_BYTES + 1L).toInt()) { 0x41 }
        assertThrows(IOException::class.java) {
            ThemeZipLimits.readEntryCapped(ByteArrayInputStream(raw), ThemeZipLimits.MAX_META_BYTES)
        }
    }

    @Test
    fun rejectsSmallCompressedZipEntryThatExpandsPastMetadataLimit() {
        val packed = ByteArrayOutputStream()
        ZipOutputStream(packed).use { zip ->
            zip.putNextEntry(ZipEntry("_bilipnp.json"))
            val chunk = ByteArray(16 * 1024) { 0x41 }
            repeat(64) { zip.write(chunk) } // 1 MiB of zeros/ASCII compresses to a few KiB.
            zip.closeEntry()
        }
        ZipInputStream(ByteArrayInputStream(packed.toByteArray())).use { zip ->
            val entry = zip.nextEntry
            assertArrayEquals("_bilipnp.json".toByteArray(), entry.name.toByteArray())
            assertThrows(IOException::class.java) {
                ThemeZipLimits.readEntryCapped(zip, ThemeZipLimits.MAX_META_BYTES)
            }
        }
    }
}
