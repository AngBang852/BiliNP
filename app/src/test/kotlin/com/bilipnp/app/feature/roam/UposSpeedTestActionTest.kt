package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「UPOS 服务器设置 / 测速」动作层的单测。
 *
 * 这里刻意**不打** `submitHost` 的成功分支：JVM 单测里 `Prefs.sp` 为 null，
 * `putLocal` 一律返回 false（见 `Prefs.putLocal`），所以「写成功」这条路只能在真机上验。
 * 能测的是：输入判定三态、探针聚合逻辑、文案与键名。
 */
class UposSpeedTestActionTest {

    // ---------------------------------------------------------------- 输入判定

    @Test
    fun `host verdict has three states`() {
        assertEquals(UposSpeedTestAction.Verdict.OFF, UposSpeedTestAction.hostVerdict(null))
        assertEquals(UposSpeedTestAction.Verdict.OFF, UposSpeedTestAction.hostVerdict(""))
        assertEquals(UposSpeedTestAction.Verdict.OFF, UposSpeedTestAction.hostVerdict("   "))
        assertEquals(UposSpeedTestAction.Verdict.OFF, UposSpeedTestAction.hostVerdict(UposPolicy.NON_UPOS))
        assertEquals(UposSpeedTestAction.Verdict.BAD, UposSpeedTestAction.hostVerdict("bad host"))
        assertEquals(UposSpeedTestAction.Verdict.BAD, UposSpeedTestAction.hostVerdict("no-dot"))
        assertEquals(
            UposSpeedTestAction.Verdict.OK,
            UposSpeedTestAction.hostVerdict("upos-sz-mirrorhw.bilivideo.com"),
        )
        assertEquals(
            UposSpeedTestAction.Verdict.OK,
            UposSpeedTestAction.hostVerdict("https://upos-sz-mirrorhw.bilivideo.com/a?x=1"),
        )
    }

    @Test
    fun `submit host reports bad input without touching prefs`() {
        assertEquals(UposSpeedTestAction.MSG_BAD_HOST, UposSpeedTestAction.submitHost("bad host"))
        assertEquals(UposSpeedTestAction.MSG_BAD_HOST, UposSpeedTestAction.submitHost("no-dot"))
    }

    @Test
    fun `submit host never claims success when the write is refused`() {
        // JVM 里 sp == null ⇒ putLocal 恒 false ⇒ 只能落到「保存失败」，绝不能回「已保存」
        val off = UposSpeedTestAction.submitHost("")
        val ok = UposSpeedTestAction.submitHost("upos-sz-mirrorhw.bilivideo.com")
        assertNotEquals(UposSpeedTestAction.MSG_SAVED_HOST, off)
        assertNotEquals(UposSpeedTestAction.MSG_SAVED_HOST, ok)
        assertNotEquals(UposSpeedTestAction.MSG_BAD_HOST, off)
        assertNotEquals(UposSpeedTestAction.MSG_BAD_HOST, ok)
    }

    // ---------------------------------------------------------------- 探针聚合

    @Test
    fun `measure takes the best of several samples`() {
        val samples = ArrayDeque(listOf(90L, 12L, 40L))
        assertEquals(12L, UposSpeedTestAction.measureWith("a.com", 3) { samples.removeFirst() })
    }

    @Test
    fun `measure ignores failed samples`() {
        val samples = ArrayDeque(listOf(-1L, 55L, -1L))
        assertEquals(55L, UposSpeedTestAction.measureWith("a.com", 3) { samples.removeFirst() })
    }

    @Test
    fun `measure returns minus one when everything fails`() {
        assertEquals(-1L, UposSpeedTestAction.measureWith("a.com", 2) { -1L })
    }

    @Test
    fun `measure refuses degenerate input`() {
        assertEquals(-1L, UposSpeedTestAction.measureWith("", 2) { 1L })
        assertEquals(-1L, UposSpeedTestAction.measureWith("a.com", 0) { 1L })
        assertEquals(-1L, UposSpeedTestAction.measureWith("a.com", -3) { 1L })
    }

    @Test
    fun `measure asks the probe exactly once per attempt`() {
        var calls = 0
        UposSpeedTestAction.measureWith("a.com", 4) { calls++; 5L }
        assertEquals(4, calls)
    }

    // ---------------------------------------------------------------- 展示

    @Test
    fun `format ms marks timeouts`() {
        assertEquals("12ms", UposSpeedTestAction.formatMs(12L))
        assertEquals("0ms", UposSpeedTestAction.formatMs(0L))
        assertEquals(UposSpeedTestAction.MSG_TEST_TIMEOUT, UposSpeedTestAction.formatMs(-1L))
    }

    @Test
    fun `row text carries both label and host`() {
        val text = UposSpeedTestAction.rowText("hw（华为）", "upos-sz-mirrorhw.bilivideo.com", "12ms")
        assertTrue(text.contains("hw（华为）"))
        assertTrue(text.contains("upos-sz-mirrorhw.bilivideo.com"))
        assertTrue(text.endsWith("12ms"))
        assertFalse(UposSpeedTestAction.rowText("", "a.com", "9ms").startsWith("\n"))
    }

