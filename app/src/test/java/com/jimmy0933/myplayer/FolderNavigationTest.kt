package com.jimmy0933.myplayer

import org.junit.Assert.*
import org.junit.Test

class FolderNavigationTest {
    private val indexedPaths = listOf(
        "DCIM/Camera/", "DCIM/Camera/", "DCIM/Screenshots/",
        "Pictures/LINE/", "Pictures/LINE/Albums/", "Movies/",
        "Pictures/LINE/Albums/", "Pictures/", ""
    )

    @Test fun rootShowsOnlyFirstLevelFoldersWithDescendantCounts() {
        val children = FolderNavigation.children(indexedPaths, "")
        assertEquals(listOf("DCIM", "Movies", "Pictures"), children.map { it.name })
        assertEquals(listOf(3, 1, 4), children.map { it.mediaCount })
        assertTrue(children.none { it.name == "Camera" || it.name == "LINE" })
    }

    @Test fun drillingDownShowsOnlyNextLevelFolders() {
        val dcim = FolderNavigation.children(indexedPaths, "DCIM/")
        assertEquals(listOf("Camera", "Screenshots"), dcim.map { it.name })
        assertEquals(listOf(2, 1), dcim.map { it.mediaCount })
        val pictures = FolderNavigation.children(indexedPaths, "Pictures")
        assertEquals(listOf("LINE"), pictures.map { it.name })
        assertEquals(3, pictures.single().mediaCount)
        assertEquals(listOf("Albums"), FolderNavigation.children(indexedPaths, "Pictures/LINE").map { it.name })
    }

    @Test fun directMediaAndParentAreCorrect() {
        assertTrue(FolderNavigation.isDirect("DCIM/Camera/", "DCIM/Camera"))
        assertFalse(FolderNavigation.isDirect("DCIM/Camera/", "DCIM"))
        assertTrue(FolderNavigation.isDirect("", ""))
        assertEquals("DCIM", FolderNavigation.parent("DCIM/Camera/"))
        assertEquals("", FolderNavigation.parent("DCIM"))
        assertEquals("", FolderNavigation.parent(""))
    }

    @Test fun folderSizesIncludeSubfolders() {
        val sizes = FolderNavigation.sizes(listOf(
            "DCIM/Camera/" to 100L, "DCIM/Camera/" to 50L, "DCIM/" to 5L,
            "DCIM/Screenshots/" to 20L, "Movies/" to 1000L))
        assertEquals(175L, sizes["DCIM"])
        assertEquals(150L, sizes["DCIM/Camera"])
        assertEquals(20L, sizes["DCIM/Screenshots"])
        assertEquals(1175L, sizes[""])
        assertNull(sizes["Pictures"])
    }

    @Test fun breadcrumbsStartAtRootAndLinkEveryLevel() {
        assertEquals(listOf("內部儲存空間" to ""),
            FolderNavigation.breadcrumbs("").map { it.name to it.path })
        assertEquals(
            listOf("內部儲存空間" to "", "Pictures" to "Pictures",
                "LINE" to "Pictures/LINE", "Albums" to "Pictures/LINE/Albums"),
            FolderNavigation.breadcrumbs("/Pictures/LINE/Albums/").map { it.name to it.path }
        )
    }

    @Test fun normalizationDoesNotCreateParentTraversal() {
        assertEquals("DCIM/Camera", FolderNavigation.normalize("/DCIM/./Camera//"))
        assertEquals("DCIM/Camera", FolderNavigation.normalize("DCIM/../Camera"))
        assertEquals("Pictures/LINE", FolderNavigation.normalize("Pictures\\LINE\\"))
        assertTrue(FolderNavigation.children(emptyList(), "").isEmpty())
    }
}
