package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderVisibilityTest {

    private val folders = listOf(
        FavFolder(10L, "A", 3),
        FavFolder(20L, "B", 5),
        FavFolder(30L, "C", 1),
    )

    @Test
    fun filtersHiddenAndPinsDefault() {
        val visible = visibleFolders(folders, setOf("20"), 30L)
        assertEquals(listOf(30L, 10L), visible.map { it.id })
    }

    @Test
    fun allHiddenGivesEmptyList() {
        assertEquals(emptyList<FavFolder>(), visibleFolders(folders, setOf("10", "20", "30"), 10L))
    }
}
