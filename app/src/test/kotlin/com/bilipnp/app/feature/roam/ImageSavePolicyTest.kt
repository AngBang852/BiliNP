package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ImageSavePolicy] 的 JVM 单测（批次7 E 区「图片长按保存」的判定层）。
 *
 * 覆盖三块：**URL 可保存性** / **路由真值表** / **7.4.0 锚点常量与开关纪律**。
 *
 * 真值表是这一项的契约：任何一个格子反了，用户就会遇到
 * "开了没反应"（该接管却 PASS）或"长按把宿主自己的图片菜单顶掉"
 * （该 PASS 却接管）——后者是这一批最容易伤到用户的一类回归，必须被钉住。
 */
class ImageSavePolicyTest {

    // ------------------------------------------------------------------ URL 可保存性

    @Test
    fun `http and https urls are saveable`() {
        assertTrue(ImageSavePolicy.isSaveableUrl("http://i0.hdslb.com/bfs/album/1.jpg"))
        assertTrue(ImageSavePolicy.isSaveableUrl("https://i0.hdslb.com/bfs/album/1.jpg@100w.jpg"))
    }

    @Test
    fun `scheme comparison is case insensitive`() {
        assertTrue(ImageSavePolicy.isSaveableUrl("HTTPS://i0.hdslb.com/a.jpg"))
        assertEquals("https", ImageSavePolicy.schemeOf("HTTPS://i0.hdslb.com/a.jpg"))
    }

    @Test
    fun `non http schemes are never saveable`() {
        // 深链/本地/内嵌数据都不是宿主下载器能吃的东西
        assertFalse(ImageSavePolicy.isSaveableUrl("bilibili://video/123"))
        assertFalse(ImageSavePolicy.isSaveableUrl("file:///sdcard/a.jpg"))
        assertFalse(ImageSavePolicy.isSaveableUrl("content://media/external/images/1"))
        assertFalse(ImageSavePolicy.isSaveableUrl("data:image/png;base64,AAAA"))
    }

    @Test
    fun `blank whitespace and too short urls are rejected`() {
        assertFalse(ImageSavePolicy.isSaveableUrl(null))
        assertFalse(ImageSavePolicy.isSaveableUrl(""))
        assertFalse(ImageSavePolicy.isSaveableUrl("   "))
        assertFalse(ImageSavePolicy.isSaveableUrl("http://a"))
        assertFalse(ImageSavePolicy.isSaveableUrl("https://a b.jpg"))
        assertFalse(ImageSavePolicy.isSaveableUrl("https://a\nb.jpg"))
    }

    @Test
    fun `scheme of is null without a proper separator`() {
        assertNull(ImageSavePolicy.schemeOf(null))
        assertNull(ImageSavePolicy.schemeOf(""))
        assertNull(ImageSavePolicy.schemeOf("//i0.hdslb.com/a.jpg"))
        assertNull(ImageSavePolicy.schemeOf("://leading"))
        assertEquals("bilibili", ImageSavePolicy.schemeOf("bilibili://video/123"))
    }

    // ------------------------------------------------------------------ 路由真值表

    @Test
    fun `option off always passes`() {
        assertEquals(
            ImageSaveRoute.PASS,
            ImageSavePolicy.route(
                enabled = false,
                hostLongPressOwned = false,
                url = "https://i0.hdslb.com/a.jpg",
                fragmentSaveAvailable = true,
            ),
        )
    }

    @Test
    fun `host owned long press always passes`() {
        // 动态/画集查看器自带图片菜单（含「保存图片」）→ 一票否决，绝不顶掉宿主
        assertEquals(
            ImageSaveRoute.PASS,
            ImageSavePolicy.route(
                enabled = true,
                hostLongPressOwned = true,
                url = "https://i0.hdslb.com/a.jpg",
                fragmentSaveAvailable = true,
            ),
        )
    }

