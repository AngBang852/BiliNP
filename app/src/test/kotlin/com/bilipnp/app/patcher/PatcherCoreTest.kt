package com.bilipnp.app.patcher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 免 root 打包核心（纯 JVM）单测：
 *   · ApkZipWriter：重名条目保留 + STORED 对齐（APK 重打包的两个硬前提）
 *   · SelfSignedKeystore：首次生成 / 二次复用 / 自检
 *   · ApkInjector.nextDexNames：接在宿主现有 dex 之后
 */
class PatcherCoreTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory("bilipnp-$prefix").toFile()

    private fun crc32(data: ByteArray): Long {
        val c = CRC32()
        c.update(data)
        return c.value
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun indexOfLocalHeader(b: ByteArray, from: Int): Int {
        for (i in from until b.size - 4) {
            if (b[i].toInt() == 0x50 && b[i + 1].toInt() == 0x4B &&
                b[i + 2].toInt() == 0x03 && b[i + 3].toInt() == 0x04
            ) return i
        }
        return -1
    }

    @Test
    fun zipWriterKeepsDuplicateNamesAndAlignsStoredEntries() {
        val dir = tempDir("zip")
        try {
            val out = File(dir, "t.apk")
            val w = ApkZipWriter(out)
            val first = "first".toByteArray()
            val second = "second".toByteArray()
            w.putStored("dup.txt", crc32(first), first.size.toLong(), 1, ByteArrayInputStream(first))
            w.putStored("dup.txt", crc32(second), second.size.toLong(), 1, ByteArrayInputStream(second))
            val so = ByteArray(123) { 7 }
            w.putStored(
                "lib/arm64-v8a/libx.so", crc32(so), so.size.toLong(), 4096, ByteArrayInputStream(so),
            )
            w.close()

            val names = ArrayList<String>()
            val contents = ArrayList<ByteArray>()
            ZipInputStream(out.inputStream()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    names += e.name
                    contents += zin.readBytes()
                }
            }
            assertEquals(listOf("dup.txt", "dup.txt", "lib/arm64-v8a/libx.so"), names)
            assertArrayEquals(first, contents[0])
            assertArrayEquals(second, contents[1])
            assertArrayEquals(so, contents[2])

            // .so 的 local header 数据起始偏移必须 4096 对齐（Android 11+ 安装/加载硬要求）。
            val bytes = out.readBytes()
            var pos = 0
            var foundSo = false
            while (true) {
                val i = indexOfLocalHeader(bytes, pos)
                if (i < 0) break
                val nameLen = le16(bytes, i + 26)
                val extraLen = le16(bytes, i + 28)
                val name = String(bytes, i + 30, nameLen, Charsets.UTF_8)
                val dataStart = i + 30 + nameLen + extraLen
                if (name.endsWith(".so")) {
                    assertEquals(0, dataStart % 4096)
                    foundSo = true
                }
                pos = i + 4
            }
            assertTrue("local header for .so not found", foundSo)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun selfSignedKeystoreIsCreatedReusedAndLoadable() {
        val dir = tempDir("ks")
        try {
            val a = SelfSignedKeystore.obtain(dir)
            assertTrue(a.keystore.isFile)
            assertTrue(a.keystore.length() > 0)
            assertEquals(SelfSignedKeystore.ALIAS, a.alias)
            SelfSignedKeystore.loadIdentity(a)
            val certSha = SelfSignedKeystore.certificateSha256OrNull(dir)
            assertTrue(certSha != null && Regex("[0-9a-f]{64}").matches(certSha))

            val b = SelfSignedKeystore.obtain(dir)
            assertEquals(a.keystore.absolutePath, b.keystore.absolutePath)
            assertEquals(a.storePass, b.storePass)
            SelfSignedKeystore.loadIdentity(b)

            // 已有身份损坏必须显式失败，不能静默换钥把旧补丁版变成不可覆盖升级。
            val pass = File(a.keystore.parentFile, SelfSignedKeystore.PASS_NAME)
            val originalKeystore = a.keystore.readBytes()
            pass.writeText("corrupted-for-test")
            assertThrows(java.io.IOException::class.java) { SelfSignedKeystore.obtain(dir) }
            assertArrayEquals(originalKeystore, a.keystore.readBytes())
            assertEquals("corrupted-for-test", pass.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nextDexNamesContinueAfterHighestExistingDex() {
        val dir = tempDir("dex")
        try {
            val apk = File(dir, "fake.apk")
            ZipOutputStream(apk.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("classes.dex")); z.write(1); z.closeEntry()
                z.putNextEntry(ZipEntry("classes2.dex")); z.write(1); z.closeEntry()
                z.putNextEntry(ZipEntry("classes5.dex")); z.write(1); z.closeEntry()
                z.putNextEntry(ZipEntry("assets/classes9.dex")); z.write(1); z.closeEntry()
            }
            assertEquals(
                listOf("classes6.dex", "classes7.dex", "classes8.dex"),
                ApkInjector.nextDexNames(apk, 3),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
