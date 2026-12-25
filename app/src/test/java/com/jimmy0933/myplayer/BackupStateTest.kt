package com.jimmy0933.myplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupStateTest {
    private fun entry(key: String?, name: String, size: Long, folder: String) =
        BackupIndex.Entry(key, name, size, folder)

    private val index = BackupIndex(listOf(
        entry("media/1", "a.mp4", 100, "DCIM/Camera"),
        entry(null, "old.jpg", 5, "Pictures")))

    @Test
    fun findsMovedAndSamePlaceBackups() {
        // Moved or renamed locally or in the cloud: same MediaStore item and size.
        assertTrue(entry("media/1", "b.mp4", 100, "Movies") in index)
        // New MediaStore number after reinstalling: same folder, name and size.
        assertTrue(entry("media/9", "old.jpg", 5, "Pictures") in index)
    }

    @Test
    fun reusedNumberEditedFileOrOtherFolderIsNotBackedUp() {
        assertFalse(entry("media/1", "other.mp4", 777, "DCIM/Camera") in index)
        assertFalse(entry("media/9", "old.jpg", 6, "Pictures") in index)
        assertFalse(entry("media/9", "old.jpg", 5, "Download") in index)
    }

    @Test
    fun onlyBusyOrLimitedRequestsAreRetried() {
        assertTrue(DriveHttpException(503, null, "").temporary)
        assertTrue(DriveHttpException(403, "userRateLimitExceeded", "").temporary)
        assertFalse(DriveHttpException(403, "storageQuotaExceeded", "").temporary)
        assertFalse(DriveHttpException(404, "notFound", "").temporary)
    }

    @Test
    fun streamBufferFitsTheHeap() {
        val mb = 1024L * 1024
        org.junit.Assert.assertEquals(128 * mb, PlayerMath.streamBufferBytes(512 * mb).toLong())
        org.junit.Assert.assertEquals(48 * mb, PlayerMath.streamBufferBytes(128 * mb).toLong())
        org.junit.Assert.assertEquals(160 * mb, PlayerMath.streamBufferBytes(Long.MAX_VALUE).toLong())
    }

    @Test
    fun onlySharedKeysAreDuplicates() = kotlinx.coroutines.runBlocking {
        val files = listOf("a" to 1, "b" to 2, "c" to 1, "unreadable" to null, "also" to null)
        val groups = Duplicates.alike(files) { it.second }
        org.junit.Assert.assertEquals(listOf(listOf("a", "c")), groups.map { g -> g.map { it.first } })
    }
}
