package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FavSubscribePolicyTest {

    @Test
    fun anchorsAreVerbatim() {
        assertEquals(118, FavSubscribePolicy.SITE)
        assertEquals("roam.no_auto_subscribe", FavSubscribePolicy.KEY)
        assertEquals("/x/v2/fav/video/add", FavSubscribePolicy.PATH_FAV_ADD)
        assertEquals("subscribe", FavSubscribePolicy.FIELD)
        assertEquals("0", FavSubscribePolicy.OFF_VALUE)
        assertTrue(FavSubscribePolicy.SIG.contains("no_auto_subscribe"))
    }

    @Test
    fun versionNoteAdmitsHalfImplementation() {
        val note = FavSubscribePolicy.versionNote()
        assertTrue(note, note.contains("shouldAutoSubscribe"))
        assertTrue(note, note.contains("编译期"))
        assertTrue(note, note.contains("subscribe"))
        assertTrue(note, note.contains("只覆盖"))
    }

    @Test
    fun favAddPathIsMatchedBySubstring() {
        assertTrue(FavSubscribePolicy.isFavAdd("/x/v2/fav/video/add"))
        assertTrue(FavSubscribePolicy.isFavAdd("/x/v2/fav/video/add?x=1"))
        // 反例必须真的不含子串
        assertFalse(FavSubscribePolicy.isFavAdd("/x/v2/fav/video/list"))
        assertFalse(FavSubscribePolicy.isFavAdd("/x/v2/fav/folder/add"))
        assertFalse(FavSubscribePolicy.isFavAdd(null))
    }

    @Test
    fun formBodySubscribeIsZeroed() {
        assertEquals(
            "aid=1&subscribe=0&csrf=abc",
            FavSubscribePolicy.rewrite("aid=1&subscribe=1&csrf=abc"),
        )
        // 落在末尾也认
        assertEquals("aid=1&subscribe=0", FavSubscribePolicy.rewrite("aid=1&subscribe=1"))
        // 其它字段原样保留（含相似名）
        assertEquals(
            "aid=1&subscribe=0&subscribe_source=2",
            FavSubscribePolicy.rewrite("aid=1&subscribe=1&subscribe_source=2"),
        )
    }

    @Test
    fun alreadyOffOrAbsentIsNotRewritten() {
        assertNull(FavSubscribePolicy.rewrite("aid=1&subscribe=0"))
        assertNull(FavSubscribePolicy.rewrite("aid=1&csrf=abc"))
        assertNull(FavSubscribePolicy.rewrite(""))
        assertNull(FavSubscribePolicy.rewrite(null))
    }

    @Test
    fun jsonBodySubscribeIsZeroed() {
        assertEquals(
            """{"aid":1,"subscribe":0}""",
            FavSubscribePolicy.rewrite("""{"aid":1,"subscribe":1}"""),
        )
        // 字符串形态
        assertEquals(
            """{"aid":1,"subscribe":0}""",
            FavSubscribePolicy.rewrite("""{"aid":1,"subscribe":"1"}"""),
        )
        assertNull(FavSubscribePolicy.rewrite("""{"aid":1,"subscribe":0}"""))
        assertNull(FavSubscribePolicy.rewrite("""{"aid":1}"""))
    }

    @Test
    fun hasFieldDetectsBothShapes() {
        assertTrue(FavSubscribePolicy.hasField("aid=1&subscribe=1"))
        assertTrue(FavSubscribePolicy.hasField("""{"subscribe":1}"""))
        assertFalse(FavSubscribePolicy.hasField("aid=1"))
        assertFalse(FavSubscribePolicy.hasField(null))
    }

    @Test
    fun keysAreWhitelistedWithDefaults() {
        for (key in FavSubscribePolicy.KEYS) {
            assertTrue(key, Prefs.KEY_WHITELIST.contains(key))
        }
        assertTrue(FavSubscribePolicy.KEY.startsWith("roam."))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(false, defaults[FavSubscribePolicy.KEY])
    }

    @Test
    fun describeTellsRewrite() {
        assertEquals("off", FavSubscribePolicy.describe(false))
        assertTrue(FavSubscribePolicy.describe(true).contains("subscribe"))
    }
}
