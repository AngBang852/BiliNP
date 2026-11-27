package com.bilipnp.app.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「多选集合」键的**存储约定**回归测试。
 *
 * 背景（2026-10-16 round 8 审查发现，属本模块自己的真 bug）：
 * `Prefs.write(key, value)` 的 `when (value)` 只认 Boolean/String/Int/Long，
 * 而 [Prefs.withinDomain] 却**放行** `Set<*>` —— 于是 `putLocal(key, setOf(...))`
 * 落进 `else -> return false`，**静默失败、一个字节都不写**。
 * `applyBatch` / `coerce` 有同样的洞。
 *
 * 当时新加的 `K_ADBLOCK_SEARCH_TYPES` / `K_ADBLOCK_SEARCH_PURIFY_TYPES` 正好是
 * 全库仅有的两个 `Set` 类型默认值键 ⇒「按类型净化搜索结果」「净化搜索页面」
 * 勾了永远存不进去、功能永远开不起来（开关视觉上照翻，因为它 `setPersistent(false)`）。
 *
 * 现行约定：**集合类键一律存换行分隔的 String**——
 * [Prefs.putTokenSet] 编码（`joinToString("\n")`）、[Prefs.parseTokens] 解码。
 * 与 `roam.mine.hide` / `roam.hide_bottom_items` / `TextListAction` / `BottomBarPolicy`
 * 的既有口径一致。本测试把这条约定钉住，防止有人再往 DEFAULTS 里塞集合。
 */
class PrefsTokenSetTest {

    // ---------------- 解码侧：parseTokens ----------------

    @Test
    fun `parseTokens returns empty set for null blank and separator-only input`() {
        assertEquals(emptySet<String>(), Prefs.parseTokens(null))
        assertEquals(emptySet<String>(), Prefs.parseTokens(""))
        assertEquals(emptySet<String>(), Prefs.parseTokens("   "))
        assertEquals(emptySet<String>(), Prefs.parseTokens(","))
        assertEquals(emptySet<String>(), Prefs.parseTokens("\n,\n , ,"))
    }

    @Test
    fun `parseTokens splits on newline and comma and trims each token`() {
        assertEquals(setOf("a"), Prefs.parseTokens("a"))
        assertEquals(setOf("a", "b"), Prefs.parseTokens("a\nb"))
        assertEquals(setOf("a", "b"), Prefs.parseTokens("a,b"))
        assertEquals(setOf("a", "b", "c"), Prefs.parseTokens("a\nb,c"))
        assertEquals(setOf("a", "b"), Prefs.parseTokens("  a  ,  b  "))
        // 空段落直接跳过，不产生空 token
        assertEquals(setOf("a", "b"), Prefs.parseTokens("a\n\n,\nb"))
    }

    @Test
    fun `parseTokens de-duplicates and preserves first-seen order`() {
        assertEquals(setOf("a", "b"), Prefs.parseTokens("a\nb\na\n,b"))
        // LinkedHashSet ⇒ 迭代顺序即首次出现顺序（菜单摘要依赖它稳定）
        assertEquals(listOf("words", "trending"), Prefs.parseTokens("words\ntrending").toList())
    }

    @Test
    fun `parseTokens round-trips the putTokenSet encoding`() {
        // putTokenSet 的编码就是 joinToString("\n")；这里用同一编码验证解码闭环。
        val tokens = setOf("words", "trending", "recommend")
        val encoded = tokens.joinToString("\n")
        assertEquals(tokens, Prefs.parseTokens(encoded))
        // 空集合编码成空串，解码仍是空集（不是 setOf("")）
        assertEquals(emptySet<String>(), Prefs.parseTokens(emptySet<String>().joinToString("\n")))
    }

    // ---------------- 读取侧：tokenSet ----------------

    @Test
    fun `tokenSet falls back to the domain default when the store is unavailable`() {
        // JVM 单测里 SharedPreferences 未初始化，string() 回落到默认值 "" ⇒ 空集。
        // 这条同时钉住「默认值必须是 String」——若 DEFAULTS 里是 Set，string() 拿不到它，
        // 行为会与真机上不一致。
        assertEquals(emptySet<String>(), Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES))
        assertEquals(emptySet<String>(), Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES))
    }

    @Test
    fun `putTokenSet never throws and reports the write result`() {
        // 真机上这里会返回 true；JVM 单测里 sp == null ⇒ write() 提前 return false。
        // 断言点不是具体布尔值，而是「不抛异常且返回 Boolean」（防回归成崩溃）。
        val ok: Boolean = Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES, setOf("words", "trending"))
        assertFalse("JVM 单测无 SharedPreferences，写入应安全失败而不是抛异常", ok)
    }

    // ---------------- 结构性守卫：DEFAULTS 里不许有集合 ----------------

    @Test
    fun `no DEFAULTS entry stores a collection`() {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 应包含全部默认值（现状 >150 条）", defaults.size > 150)

        val offenders = defaults.filterValues { it is Collection<*> }.keys.sorted()
        assertEquals(
            "这些默认值是集合，但 Prefs.write/applyBatch/coerce 都只认四类标量 ⇒ " +
                "用户永远存不进配置、导入也会被拒。集合类键请存 String（putTokenSet / parseTokens）。",
            emptyList<String>(),
            offenders,
        )

        // 本次 bug 的现场：两个搜索净化键的默认值必须是 String（空串 = 全不勾）
        listOf(Prefs.K_ADBLOCK_SEARCH_TYPES, Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES).forEach { key ->
            val v = defaults[key]
            assertTrue("$key 应是 String 默认值，实际 ${v?.javaClass?.name}", v is String)
            assertEquals("$key 默认应为空串（= 不勾任何项）", "", v)
        }
    }
}
