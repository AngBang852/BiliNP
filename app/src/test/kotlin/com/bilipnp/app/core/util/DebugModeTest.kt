package com.bilipnp.app.core.util

import com.bilipnp.app.core.config.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「调试模式」总闸（2026-12-16）的回归测试。
 *
 * 设计要点：
 * 1. 默认关 —— 关掉只停调试设施，INFO/WARN/ERROR 基础日志照常；
 * 2. 一个开关统管（DebugMode.on），[Logger.d] 只在打开时输出；
 * 3. `maint.debug` 在白名单里、在默认值表里、默认 false。
 *
 * 纯 JVM 可跑的原因：关闭状态下 `Logger.d` 在入口直接返回，不碰 android.util.Log。
 */
class DebugModeTest {

    private var original = false

    @Before
    fun snapshot() {
        original = DebugMode.on
    }

    @After
    fun restore() {
        DebugMode.set(original)
    }

    @Test
    fun `debug mode is off by default`() {
        DebugMode.set(false)
        assertFalse(DebugMode.on)
        // 关闭态下 d() 必须在入口返回，不能走到 android.util.Log。
        Logger.d("anchor", "id=test via=cache")
    }

    @Test
    fun `set toggles the master gate`() {
        DebugMode.set(false)
        assertFalse(DebugMode.on)
        DebugMode.set(true)
        assertTrue(DebugMode.on)
        DebugMode.set(false)
        assertFalse(DebugMode.on)
    }

    @Test
    fun `maint debug key is whitelisted and defaults off`() {
        val key = Prefs.K_MAINT_DEBUG
        assertEquals("maint.debug", key)
        assertTrue("K_MAINT_DEBUG 必须在 KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(key))
        assertTrue("K_MAINT_DEBUG 必须过 isAllowedKey", Prefs.isAllowedKey(key))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少 K_MAINT_DEBUG", defaults.containsKey(key))
        assertEquals("调试模式默认必须关", false, defaults[key])
    }
}
