package com.bilipnp.app.core.resolve

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次6 · E 区「清除 hook 缓存」的可判定部分。
 *
 * 这里**不**测 [HookCache.clear]（要 Context 与宿主进程内登记表），只测两件真会
 * 出错的事：① 从目录清单里挑 native 缓存的名字规则；② 删除的计数语义
 * （不存在 ≠ 失败）。两者都能在临时目录里如实复现。
 */
class HookCacheTest {

    @Test
    fun nativeCacheNames_keepsOnlyOwnNativeLibsAndSorts() {
        val names = listOf(
            "libdexkit-armeabi-v7a.so",
            "libdexkit-arm64-v8a.so",
            "libdexkit-x86_64.so",
            "libdexkit-x86.so.bak",
            "libdexkit-.txt",
            "other.so",
            "dexkit",
        )
        assertEquals(
            listOf(
                "libdexkit-arm64-v8a.so",
                "libdexkit-armeabi-v7a.so",
                "libdexkit-x86_64.so",
            ),
            HookCache.nativeCacheNames(names),
        )
        assertTrue(HookCache.nativeCacheNames(emptyList()).isEmpty())
    }

    @Test
    fun purge_deletesExistingFilesAndCountsBytes() {
        val dir = Files.createTempDirectory("bilipnp-hookcache").toFile()
        try {
            val a = File(dir, "libdexkit-arm64-v8a.so").apply { writeBytes(ByteArray(2048)) }
            val b = File(dir, "libdexkit-armeabi-v7a.so").apply { writeBytes(ByteArray(1024)) }

            val r = HookCache.purge(listOf(a, b))

            assertEquals(2, r.files)
            assertEquals(3072L, r.bytes)
            assertEquals(0, r.failures)
            assertFalse(a.exists())
            assertFalse(b.exists())
        } finally {
            dir.delete()
        }
    }

    @Test
    fun purge_ignoresMissingFiles() {
        val dir = Files.createTempDirectory("bilipnp-hookcache").toFile()
        try {
            val r = HookCache.purge(listOf(File(dir, "libdexkit-x86.so")))
            // 文件本来就不存在：既不算清除成功，也不算失败（否则每次冷启动都报错）
            assertEquals(0, r.files)
            assertEquals(0L, r.bytes)
            assertEquals(0, r.failures)
        } finally {
            dir.delete()
        }
    }

    @Test
    fun purge_countsUndeletableAsFailure() {
        val dir = Files.createTempDirectory("bilipnp-hookcache").toFile()
        val sub = File(dir, "libdexkit-x86.so")
        try {
            sub.mkdirs()
            File(sub, "child").writeBytes(ByteArray(1))

            val r = HookCache.purge(listOf(sub))

            assertEquals(0, r.files)
            assertEquals(1, r.failures)
            assertTrue(sub.exists())
        } finally {
            File(sub, "child").delete()
            sub.delete()
            dir.delete()
        }
    }

    @Test
    fun describe_reportsFailuresAndBridgeWhenPresent() {
        val s = HookCache.describe(HookCache.Result(HookCache.PurgeResult(2, 2048, 1), 7, true))
        assertTrue(s.contains("native 缓存 2 个（2 KB）"))
        assertTrue(s.contains("1 个删除失败"))
        assertTrue(s.contains("装钩登记 7 条已复位"))
        assertTrue(s.contains("DexKit 查询缓存已清"))
        assertTrue(s.endsWith("重启哔哩哔哩后重新扫描锚点"))
    }

    @Test
    fun describe_omitsZeroFailureAndBridge() {
        val s = HookCache.describe(HookCache.Result(HookCache.PurgeResult(0, 0, 0), 0, false))
        assertFalse(s.contains("删除失败"))
        assertFalse(s.contains("DexKit"))
        assertTrue(s.contains("native 缓存 0 个（0 KB）"))
    }

    @Test
    fun describe_reportsAnchorCacheWhenCleared() {
        val s = HookCache.describe(
            HookCache.Result(HookCache.PurgeResult(0, 0, 0), 0, cacheBridgeCleared = false, anchorsCleared = true),
        )
        assertTrue(s.contains("锚点缓存已清"))
    }
}
