package com.jimmy0933.myplayer

import org.junit.Assert.*
import org.junit.Test

class CloudListCacheTest {
    private val day = 24L * 60 * 60 * 1000

    @Test fun aSavedListIsOnlyTrustedWithAMarkAndForADay() {
        val read = CloudListCache.Account(emptyList(), emptySet(), "7", 1_000)
        assertTrue(read.usable(1_000))
        assertTrue(read.usable(1_000 + day - 1))
        assertFalse(read.usable(1_000 + day))
        // The phone's clock was set back.
        assertFalse(read.usable(500))
        assertFalse(read.copy(mark = null).usable(1_000))
    }
}
