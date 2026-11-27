package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `DownloadThreadPolicy` 的 JVM 单测（批次7 E 区「自定义同时缓存数」）。
 *
 * 只在纯逻辑层断言：区间收敛、默认回落、覆盖/去门槛的判定、文案与锚点常量。
 * 装钩行为（`n.b()` / `DownloadingActivity.J9`）在真机 logcat 验证，不在单测里做。
 */
class DownloadThreadPolicyTest {

    // 区间与合法性：上游数字选择器是 1..64，本模块照抄
    @Test
    fun `range matches upstream picker`() {
        assertEquals(1, DownloadThreadPolicy.MIN_COUNT)
        assertEquals(64, DownloadThreadPolicy.MAX_COUNT)
        assertEquals(1, DownloadThreadPolicy.DEFAULT_COUNT)
    }

    @Test
    fun `clamp keeps values inside range`() {
        assertEquals(1, DownloadThreadPolicy.clamp(0))
        assertEquals(1, DownloadThreadPolicy.clamp(-999))
        assertEquals(1, DownloadThreadPolicy.clamp(1))
        assertEquals(64, DownloadThreadPolicy.clamp(64))
        assertEquals(64, DownloadThreadPolicy.clamp(65))
        assertEquals(64, DownloadThreadPolicy.clamp(Int.MAX_VALUE))
    }

    @Test
    fun `isValid only accepts range`() {
        assertFalse(DownloadThreadPolicy.isValid(0))
        assertFalse(DownloadThreadPolicy.isValid(-1))
        assertTrue(DownloadThreadPolicy.isValid(1))
        assertTrue(DownloadThreadPolicy.isValid(3))
        assertTrue(DownloadThreadPolicy.isValid(64))
        assertFalse(DownloadThreadPolicy.isValid(65))
    }

    // 读配置：未设/非法一律回落 1（Prefs 未命中时 int() 给 Int.MIN_VALUE）
    @Test
    fun `storedCount falls back to default for missing or invalid`() {
        assertEquals(1, DownloadThreadPolicy.storedCount(Int.MIN_VALUE))
        assertEquals(1, DownloadThreadPolicy.storedCount(0))
        assertEquals(1, DownloadThreadPolicy.storedCount(999))
        assertEquals(1, DownloadThreadPolicy.storedCount(1))
        assertEquals(4, DownloadThreadPolicy.storedCount(4))
        assertEquals(64, DownloadThreadPolicy.storedCount(64))
    }

    @Test
    fun `label renders count with prefix and suffix`() {
        assertEquals("同时缓存 1 个", DownloadThreadPolicy.label(1))
        assertEquals("同时缓存 4 个", DownloadThreadPolicy.label(4))
        assertEquals("同时缓存 64 个", DownloadThreadPolicy.label(64))
        // 超范围先收敛再展示
        assertEquals("同时缓存 64 个", DownloadThreadPolicy.label(100))
    }

    @Test
    fun `beyondHostRange marks counts above host picker`() {
        assertFalse(DownloadThreadPolicy.beyondHostRange(1))
        assertFalse(DownloadThreadPolicy.beyondHostRange(2))
        assertFalse(DownloadThreadPolicy.beyondHostRange(3))
        assertTrue(DownloadThreadPolicy.beyondHostRange(4))
        assertTrue(DownloadThreadPolicy.beyondHostRange(64))
    }

    // 开关关闭时绝不掺和宿主：这是 BLOCKER-3 的核心约定
    @Test
    fun `override only when enabled and custom value above default`() {
        assertFalse(DownloadThreadPolicy.shouldOverrideHost(false, 8))
        assertFalse(DownloadThreadPolicy.shouldOverrideHost(false, 1))
        assertFalse(DownloadThreadPolicy.shouldOverrideHost(true, 1))
        assertFalse(DownloadThreadPolicy.shouldOverrideHost(true, 0))
        assertFalse(DownloadThreadPolicy.shouldOverrideHost(true, Int.MIN_VALUE))
        assertTrue(DownloadThreadPolicy.shouldOverrideHost(true, 2))
        assertTrue(DownloadThreadPolicy.shouldOverrideHost(true, 64))
    }

    @Test
    fun `vip gate bypass only when enabled`() {
        assertFalse(DownloadThreadPolicy.shouldBypassVipGate(false, 8))
        assertFalse(DownloadThreadPolicy.shouldBypassVipGate(false, 1))
        assertTrue(DownloadThreadPolicy.shouldBypassVipGate(true, 1))
        assertTrue(DownloadThreadPolicy.shouldBypassVipGate(true, 8))
        // 非法值按默认 1 处理，仍然算"开关已开"
        assertTrue(DownloadThreadPolicy.shouldBypassVipGate(true, Int.MIN_VALUE))
    }

    @Test
    fun `summary off mentions host range`() {
        val off = DownloadThreadPolicy.summary(false, 8)
        assertTrue(off.contains("1-3"))
        assertTrue(off.contains("大会员"))
    }

