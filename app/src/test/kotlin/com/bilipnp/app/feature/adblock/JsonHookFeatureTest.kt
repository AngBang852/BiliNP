package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.io.Writer
import java.lang.reflect.Method
import java.lang.reflect.Type
import java.util.Arrays

/**
 * [JsonHookFeature.isJsonParseEntry] 的 JVM 单测：
 * fastjson 钩面选择逻辑 —— 只收 static parse/parseObject(String, …)，
 * IO 面（OutputStream/Writer）与非 String 首参一律排除。
 */
class JsonHookFeatureTest {

    @Suppress("unused", "UNUSED_PARAMETER")
    private class Fixture {
        // 应命中的形态（四参重载与 fastjson parse(String,Type,int,Feature[]) 同名——真实入口名就是 parse）
        fun companionLike() {}
        companion object {
            @JvmStatic fun parse(s: String): Any? = s
            @JvmStatic fun parse(s: String, t: Type, i: Int, f: Array<String>): Any? = s
            @JvmStatic fun parseObject(s: String, c: Class<*>): Any? = s
            // 应排除的形态
            @JvmStatic fun parseObjectToStream(s: String, out: OutputStream): Any? = s
            @JvmStatic fun parseFromStream(input: java.io.InputStream): Any? = input
            @JvmStatic fun write(s: String, w: Writer): Any? = s
            @JvmStatic fun toJSONString(o: Any?): String = ""
        }
        // 非 static 实例方法必须排除（改名避开 companion @JvmStatic 的 JVM 签名冲突）
        fun instanceParse(s: String): Any? = s
    }

    private fun named(name: String, vararg params: Class<*>): Method =
        Fixture::class.java.declaredMethods.first {
            it.name == name && Arrays.equals(it.parameterTypes, params)
        }

    @Test
    fun `static parse string entries are selected`() {
        assertTrue(named("parse", String::class.java).let(JsonHookFeature::isJsonParseEntry))
        assertTrue(
            named(
                "parse",
                String::class.java,
                Type::class.java,
                Integer.TYPE,
                Array<String>::class.java,
            ).let(JsonHookFeature::isJsonParseEntry),
        )
        assertTrue(named("parseObject", String::class.java, Class::class.java).let(JsonHookFeature::isJsonParseEntry))
    }

    @Test
    fun `io surfaces and non-string entries are excluded`() {
        assertFalse(named("parseObjectToStream", String::class.java, OutputStream::class.java).let(JsonHookFeature::isJsonParseEntry))
        assertFalse(named("parseFromStream", java.io.InputStream::class.java).let(JsonHookFeature::isJsonParseEntry))
        assertFalse(named("write", String::class.java, Writer::class.java).let(JsonHookFeature::isJsonParseEntry))
        assertFalse(named("toJSONString", Any::class.java).let(JsonHookFeature::isJsonParseEntry))
    }

    @Test
    fun `instance methods are excluded`() {
        val m = named("instanceParse", String::class.java)
        assertFalse(JsonHookFeature.isJsonParseEntry(m))
    }

    // ---- 首页标签净化（7.4.0 TabResponse 实装，批1 MISSED 改判落地） ----------

    @Test
    fun `parseHiddenTabs splits trims and dedupes`() {
        assertEquals(
            setOf("tab.shop", "tab.cheese"),
            JsonHookFeature.parseHiddenTabs("tab.shop\n tab.cheese ，tab.shop\n"),
        )
        assertEquals(setOf("a", "b"), JsonHookFeature.parseHiddenTabs("a,,\n,b"))
        assertEquals(emptySet<String>(), JsonHookFeature.parseHiddenTabs(" \n，"))
        assertEquals(emptySet<String>(), JsonHookFeature.parseHiddenTabs(null))
    }

    @Test
    fun `home tab drop requires tabId in hidden set`() {
        val hidden = setOf("tab.shop")
        assertTrue(JsonHookFeature.shouldDropHomeTab("tab.shop", hidden))
        assertFalse(JsonHookFeature.shouldDropHomeTab("tab.home", hidden))
        assertFalse(JsonHookFeature.shouldDropHomeTab(null, hidden))
        assertFalse(JsonHookFeature.shouldDropHomeTab("tab.shop", emptySet()))
    }

    @Test
    fun `game center tab matches uri prefix only`() {
        assertTrue(JsonHookFeature.isGameCenterTab("bilibili://game_center/home?from=tab"))
        assertFalse(JsonHookFeature.isGameCenterTab("bilibili://pgc/home"))
        assertFalse(JsonHookFeature.isGameCenterTab(null))
        assertFalse(JsonHookFeature.isGameCenterTab("x://game_center/home"))
    }

    @Test
    fun `tab response anchors match 740 classes9 shapes`() {
        assertEquals(
            "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse",
            JsonHookFeature.TAB_RESPONSE,
        )
        assertEquals("bilibili://game_center/home", JsonHookFeature.GAME_URI_PREFIX)
    }

    // ---- 底栏 tab 角标清零（净化红点的底栏维度，2026-10-21） --------------------

    /** 与宿主 `MainResourceManager$Tab` / `$RedDot` 同形的假类（public 字段名逐字对齐）。 */
    class FakeRedDot(@JvmField var number: Int, @JvmField var type: Int)

    class FakeTab {
        @JvmField var tabId: String = "tab.follow"
        @JvmField var redDot: FakeRedDot? = FakeRedDot(9, 1)
        @JvmField var uri: String = "bilibili://following"
    }

    @Test
    fun `bottom tab redDot is nulled for every tab`() {
        val tabs = listOf(FakeTab(), FakeTab(), null, FakeTab())
        assertEquals(3, JsonHookFeature.clearBottomTabRedDots(tabs))
        assertTrue(tabs.filterNotNull().all { it.redDot == null })
    }

    @Test
    fun `bottom tab redDot clear is a no-op when already null`() {
        val tab = FakeTab().apply { redDot = null }
        assertEquals(0, JsonHookFeature.clearBottomTabRedDots(listOf(tab, null)))
        assertNull(tab.redDot)
    }

    @Test
    fun `bottom tab redDot clear tolerates foreign beans`() {
        // 没有 redDot 字段的对象 = 跳过，不抛（宁漏勿误杀）
        assertEquals(0, JsonHookFeature.clearBottomTabRedDots(listOf(Any())))
    }
}
