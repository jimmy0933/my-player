package com.jimmy0933.myplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderMemoryTest {
    @Test
    fun keysAreNormalizedAndSeparateForCloud() {
        assertEquals(FolderMemory.key("DCIM/Camera/", false), FolderMemory.key("DCIM/Camera", false))
        assertNotEquals(FolderMemory.key("DCIM/Camera", false), FolderMemory.key("DCIM/Camera", true))
    }

    @Test
    fun gridIndexSkipsSubfolderRowsAndMissingVideos() {
        val keys = listOf("a", "b", "c")
        assertEquals(4, FolderMemory.gridIndex("c", keys, folderRows = 2))
        assertEquals(1, FolderMemory.gridIndex("b", keys, folderRows = 0))
        assertNull(FolderMemory.gridIndex("x", keys, folderRows = 2))
        assertNull(FolderMemory.gridIndex(null, keys, folderRows = 2))
    }
}