    @Test
    fun `unsaveable url passes even when host save is available`() {
        assertEquals(
            ImageSaveRoute.PASS,
            ImageSavePolicy.route(true, false, "bilibili://video/123", true),
        )
        assertEquals(ImageSaveRoute.PASS, ImageSavePolicy.route(true, false, null, true))
    }

    @Test
    fun `fragment save wins when available`() {
        // Os() 自带存储权限申请与失败提示 ⇒ 优先走它
        assertEquals(
            ImageSaveRoute.FRAGMENT_SAVE,
            ImageSavePolicy.route(true, false, "https://i0.hdslb.com/a.jpg", true),
        )
    }

    @Test
    fun `helper save is the fallback`() {
        assertEquals(
            ImageSaveRoute.HELPER_SAVE,
            ImageSavePolicy.route(true, false, "http://i0.hdslb.com/a.jpg", false),
        )
    }

    @Test
    fun `gate beats every other condition`() {
        // 全部条件都"可保存"但开关关 → 仍然 PASS（BLOCKER-3：装上即无行为变化）
        assertEquals(
            ImageSaveRoute.PASS,
            ImageSavePolicy.route(false, false, "https://i0.hdslb.com/a.jpg", true),
        )
        assertEquals(
            ImageSaveRoute.PASS,
            ImageSavePolicy.route(false, true, "https://i0.hdslb.com/a.jpg", false),
        )
    }

    @Test
    fun `host long press ownership reads the listener field`() {
        assertFalse(ImageSavePolicy.hostLongPressOwned(null))
        assertTrue(ImageSavePolicy.hostLongPressOwned(Any()))
    }

    @Test
    fun `describe keeps route and scheme but not the path`() {
        val text = ImageSavePolicy.describe(ImageSaveRoute.FRAGMENT_SAVE, "https://i0.hdslb.com/secret/a.jpg")
        assertTrue(text, text.contains("FRAGMENT_SAVE"))
        assertTrue(text, text.contains("scheme=https"))
        assertFalse(text, text.contains("secret"))
    }

    // ------------------------------------------------------------------ 7.4.0 锚点常量（审计结论落锁）

    @Test
    fun `740 anchor constants match the smali audit`() {
        assertEquals(
            "com.bilibili.lib.imageviewer.fragment.ImageFragment",
            ImageSavePolicy.HOST_FRAGMENT,
        )
        assertEquals("onViewCreated", ImageSavePolicy.HOST_FRAGMENT_DIRECTIVE)
        assertEquals("b", ImageSavePolicy.HOST_VIEW_FIELD)
        assertEquals("i", ImageSavePolicy.HOST_ITEM_FIELD)
        // F3 修正：监听器字段从「只认 k」改成白名单（PinchImageView.k / PinchBiliImageView.n）
        assertEquals(listOf("k", "n"), ImageSavePolicy.HOST_LISTENER_FIELDS)
        assertEquals("Os", ImageSavePolicy.HOST_SAVE_METHOD)
        assertEquals(
            "com.bilibili.lib.imageviewer.utils.ImageExtentionKt",
            ImageSavePolicy.HOST_SAVE_HELPER,
        )
        assertEquals("A0", ImageSavePolicy.HOST_SAVE_HELPER_METHOD)
        // F2 修正：主图 URL 的来源是字段 d（未混淆字段名），getter 顺序 j→h
        assertEquals("d", ImageSavePolicy.HOST_ITEM_URL_FIELD)
        assertEquals(listOf("j", "h"), ImageSavePolicy.ITEM_URL_METHODS)
    }

    @Test
    fun `only http and https are allowed schemes`() {
        assertEquals(setOf("http", "https"), ImageSavePolicy.SAVE_SCHEMES)
    }

    @Test
    fun `feature site and signature are pinned`() {
        // 站点号冲突会造成 HookRegistry 的 DUPLICATE fail-loud；签名进 hook id，改动即失序
        assertEquals(32, ImageSaveFeature.SITE)
        assertEquals("roam.save_image(ImageFragment.onViewCreated)", ImageSaveFeature.SIG)
    }
}
