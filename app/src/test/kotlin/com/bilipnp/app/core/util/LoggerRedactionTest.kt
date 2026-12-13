package com.bilipnp.app.core.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 明/密文通道判定的回归测试（审核报告 M-2）。
 *
 * 背景：`Logger` 的 KDoc 声明"明文通道只放可证明非敏感的内容"，`SponsorClient`
 * 也声明"只发 bvid 哈希前缀，服务端无法反推用户在看什么"。但旧的四条规则
 * （15 位数字 / 32 位 hex / 凭据关键词 / `?k=`）**都抓不到 `bvid=BV1xx411c7mD`**
 * 这类 12 位字母数字 —— 于是完整 bvid、cid、封面 URL、空间页 URL 全部明文落盘，
 * 落在 `/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/bilipnp.log`（adb 可读）。
 *
 * 这组用例钉住两件事：
 * 1. 标识类字段一律进密文通道；
 * 2. 模块自己的结构化诊断**仍然可读**（否则等于把唯一观测手段关掉，是另一种故障）。
 */
class LoggerRedactionTest {

    // ---------------- 必须降级 ----------------

    @Test
    fun `bvid is never written in plaintext`() {
        assertFalse(Logger.isPlainSafe("sponsor", "fetch ok bvid=BV1xx411c7mD cid=123 -> 3 seg"))
        assertFalse(Logger.isPlainSafe("sponsor", "bvid=BV1xx411c7mD segments=3 dur=120000"))
        // 裸标识（没有 `bvid=` 前缀）也要拦
        assertFalse(Logger.isPlainSafe("sponsor", "resolved BV1xx411c7mD ok"))
    }

    @Test
    fun `content and user ids are redacted`() {
        assertFalse(Logger.isPlainSafe("roam", "share ok cid=7040300"))
        assertFalse(Logger.isPlainSafe("roam", "uid=1234567 done"))
        assertFalse(Logger.isPlainSafe("roam", "mid=7654321"))
        assertFalse(Logger.isPlainSafe("sponsor", "epId=987654"))
    }

    @Test
    fun `urls are redacted because path segments carry ids`() {
        assertFalse(Logger.isPlainSafe("roam", "avatar_to_mine values url=https://i0.hdslb.com/bfs/face/x.jpg"))
        assertFalse(Logger.isPlainSafe("roam", "space url=https://space.bilibili.com/123456"))
    }

    @Test
    fun `existing rules still apply`() {
        // 凭据关键词
        assertFalse(Logger.isPlainSafe("config", "access_key=abc"))
        // 超长连续数字（疑似 uid / 手机号 / 时间戳串）
        assertFalse(Logger.isPlainSafe("gate", "digest 123456789012345678"))
        // 32 位以上 hex（疑似摘要 / bvid 哈希）
        assertFalse(Logger.isPlainSafe("gate", "sha 0123456789abcdef0123456789abcdef"))
        // 未在白名单的 tag
        assertFalse(Logger.isPlainSafe("thirdparty", "hello"))
        // 超长正文
        assertFalse(Logger.isPlainSafe("hook", "x".repeat(9000)))
    }

    // ---------------- 必须保持可读 ----------------

    @Test
    fun `structural diagnostics stay readable`() {
        assertTrue(Logger.isPlainSafe("lifecycle", "startup(ok) log=3 prefs=12 recv=1 cmd=0 total=42ms(main)"))
        assertTrue(Logger.isPlainSafe("hook", "armed=3/5"))
        assertTrue(Logger.isPlainSafe("hook", "install done: entry in 42ms (main thread)"))
        assertTrue(Logger.isPlainSafe("gate", "version code=7040300 name=7.4.0 -> V1"))
        assertTrue(Logger.isPlainSafe("config", "recv key=roam.hide_bottom_items type=Boolean ok=true"))
        assertTrue(Logger.isPlainSafe("unlock", "reject play intent: url not acceptable"))
        assertTrue(Logger.isPlainSafe("resolve", "锚点解析失败：宿主改版？"))
    }

    @Test
    fun `dotted pref keys are not mistaken for ids`() {
        assertTrue(Logger.isPlainSafe("ui", "bridge write: ui.blur (int)"))
        assertTrue(Logger.isPlainSafe("config", "applied key=sponsor.min_seconds"))
    }

    /**
     * 2026-12-13 锚点解析：`id=` 是锚点 id（`adblock.splash.model`），
     * 不是用户标识；这条诊断必须可读，否则真机看不到 `via=cand0/cache`。
     */
    @Test
    fun `anchor diagnostics stay readable`() {
        assertTrue(
            Logger.isPlainSafe(
                "anchor",
                "id=adblock.splash.model via=cand0 cls=tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo cost=2ms",
            ),
        )
        assertTrue(Logger.isPlainSafe("anchor", "bind host=9210300 sig=93ba270f5521139e spec=1 cached=0"))
        // 内容判定仍然兜底：锚点 tag 也不能放过真实标识
        assertFalse(Logger.isPlainSafe("anchor", "id=adblock.splash.model bvid=BV1xx411c7mD"))
    }
}