    @Test
    fun `speed hint states the local-only semantics`() {
        // ★ 2026-10-31 用户：「你这个是测的延迟应该还加上速度」——
        //   口径从「只测时延、不测带宽」扩成「时延 + 速度」。
        //   仍然保持：不代理、不发第三方接口、样本只用用户自己正在播的那条地址。
        assertTrue(UposSpeedTestAction.MSG_SPEED_HINT.contains("TCP"))
        assertTrue(UposSpeedTestAction.MSG_SPEED_HINT.contains("256KB"))
        assertEquals(443, UposSpeedTestAction.PORT)
        assertEquals(2, UposSpeedTestAction.ATTEMPTS)
        assertEquals(256 * 1024, UposSpeedTestAction.SPEED_SAMPLE_BYTES)
    }

    @Test
    fun `speed full encoding keeps latency and bandwidth`() {
        val entries = listOf(
            Triple("a.com", 34L, 8200L),
            Triple("b.com", 120L, 0L),
        )
        val raw = UposPolicy.encodeSpeedFull(entries)
        assertEquals("a.com=34|8200;b.com=120|0", raw)
        val back = UposPolicy.decodeSpeedFull(raw)
        assertEquals(2, back.size)
        assertEquals(Triple("a.com", 34L, 8200L), back[0])
        assertEquals(Triple("b.com", 120L, 0L), back[1])
        // 老格式（只有 ms）仍然能读，kbps 视为 0 —— 升级不清旧结果
        val legacy = UposPolicy.decodeSpeedFull("a.com=34")
        assertEquals(Triple("a.com", 34L, 0L), legacy[0])
    }

    @Test
    fun `result formatting shows bandwidth only when measured`() {
        assertEquals("34ms · 8.0Mbps", UposSpeedTestAction.formatResult(34L, 8200L))
        assertEquals("34ms · 900kbps", UposSpeedTestAction.formatResult(34L, 900L))
        assertEquals("34ms", UposSpeedTestAction.formatResult(34L, 0L))
        assertEquals(UposSpeedTestAction.MSG_TEST_TIMEOUT, UposSpeedTestAction.formatResult(-1L, 0L))
        assertEquals("—", UposSpeedTestAction.formatKbps(0L))
    }

    @Test
    fun `sample keeps path and query but never the authority`() {
        UposSample.clear()
        UposSample.remember("https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/1/2/a.m4s?deadline=123&os=abc")
        assertEquals("/upgcxcode/1/2/a.m4s?deadline=123&os=abc", UposSample.path())
        UposSample.clear()
        UposSample.remember("")
        assertEquals("", UposSample.path())
    }

    @Test
    fun `messages are distinct and non empty`() {
        val msgs = listOf(
            UposSpeedTestAction.TITLE_HOST, UposSpeedTestAction.TITLE_SPEED,
            UposSpeedTestAction.BUTTON_SAVE, UposSpeedTestAction.BUTTON_CLEAR,
            UposSpeedTestAction.BUTTON_CANCEL, UposSpeedTestAction.BUTTON_RETEST,
            UposSpeedTestAction.BUTTON_CLOSE, UposSpeedTestAction.HINT_HOST,
            UposSpeedTestAction.MSG_NO_ACTIVITY, UposSpeedTestAction.MSG_SAVE_FAILED,
            UposSpeedTestAction.MSG_BAD_HOST, UposSpeedTestAction.MSG_SAVED_HOST,
            UposSpeedTestAction.MSG_CLEARED, UposSpeedTestAction.MSG_TESTING,
            UposSpeedTestAction.MSG_TEST_DONE, UposSpeedTestAction.MSG_TEST_TIMEOUT,
            UposSpeedTestAction.MSG_BUSY, UposSpeedTestAction.MSG_ALL_TIMEOUT,
            UposSpeedTestAction.MSG_PICKED_PREFIX,
        )
        assertTrue(msgs.all { it.isNotBlank() })
        assertEquals(msgs.size, msgs.toSet().size)
    }

    // ---------------------------------------------------------------- 键名

    @Test
    fun `upos keys are whitelisted and defaulted`() {
        val keys = listOf(
            Prefs.K_ROAM_UPOS_HOST,
            Prefs.K_ROAM_UPOS_APPLY_ALL,
            Prefs.K_ROAM_UPOS_STABLE_CDN,
            Prefs.K_ROAM_UPOS_SPEED_RESULT,
        )
        assertEquals(listOf("roam.upos_host", "roam.upos_apply_all", "roam.upos_stable_cdn", "roam.upos_speed_result"), keys)
        assertTrue(keys.all { Prefs.KEY_WHITELIST.contains(it) })
        assertTrue(keys.all { Prefs.isAllowedKey(it) })
        assertEquals("", Prefs.string(Prefs.K_ROAM_UPOS_HOST))
        assertFalse(Prefs.bool(Prefs.K_ROAM_UPOS_APPLY_ALL))
        assertFalse(Prefs.bool(Prefs.K_ROAM_UPOS_STABLE_CDN))
        assertEquals("", Prefs.string(Prefs.K_ROAM_UPOS_SPEED_RESULT))
    }

    @Test
    fun `gate flag follows the switches`() {
        // 两个开关都关 ⇒ 不装钩（与 UposFeature.enabled 的口径一致：host 为空且稳定线路关）
        assertFalse(UposFeature.enabled())
    }
}
