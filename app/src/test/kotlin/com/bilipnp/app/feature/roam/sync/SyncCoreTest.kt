package com.bilipnp.app.feature.roam.sync

import com.bilipnp.app.feature.roam.DCardLibraryStore
import com.bilipnp.app.feature.roam.SkinLibraryStore
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「拉取数据」的纯逻辑（2026-12-05）。
 *
 * 只钉不依赖 Android / 网络的部分：模式解析、进度百分比、阶段语义、
 * 索引序列化（id 升序、字段完整）。状态机与限速器的真机行为在
 * `docs/2026-12-05_装扮库与收藏集_拉取数据方案.md` §14 的验收清单里。
 */
class SyncCoreTest {

    @Test
    fun mode_parsing_defaults_to_incremental() {
        assertEquals(SyncMode.INCREMENTAL, SyncMode.of(null))
        assertEquals(SyncMode.INCREMENTAL, SyncMode.of(""))
        assertEquals(SyncMode.INCREMENTAL, SyncMode.of("nonsense"))
        assertEquals(SyncMode.FULL, SyncMode.of("full"))
        assertEquals(SyncMode.INCREMENTAL, SyncMode.of("incremental"))
    }

    @Test
    fun percent_is_clamped() {
        assertEquals(0, SyncSnapshot(total = 0, done = 0).percent)
        assertEquals(0, SyncSnapshot(total = 0, done = 9).percent)
        assertEquals(50, SyncSnapshot(total = 100, done = 50).percent)
        assertEquals(100, SyncSnapshot(total = 100, done = 100).percent)
        // done 超过 total 时不能超过 100
        assertEquals(100, SyncSnapshot(total = 10, done = 99).percent)
    }

    @Test
    fun phase_semantics() {
        assertTrue(SyncPhase.SCAN.busy)
        assertTrue(SyncPhase.VERIFY.busy)
        assertTrue(SyncPhase.COMMIT.busy)
        assertFalse(SyncPhase.DONE.busy)
        assertFalse(SyncPhase.PAUSED.busy)
        assertTrue(SyncPhase.PAUSED == SyncPhase.PAUSED)
        assertTrue(SyncPhase.DONE.finished)
        assertTrue(SyncPhase.STOPPED.finished)
        assertFalse(SyncPhase.VERIFY.finished)
    }

    @Test
    fun snapshot_active_only_when_running_or_paused() {
        assertTrue(SyncSnapshot(phase = SyncPhase.SCAN).active)
        assertTrue(SyncSnapshot(phase = SyncPhase.VERIFY).active)
        assertTrue(SyncSnapshot(phase = SyncPhase.PAUSED).active)
        assertFalse(SyncSnapshot(phase = SyncPhase.DONE).active)
        assertFalse(SyncSnapshot(phase = SyncPhase.IDLE).active)
        assertFalse(SyncSnapshot(phase = SyncPhase.CANCELLED).active)
    }

    @Test
    fun kind_labels() {
        // 2026-12：两个显示名都统一成「索引」口径（skin=装扮索引 / dcard=收藏集索引）。
        assertEquals("装扮索引", kindLabel("skin"))
        assertEquals("收藏集索引", kindLabel("dcard"))
        assertEquals("other", kindLabel("other"))
    }

    @Test
    fun skin_serialize_is_id_ascending_and_keeps_fields() {
        val list = listOf(
            SkinLibraryStore.Entry(
                id = 200, name = "B", cover = "c2", parts = "card,skin",
                verifiedAt = 123L, kind = "suit", hasPkg = true, source = "catalog",
            ),
            SkinLibraryStore.Entry(id = 100, name = "A", source = "legacy"),
        )
        val arr = JSONArray(SkinLibraryStore.serialize(list))
        assertEquals(2, arr.length())
        assertEquals(100L, arr.getJSONObject(0).getLong("id"))
        assertEquals(200L, arr.getJSONObject(1).getLong("id"))
        val second = arr.getJSONObject(1)
        assertEquals("B", second.getString("name"))
        assertEquals("card,skin", second.getString("parts"))
        assertEquals(123L, second.getLong("verifiedAt"))
        assertEquals(1, second.getInt("pkg"))
        assertEquals("suit", second.getString("kind"))
    }

    @Test
    fun dcard_visible_rules() {
        assertTrue(DCardLibraryStore.Entry(1, "ok", status = "ok").visible)
        assertTrue(DCardLibraryStore.Entry(2, "unknown", status = "unknown").visible)
        assertFalse(DCardLibraryStore.Entry(3, "empty", status = "empty").visible)
        assertFalse(DCardLibraryStore.Entry(4, "no", status = "no_lottery").visible)
    }

    @Test
    fun dcard_serialize_round_trips_numbers() {
        val list = listOf(
            DCardLibraryStore.Entry(
                id = 7, name = "时光代理人", lotteryId = 987654L, cover = "cv",
                sold = "已售 1.2 万", cards = 32, status = "ok",
                verifiedAt = 555L, ended = true,
            ),
        )
        val arr = JSONArray(DCardLibraryStore.serialize(list))
        val o = arr.getJSONObject(0)
        assertEquals(7L, o.getLong("id"))
        assertEquals(987654L, o.getLong("lottery"))
        assertEquals(32, o.getInt("cards"))
        assertEquals("ok", o.getString("status"))
        assertEquals(1, o.getInt("ended"))
    }
}
