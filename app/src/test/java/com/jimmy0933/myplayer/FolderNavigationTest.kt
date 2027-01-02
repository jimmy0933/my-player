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

    @Test
    fun cloudFolderTreeBecomesPaths() {
        val folders = mapOf(
            "root" to ("MyPlayer 備份" to "drive"),
            "c" to ("Camera" to "d"),
            "d" to ("DCIM" to "root"),
            "e" to ("旅行" to "root"),
            "orphan" to ("x" to "elsewhere"),
            "loop1" to ("a" to "loop2"),
            "loop2" to ("b" to "loop1"))
        org.junit.Assert.assertEquals(
            mapOf("root" to "", "d" to "DCIM", "c" to "DCIM/Camera", "e" to "旅行"),
            FolderNavigation.treePaths(folders, "root"))
    }

    @Test
    fun emptyFoldersAreListedWithoutChangingCounts() {
        val shown = FolderNavigation.children(
            listOf("DCIM/Camera/"), "", listOf("DCIM", "DCIM/Camera", "旅行/2026"))
        org.junit.Assert.assertEquals(
            mapOf("DCIM" to 1, "旅行" to 0), shown.associate { it.path to it.mediaCount })
        org.junit.Assert.assertEquals(listOf("旅行/2026"),
            FolderNavigation.children(emptyList(), "旅行", listOf("旅行", "旅行/2026")).map { it.path })
    }

    @Test
    fun copyIsFoundUnderItsNumberedName() {
        val present = setOf("a.mp4" to 5L, "a (1).mp4" to 7L, "b (1).mp4" to 9L)
        org.junit.Assert.assertTrue(FolderNavigation.hasCopy("a.mp4", 5, present))
        // A different "a.mp4" was there first, so the copy got a number.
        org.junit.Assert.assertTrue(FolderNavigation.hasCopy("a.mp4", 7, present))
        org.junit.Assert.assertFalse(FolderNavigation.hasCopy("a.mp4", 8, present))
        // "b.mp4" itself is free: "b (1).mp4" is another file.
        org.junit.Assert.assertFalse(FolderNavigation.hasCopy("b.mp4", 9, present))
    }

    @Test
    fun freeNameKeepsExtension() {
        val taken = setOf("a.mp4", "a (1).mp4", "noext")
        org.junit.Assert.assertEquals("b.mp4", FolderNavigation.freeName("b.mp4", taken))
        org.junit.Assert.assertEquals("a (2).mp4", FolderNavigation.freeName("a.mp4", taken))
        org.junit.Assert.assertEquals("noext (1)", FolderNavigation.freeName("noext", taken))
    }

    @Test
    fun movedFolderPaths() {
        org.junit.Assert.assertTrue(FolderNavigation.isInside("A/B/c/", "A/B"))
        org.junit.Assert.assertFalse(FolderNavigation.isInside("A/B2", "A/B"))
        org.junit.Assert.assertEquals("X/B/c", FolderNavigation.rebase("A/B/c/", "A/B", "X/B"))
        org.junit.Assert.assertEquals("B", FolderNavigation.rebase("A/B", "A/B", "B"))
        org.junit.Assert.assertEquals("旅行/2026_12_ 東京",
            FolderNavigation.storable("/旅行 / 2026:12? 東京 "))
    }

    @Test
    fun copiedFolderGetsFreeName() {
        val taken = setOf("A/v1.2", "A/v1.2 (1)")
        org.junit.Assert.assertEquals("A/v1.2 (2)", FolderNavigation.freeFolder("A/v1.2", taken))
        org.junit.Assert.assertEquals("B/v1.2", FolderNavigation.freeFolder("B/v1.2", taken))
    }

    @Test
    fun renamedFolderStaysInItsPlace() {
        org.junit.Assert.assertEquals("A/new", FolderNavigation.renamed("A/old", " new "))
        org.junit.Assert.assertEquals("x_y_", FolderNavigation.renamed("old", "x/y?"))
        org.junit.Assert.assertNull(FolderNavigation.renamed("A/old", "  "))
        org.junit.Assert.assertNull(FolderNavigation.renamed("A/old", ".."))
    }

    @Test
    fun favoriteFoldersAreListedAndLeftToTheList() {
        val list = FolderNavigation.favorites(
            listOf("A/B/", "A/B/c/", "A/B2/", "x/"), listOf("x", "A/B", "gone/old", "A/B/c"))
        org.junit.Assert.assertEquals(
            listOf("x" to 1, "A/B" to 2, "gone/old" to 0, "A/B/c" to 1),
            list.map { it.path to it.mediaCount })
        // The user's order; unknown ones after it by name, removed ones left out.
        org.junit.Assert.assertEquals(listOf("x", "A/B", "Z/a", "A/c"),
            FolderNavigation.inOrder(setOf("A/c", "Z/a", "A/B", "x"), listOf("x", "gone", "A/B", "x")))
        org.junit.Assert.assertEquals("", FolderNavigation.favoriteParent("A/B", "A/B"))
        org.junit.Assert.assertEquals("A/B", FolderNavigation.favoriteParent("A/B/c", "A/B"))
        // Entered directly from the list, although its parent is a favorite too.
        org.junit.Assert.assertEquals("", FolderNavigation.favoriteParent("A/B/c", "A/B/c"))
        org.junit.Assert.assertEquals(listOf("收藏" to "", "B" to "A/B", "c" to "A/B/c"),
            FolderNavigation.breadcrumbs("A/B/c", "收藏", "A/B").map { it.name to it.path })
    }
}
