package com.gba.emulator.shell.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LibraryEntriesTest {
    private val alpha = LibraryGame("a", "Adventure", "HERO", "doc1", favorite = true, lastPlayed = 10)
    private val beta = LibraryGame("b", "battle", "WAR", "doc2", lastPlayed = 55)
    private val newGame = LibraryGame("c", "Cloud", "PLANE", "doc3", favorite = true)
    private val games = listOf(newGame, beta, alpha)

    @Test fun recentExcludesNeverPlayedAndOrdersNewestFirst() {
        assertEquals(listOf(beta, alpha), games.matching("", LibraryFilter.Recent))
        assertEquals(listOf(alpha, beta, newGame), games.matching("", LibraryFilter.All))
        assertEquals(listOf(alpha, newGame), games.matching("", LibraryFilter.Favorites))
    }

    @Test fun searchMatchesHeaderAndFileAndRespectsFilters() {
        assertEquals(listOf(alpha), games.matching(" hero ", LibraryFilter.Favorites))
        assertEquals(listOf(beta), games.matching("BATT", LibraryFilter.Recent))
        assertTrue(games.matching("Cloud", LibraryFilter.Recent).isEmpty())
        assertTrue(emptyList<LibraryGame>().matching("", LibraryFilter.All).isEmpty())
    }

    @Test fun wrongGameIsRejectedBeforeReplacingAnExistingLink() {
        requireMatchingGame(null, "abc")
        requireMatchingGame("abc", "abc")
        assertThrows(IOException::class.java) { requireMatchingGame("abc", "def") }
    }

    @Test fun oversizedAndUndecodableArtworkIsRejected() {
        assertEquals(1, coverSample(192, 150))
        assertEquals(64, coverSample(8192, 4000))
        assertThrows(IllegalArgumentException::class.java) { coverSample(-1, 12) }
        assertThrows(IllegalArgumentException::class.java) { coverSample(640, 8193) }
    }

    @Test fun activeIntervalsExcludePausedTimeAndDoNotCountCheckpointsTwice() {
        val first = PlayInterval(0)
        val beforePause = first.elapsed(30_000) + first.elapsed(32_000)
        val resumed = PlayInterval(200_000)
        assertEquals(34_000L, beforePause + resumed.elapsed(202_000))
    }
}
