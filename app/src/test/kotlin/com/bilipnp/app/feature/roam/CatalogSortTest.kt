package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表排序（2026-11-11 用户：「收藏集卡面和本地装扮库要加排序方式」）。
 */
class CatalogSortTest {

    private data class Row(val id: Long, val name: String)

    private val rows = listOf(
        Row(30, "bilibili 拜年纪"),
        Row(10, "Ave Mujica"),
        Row(20, "鸣潮·致予新世界"),
        Row(40, "东方收藏集"),
    )

    private fun sorted(value: String): List<Row> =
        CatalogSort.sort(rows, value, { it.id }, { it.name })

    @Test
    fun labels_and_values_align() {
        assertEquals(CatalogSort.LABELS.size, CatalogSort.VALUES.size)
        for (i in CatalogSort.LABELS.indices) {
            assertEquals(i, CatalogSort.indexOfValue(CatalogSort.valueOf(i)))
        }
    }

    @Test
    fun index_out_of_range_falls_back_to_first() {
        assertEquals(0, CatalogSort.indexOfValue("no_such"))
        assertEquals(CatalogSort.LABELS[0], CatalogSort.labelOf(99))
        assertEquals(CatalogSort.VALUES[0], CatalogSort.valueOf(-1))
    }

    @Test
    fun name_asc_is_pinyin_order() {
        val got = sorted("name_asc").map { it.name }
        // 拼音序：Ave(A) < bilibili(B) < 东方(D) < 鸣潮(M)
        assertEquals(
            listOf("Ave Mujica", "bilibili 拜年纪", "东方收藏集", "鸣潮·致予新世界"),
            got,
        )
    }

    @Test
    fun name_desc_is_reverse() {
        assertEquals(
            sorted("name_asc").map { it.id }.reversed(),
            sorted("name_desc").map { it.id },
        )
    }

    @Test
    fun id_asc_and_desc() {
        assertEquals(listOf(10L, 20L, 30L, 40L), sorted("id_asc").map { it.id })
        assertEquals(listOf(40L, 30L, 20L, 10L), sorted("id_desc").map { it.id })
    }

    @Test
    fun stable_for_same_name() {
        val dup = listOf(Row(2, "同名"), Row(1, "同名"))
        assertEquals(listOf(1L, 2L), CatalogSort.sort(dup, "name_asc", { it.id }, { it.name }).map { it.id })
    }

    @Test
    fun empty_list_is_safe() {
        assertTrue(CatalogSort.sort(emptyList<Row>(), "name_asc", { it.id }, { it.name }).isEmpty())
    }

    @Test
    fun unknown_value_behaves_like_name_asc() {
        assertEquals(sorted("name_asc"), sorted("weird"))
    }
}