    @Test
    fun `summary on shows label and marks beyond host range`() {
        val inside = DownloadThreadPolicy.summary(true, 2)
        assertTrue(inside.contains("同时缓存 2 个"))
        assertFalse(inside.contains("超出宿主"))

        val beyond = DownloadThreadPolicy.summary(true, 8)
        assertTrue(beyond.contains("同时缓存 8 个"))
        assertTrue(beyond.contains("超出宿主"))
    }

    // 日志描述不落用户隐私（mid / prefs 名都不许出现）
    @Test
    fun `describe carries numbers but no private identifiers`() {
        val line = DownloadThreadPolicy.describe(true, 8, 1, 8)
        assertTrue(line.contains("enabled=true"))
        assertTrue(line.contains("stored=8"))
        assertTrue(line.contains("host=1"))
        assertTrue(line.contains("requested=8"))
        assertTrue(line.contains("override=true"))
        assertFalse(line.contains(DownloadThreadPolicy.HOST_PREFS_NAME_PREFIX))
        assertFalse(line.contains(DownloadThreadPolicy.HOST_PREFS_KEY))
    }

    // 锚点常量逐字锁定：这些值是 smali/jadx 实读出来的，改了就必须重新审计
    @Test
    fun `host anchors are pinned`() {
        assertEquals("com.bilibili.videodownloader.utils.n", DownloadThreadPolicy.HOST_CLASS)
        assertEquals("b", DownloadThreadPolicy.HOST_GETTER)
        assertEquals("d", DownloadThreadPolicy.HOST_SETTER)
        assertEquals("tv.danmaku.bili.ui.offline.DownloadingActivity", DownloadThreadPolicy.HOST_ACTIVITY)
        assertEquals("J9", DownloadThreadPolicy.HOST_VIP_GATE)
        assertEquals("com.bilibili.videodownloader.manager.i", DownloadThreadPolicy.HOST_MANAGER_CLASS)
        assertEquals("h", DownloadThreadPolicy.HOST_MANAGER_SET)
        assertEquals("video_download_", DownloadThreadPolicy.HOST_PREFS_NAME_PREFIX)
        assertEquals("task_count", DownloadThreadPolicy.HOST_PREFS_KEY)
        assertEquals(3, DownloadThreadPolicy.HOST_MAX)
    }

    @Test
    fun `dialog strings are stable`() {
        assertEquals("自定义同时缓存数", DownloadThreadPolicy.DIALOG_TITLE)
        assertEquals("确定", DownloadThreadPolicy.BUTTON_OK)
        assertEquals("取消", DownloadThreadPolicy.BUTTON_CANCEL)
        assertEquals("已设置同时缓存数", DownloadThreadPolicy.MSG_APPLIED)
        assertEquals("设置失败：宿主下载组件不支持", DownloadThreadPolicy.MSG_FAILED)
    }

    @Test
    fun `feature site and signature are pinned`() {
        assertEquals(34, DownloadThreadFeature.SITE_GETTER)
        assertEquals(35, DownloadThreadFeature.SITE_VIP_GATE)
        assertEquals(36, DownloadThreadFeature.SITE_MANAGER)
        assertEquals("roam.custom_download_thread(n.b getter)", DownloadThreadFeature.SIG_GETTER)
        assertEquals("roam.custom_download_thread(DownloadingActivity.J9 vip gate)", DownloadThreadFeature.SIG_VIP_GATE)
        assertEquals("roam.custom_download_thread(manager.i.h pool guard)", DownloadThreadFeature.SIG_MANAGER)
    }

    // 池子守卫：宿主自己的档位选择器（IPC 0x411 → manager.i.h(I)）不能把并发数缩回 1..3
    @Test
    fun `pool guard only ever enlarges the pool`() {
        // 关闭时恒不接管（装上即无行为变化）
        assertNull(DownloadThreadPolicy.guardPoolSize(false, 8, 1))
        assertNull(DownloadThreadPolicy.guardPoolSize(false, 8, 8))
        // 开启但自定义值就是宿主默认 1 → 没必要求接管
        assertNull(DownloadThreadPolicy.guardPoolSize(true, 1, 1))
        // 宿主想缩小 → 拦下来改成我们的值
        assertEquals(8, DownloadThreadPolicy.guardPoolSize(true, 8, 1))
        assertEquals(8, DownloadThreadPolicy.guardPoolSize(true, 8, 3))
        // 宿主想改大（未来版本更高档位）→ 不与宿主对抗
        assertNull(DownloadThreadPolicy.guardPoolSize(true, 4, 6))
        // 相等 → 放行（让宿主走完自己的 setCorePoolSize 逻辑）
        assertNull(DownloadThreadPolicy.guardPoolSize(true, 8, 8))
        // 脏数据（未设键 → Int.MIN_VALUE）回落 1 → 不接管
        assertNull(DownloadThreadPolicy.guardPoolSize(true, Int.MIN_VALUE, 1))
    }

    @Test
    fun `pref keys are whitelisted`() {
        assertTrue(com.bilipnp.app.core.config.Prefs.K_ROAM_CUSTOM_DOWNLOAD_THREAD in
            com.bilipnp.app.core.config.Prefs.KEY_WHITELIST)
        assertTrue(com.bilipnp.app.core.config.Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT in
            com.bilipnp.app.core.config.Prefs.KEY_WHITELIST)
    }
}
