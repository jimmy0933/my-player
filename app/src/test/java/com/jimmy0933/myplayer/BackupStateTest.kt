package com.jimmy0933.myplayer

import org.junit.Assert.assertEquals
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

    @Test
    fun lookalikeVideosAreRecognized() = kotlinx.coroutines.runBlocking {
        val picture = IntArray(72) { (it * 37) % 200 }
        val a = VideoLikeness.fingerprint(picture)
        // Slightly darker copy with compression noise, against a mirrored picture.
        val copy = VideoLikeness.fingerprint(IntArray(72) { picture[it] * 9 / 10 + it % 2 })
        val other = VideoLikeness.fingerprint(IntArray(72) { picture[71 - it] })
        assertTrue(VideoLikeness.samePictures(listOf(a, a, null), listOf(copy, copy, null)))
        assertFalse(VideoLikeness.samePictures(listOf(a), listOf(other)))
        org.junit.Assert.assertNull(VideoLikeness.fingerprint(IntArray(72) { 5 }))
        assertFalse(VideoLikeness.samePictures(listOf(null), listOf(null)))
        org.junit.Assert.assertEquals("clip", VideoLikeness.baseName("Clip (1).mp4"))
        org.junit.Assert.assertEquals("clip", VideoLikeness.baseName("clip.mov"))
        val groups = VideoLikeness.cluster(listOf(10_000L, 60_000L, 10_300L, 0L, 0L)) { _, _ -> true }
        org.junit.Assert.assertEquals(listOf(listOf(0, 2)), groups)
    }

    @Test
    fun blackFramesAreRecognizedAndLaterOnesTried() {
        val black = 0xFF050505.toInt()
        val grey = 0xFF808080.toInt()
        org.junit.Assert.assertEquals(1f, VideoFrames.darkShare(IntArray(100) { black }), 0f)
        org.junit.Assert.assertEquals(.5f, VideoFrames.darkShare(IntArray(100) { if (it < 50) black else grey }), 0f)
        org.junit.Assert.assertEquals(listOf(1_000L, 10_000L, 25_000L, 50_000L, 75_000L), VideoFrames.times(100_000))
        assertTrue(VideoFrames.times(1_000).all { it in 0..999 })
    }

    private fun box(type: String, size: Int) =
        java.nio.ByteBuffer.allocate(8).putInt(size).put(type.toByteArray()).array()

    @org.junit.Test
    fun findsMp4Index() {
        val ftyp = box("ftyp", 24) + ByteArray(16)
        org.junit.Assert.assertEquals(0L, PlayerMath.mp4IndexAt(ftyp + box("moov", 900) + ByteArray(40)))
        org.junit.Assert.assertEquals(5_024L, PlayerMath.mp4IndexAt(ftyp + box("mdat", 5_000) + ByteArray(40)))
        val large = box("mdat", 1) + java.nio.ByteBuffer.allocate(8).putLong(6_000_000_000L).array()
        org.junit.Assert.assertEquals(6_000_000_024L, PlayerMath.mp4IndexAt(ftyp + large))
        org.junit.Assert.assertNull(PlayerMath.mp4IndexAt(ByteArray(64)))
        org.junit.Assert.assertNull(PlayerMath.mp4IndexAt(ByteArray(3)))
    }

    @org.junit.Test
    fun prefetchFollowsBitrate() {
        val mb = 1024L * 1024
        org.junit.Assert.assertEquals(1536L * 1024, PlayerMath.prefetchBytes(10 * mb, 60_000, 5, 10 * mb))
        org.junit.Assert.assertEquals(mb, PlayerMath.prefetchBytes(mb, 60_000, 5, 10 * mb))
        org.junit.Assert.assertEquals(10 * mb, PlayerMath.prefetchBytes(9_000 * mb, 600_000, 25, 10 * mb))
    }

    @org.junit.Test
    fun logHidesNames() {
        val name = "X 上的：「我的 影片」 (2).mp4"
        val code = AppLog.file(name)
        org.junit.Assert.assertEquals(code, AppLog.file(name))
        org.junit.Assert.assertTrue(code.startsWith("檔案#") && code.endsWith("(mp4)"))
        org.junit.Assert.assertEquals("無法完成檔案 $code", AppLog.redact("無法完成檔案 $name"))
        val folder = AppLog.folder("Movies/家庭旅行/")
        org.junit.Assert.assertEquals("已複製到：$folder", AppLog.redact("已複製到：Movies/家庭旅行"))
        org.junit.Assert.assertEquals("改名為：$folder", AppLog.redact("改名為：家庭旅行"))
        org.junit.Assert.assertEquals("〈路徑〉: open failed: ENOENT (No such file or directory)",
            AppLog.redact("/storage/emulated/0/DCIM/a b (1).mp4: open failed: ENOENT (No such file or directory)"))
        org.junit.Assert.assertEquals("失敗：〈檔名〉：HTTP 403", AppLog.redact("失敗：unknown_1.MOV：HTTP 403"))
        org.junit.Assert.assertEquals("$code 失敗", AppLog.redact("$code 失敗"))
    }

    @org.junit.Test
    fun logEntriesKeepTheirDetails() {
        val entries = LogEntry.parse("cut line\n12-26 13:49:00.538 E/Cloud: 失敗\n  java.io.IOException: x\n" +
            "12-26 13:50:43.378 I/Notice: 完成：3 個\n")
        org.junit.Assert.assertEquals(listOf(
            LogEntry("12-26 13:49:00", 'E', "Cloud", "失敗\n  java.io.IOException: x"),
            LogEntry("12-26 13:50:43", 'I', "Notice", "完成：3 個")), entries)
    }

    @org.junit.Test
    fun videoPartsStartAtFixedPlaces() {
        val part = PartedSource.PART
        org.junit.Assert.assertEquals(part, PartedSource.endOfPart(0, 3 * part))
        org.junit.Assert.assertEquals(part, PartedSource.endOfPart(part - 1, 3 * part))
        org.junit.Assert.assertEquals(2 * part, PartedSource.endOfPart(part, 3 * part))
        org.junit.Assert.assertEquals(part + 5, PartedSource.endOfPart(part, part + 5))
    }

    @org.junit.Test
    fun cleanAndUncleanPathsAreEqual() {
        for (raw in listOf("DCIM/Camera", "DCIM/Camera/", "/DCIM//Camera", "DCIM/ /Camera", "./DCIM/Camera", "DCIM\\Camera"))
            org.junit.Assert.assertEquals("DCIM/Camera", FolderNavigation.normalize(raw))
        org.junit.Assert.assertEquals("我的 影片/a.b", FolderNavigation.normalize("我的 影片/a.b/"))
        org.junit.Assert.assertEquals("a/.hidden", FolderNavigation.normalize("a/.hidden"))
        org.junit.Assert.assertEquals("", FolderNavigation.normalize("/"))
    }

    private val savedSettings = SavedSettings(
        accounts = listOf("b@example.com", "a@example.com"),
        favorites = listOf(
            SavedFavorite("content://media/1", "Movies", "a.mp4", 10),
            SavedFavorite("https://www.googleapis.com/drive/v3/files/x?alt=media")),
        favoriteFolders = listOf("Movies/z", "DCIM/旅行"), progressSize = 1.5f, progressOpacity = .5f,
        progressBottomOffset = 12f, progressHideDelay = 3, playButton = true, sort = "名稱", listMode = true, wifiOnly = true,
        mainAccount = "main@example.com")

    @Test
    fun settingsFileKeepsEverythingAndRejectsOtherFiles() {
        org.junit.Assert.assertEquals(savedSettings, SavedSettings.parse(savedSettings.toJson()))
        listOf("", "not json", "{}", "{\"app\":\"MyPlayer\",\"format\":99}").forEach {
            assertTrue(runCatching { SavedSettings.parse(it) }.exceptionOrNull() is java.io.IOException)
        }
        org.junit.Assert.assertEquals(listOf("b", "a", "c"),
            SavedSettings.mergeAccounts(listOf("b", "a"), listOf("a", "c")))
    }

    @Test
    fun favoritesWithoutTheirFileWaitForIt() {
        val (keys, waiting) = savedSettings.matchFavorites(emptyList())
        assertTrue(keys.single().startsWith("https://"))
        org.junit.Assert.assertEquals(listOf("a.mp4"), waiting.map { it.name })
        // The file comes back under another number.
        val back = SavedSettings(favorites = waiting).matchFavorites(
            listOf(SavedSettings.LocalFile("content://media/9", "Movies", "a.mp4", 10)))
        org.junit.Assert.assertEquals(setOf("content://media/9") to emptyList<SavedFavorite>(), back)
        // Nothing to recognize it by: not kept forever.
        assertTrue(SavedSettings(favorites = listOf(SavedFavorite("content://media/3")))
            .matchFavorites(emptyList()).second.isEmpty())
    }

    @Test
    fun watchHistoryMovesToAnotherPhone() {
        val url = "https://www.googleapis.com/drive/v3/files/x?alt=media"
        val a = WatchHistory.id("Movies", "a.mp4", 10)
        val b = WatchHistory.id("Movies/Trip", "b|1.mp4", 20)
        val history = WatchHistory(setOf(url, a, b), mapOf(a to 5_000L, b to 7_000L),
            mapOf("cloud:Trip" to url, "local:Movies" to a, "local:Movies/Trip" to b), a)
        org.junit.Assert.assertEquals(history, WatchHistory.parse(history.toJson()))
        assertTrue(runCatching { WatchHistory.parse(savedSettings.toJson()) }.isFailure)
        // Only a.mp4 is there, in another folder and under another number.
        val (here, waiting) = history.resolve(
            listOf(SavedSettings.LocalFile("content://media/9", "Download", "a.mp4", 10)))
        org.junit.Assert.assertEquals(WatchHistory(setOf(url, "content://media/9"),
            mapOf("content://media/9" to 5_000L),
            mapOf("cloud:Trip" to url, "local:Movies" to "content://media/9"), "content://media/9"), here)
        org.junit.Assert.assertEquals(
            WatchHistory(setOf(b), mapOf(b to 7_000L), mapOf("local:Movies/Trip" to b)), waiting)
        // This phone's own entries count over the other's.
        val merged = WatchHistory(positions = mapOf(a to 9_000L), last = b) + history
        org.junit.Assert.assertEquals(9_000L, merged.positions[a])
        org.junit.Assert.assertEquals(b, merged.last)
        assertTrue(history.resolve(emptyList()).second.last == a)
    }

    @Test
    fun mainAccountNeverReplacesAnotherPhonesSettings() {
        assertTrue(MainAccount.mayReplace(null, null, "mine"))
        assertTrue(MainAccount.mayReplace("old", "old", "mine"))
        assertTrue(MainAccount.mayReplace("mine", "old", "mine"))
        assertTrue(!MainAccount.mayReplace("other", "old", "mine"))
        assertTrue(!MainAccount.mayReplace("other", null, "mine"))
        // Sent before the network dropped, then changed again: still this phone's.
        assertTrue(MainAccount.mayReplace("sent", "old", "mine", sending = "sent"))
        assertTrue(!MainAccount.mayReplace("other", "old", "mine", sending = "sent"))
        org.junit.Assert.assertEquals("900150983cd24fb0d6963f7d28e17f72", MainAccount.md5("abc"))
        val part = "Content-Type: application/json; charset=UTF-8\r\n\r\n"
        org.junit.Assert.assertEquals("--b\r\n${part}{m}\r\n--b\r\n${part}{t}\r\n--b--\r\n",
            CloudDrive.settingsBody("b", "{m}", "{t}"))
    }

    @Test
    fun importedFavoritesFindTheSameFileOnAnotherPhone() {
        fun file(key: String, folder: String, name: String, size: Long) =
            SavedSettings.LocalFile("content://media/$key", folder, name, size)
        fun local(vararg files: SavedSettings.LocalFile) = savedSettings.favoriteKeys(files.toList())
            .filter { it.startsWith("content") }
        val same = listOf("content://media/7")
        // Number reused by another file: the real one is found by folder, name and size.
        org.junit.Assert.assertEquals(same, local(file("1", "Movies", "z.mp4", 99),
            file("7", "Movies", "a.mp4", 10), file("8", "Other", "a.mp4", 10)))
        // Copied to a different folder.
        org.junit.Assert.assertEquals(same, local(file("7", "Other", "a.mp4", 10)))
        // Two possible files elsewhere, or none: not guessed.
        assertTrue(local(file("7", "X", "a.mp4", 10), file("8", "Y", "a.mp4", 10)).isEmpty())
        assertTrue(local().isEmpty())
        assertTrue(savedSettings.favoriteKeys(emptyList()).single().startsWith("https://"))
    }

    @Test fun tellsAnIncompleteFileFromALostConnection() {
        assertTrue(PlayerMath.endsTooEarly(java.io.IOException("x", java.io.EOFException())))
        assertTrue(!PlayerMath.endsTooEarly(java.io.EOFException("\\n not found: limit=0")))
        assertTrue(!PlayerMath.endsTooEarly(java.net.SocketException("Connection reset")))
    }

    @Test fun showsTheProgressOfCloudWork() {
        val work = CloudWork("移動", 2, 8, "a.mp4")
        org.junit.Assert.assertEquals("雲端移動 3/8 · a.mp4", work.text(false))
        org.junit.Assert.assertEquals(0.25f, work.fraction, 0.001f)
        org.junit.Assert.assertTrue(work.text(true).startsWith("正在停止"))
        // Preparing, or a single file: no made-up percentage.
        org.junit.Assert.assertEquals("雲端刪除 準備中…", CloudWork("刪除").text(false))
        org.junit.Assert.assertEquals(-1f, CloudWork("移動", 0, 1, "a").fraction, 0f)
        org.junit.Assert.assertEquals("雲端複製 8/8", CloudWork("複製", 8, 8).text(false))
        org.junit.Assert.assertEquals("雲端移動 等待網路", work.text(false, "等待網路"))
        org.junit.Assert.assertEquals("雲端移動完成：成功 7 個，失敗 1 個", CloudWork.summary("移動", 8, 8, 1))
        org.junit.Assert.assertEquals("已停止雲端移動：成功 3 個，失敗 0 個，其餘 5 個沒有移動",
            CloudWork.summary("移動", 8, 3, 0))
    }

    @Test fun onlyRunsWithoutProgressCountAsFruitless() {
        org.junit.Assert.assertEquals(0, CloudWork.fruitless(4, progress = true, stopped = false))
        org.junit.Assert.assertEquals(4, CloudWork.fruitless(4, progress = false, stopped = true))
        org.junit.Assert.assertEquals(5, CloudWork.fruitless(4, progress = false, stopped = false))
        // Only moving, renaming or deleting a folder has to wait for a backup.
        org.junit.Assert.assertTrue(CloudJob("刪除", source = "A").changesFolder)
        org.junit.Assert.assertTrue(CloudJob("改名", source = "A", target = "B").changesFolder)
        org.junit.Assert.assertFalse(CloudJob("複製", source = "A", target = "B").changesFolder)
        org.junit.Assert.assertFalse(CloudJob("移動", target = "B").changesFolder)
    }

    @Test fun loadsAheadInTheDirectionOfTheSwipe() {
        org.junit.Assert.assertEquals(listOf(6, 4, 7, 8), PlayerMath.preloadOrder(5, 1, false))
        org.junit.Assert.assertEquals(listOf(4, 6, 3, 2), PlayerMath.preloadOrder(5, -1, false))
        org.junit.Assert.assertEquals(listOf(6, 4), PlayerMath.preloadOrder(5, 1, true))
    }

    @Test fun renewsARejectedTokenOnce() {
        val tokens = ArrayDeque(listOf("old", "new", "never"))
        val forgotten = mutableListOf<String>()
        val used = CloudDrive.renewing({ tokens.removeFirst() }, { forgotten += it }) {
            if (it == "old") throw DriveHttpException(401, null, "expired") else it
        }
        assertEquals("new", used)
        assertEquals(listOf("old"), forgotten)
        val refused = runCatching {
            CloudDrive.renewing({ "x" }, {}) { throw DriveHttpException(403, null, "no") }
        }.exceptionOrNull()
        assertEquals(403, (refused as DriveHttpException).code)
    }

    @Test fun uploadWaitsUntilTheNetworkIsBack() {
        var asked = 0
        val (offset, count) = CloudDrive.recoverUpload(java.net.SocketException("gone"), 0, {}, { _, _ -> }) {
            if (++asked < 3) throw java.net.UnknownHostException("still gone") else 42L
        }
        assertEquals(42L, offset)
        assertEquals(3, count)
        // Five in a row at most; a refusal or the user's cancel ends it at once.
        asked = 0
        assertTrue(runCatching { CloudDrive.recoverUpload(java.net.SocketException("gone"), 0, {}, { _, _ -> }) {
            asked++; throw java.net.UnknownHostException("gone") } }.isFailure)
        assertEquals(5, asked)
        asked = 0
        listOf(DriveHttpException(404, null, "x"), java.io.InterruptedIOException("已取消")).forEach { e ->
            assertTrue(runCatching { CloudDrive.recoverUpload(e, 0, {}, { _, _ -> }) { asked++; 0L } }.isFailure)
        }
        assertEquals(0, asked)
        var renewed = 0
        CloudDrive.recoverUpload(DriveHttpException(401, null, "x"), 0, { renewed++ }, { _, _ -> }) { 0L }
        assertEquals(1, renewed)
    }

    @Test fun swipesChangeMediaWhileZoomedIn() {
        fun swipe(dy: Float, zoomed: Boolean, ms: Long, beyond: Float = 0f, dx: Float = 0f) =
            PlayerMath.verticalSwipe(dx, dy, 100f, zoomed, ms, beyond)
        // Not zoomed: as before, however slow.
        assertEquals(1, swipe(-200f, false, 900))
        assertEquals(-1, swipe(200f, false, 900))
        assertEquals(0, swipe(-80f, false, 100))
        // Zoomed: quick changes, slow only moves the picture unless past its edge.
        assertEquals(1, swipe(-200f, true, 200))
        assertEquals(-1, swipe(200f, true, 200))
        assertEquals(1, swipe(-600f, true, 500)) // a long swipe takes longer
        assertEquals(0, swipe(-300f, true, 600))
        assertEquals(0, swipe(-200f, true, 900))
        assertEquals(1, swipe(-400f, true, 900, beyond = -150f))
        assertEquals(0, swipe(-400f, true, 900, beyond = -50f))
        assertEquals(0, swipe(-200f, true, 200, dx = 190f))
    }
}
