package com.jimmy0933.myplayer

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalWorkTest {
    @get:Rule val folder = TemporaryFolder()
    private val notes = mutableListOf<FileCopy.Current>()

    private fun source(size: Int) = folder.newFile("clip.mp4").apply { writeBytes(ByteArray(size) { it.toByte() }) }

    @Test fun copiesUnderAFreeNameAndKeepsTheOther() {
        val source = source(3_000_000)
        val dir = folder.newFolder("to")
        File(dir, "clip.mp4").writeText("other")
        val copy = FileCopy.copy(source, dir, "clip.mp4", 4, { notes += it }) { true }!!
        assertEquals("clip (1).mp4", copy.name)
        assertArrayEquals(source.readBytes(), copy.readBytes())
        assertEquals("other", File(dir, "clip.mp4").readText())
        assertEquals(2, dir.list()!!.size)
        // Closed right after the copy was complete: it counts as done.
        assertEquals(copy, FileCopy.settle(notes.last()))
    }

    @Test fun aNameTakenDuringTheCopyIsNotReplaced() {
        val dir = folder.newFolder("to")
        val copy = FileCopy.copy(source(10), dir, "clip.mp4", 0, { notes += it }) {
            File(dir, "clip.mp4").writeText("new"); true }!!
        assertEquals("clip (1).mp4", copy.name)
        assertEquals("new", File(dir, "clip.mp4").readText())
        assertEquals(copy.path, notes.last().goal)
    }

    @Test fun stoppingLeavesNothingBehind() {
        val source = source(3_000_000)
        val dir = folder.newFolder("to")
        assertNull(FileCopy.copy(source, dir, "clip.mp4", 0, { notes += it }) { false })
        assertEquals(0, dir.list()!!.size)
        assertTrue(source.exists())
    }

    @Test fun anUnfinishedFileIsRemovedAfterACrash() {
        val dir = folder.newFolder("to")
        val part = File(dir, ".myplayer-copy-0.part").apply { writeText("half") }
        assertNull(FileCopy.settle(FileCopy.Current(0, part.path, File(dir, "clip.mp4").path, 9)))
        assertEquals(0, dir.list()!!.size)
    }

    @Test fun messageNamesWhatWasLeftOut() {
        assertEquals("複製完成：成功 2 個，失敗 1 個", LocalWork.summary("複製", 3, 3, 1))
        assertEquals("已停止移動：成功 1 個，失敗 0 個，其餘 2 個沒有移動", LocalWork.summary("移動", 3, 1, 0))
        assertEquals("複製 2/3 · 50% · b.mp4", LocalWork("複製", 1, 3, "b.mp4", 5, 10).text(false))
    }
}
