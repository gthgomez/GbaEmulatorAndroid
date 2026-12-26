package com.gba.emulator.shell.ui

import java.io.IOException

internal data class LibraryGame(
    val id: String,
    val name: String,
    val title: String,
    val uri: String,
    val favorite: Boolean = false,
    val lastPlayed: Long = 0,
    val playedMillis: Long = 0,
)

internal enum class LibraryFilter { All, Recent, Favorites }

internal fun List<LibraryGame>.matching(query: String, filter: LibraryFilter): List<LibraryGame> {
    val term = query.trim()
    val games = filter { game ->
        (game.name.contains(term, ignoreCase = true) || game.title.contains(term, ignoreCase = true) ||
            (term.length >= 6 && game.id.startsWith(term, ignoreCase = true))) &&
            when (filter) {
                LibraryFilter.All -> true
                LibraryFilter.Recent -> game.lastPlayed > 0
                LibraryFilter.Favorites -> game.favorite
            }
    }
    return if (filter == LibraryFilter.Recent) games.sortedByDescending { it.lastPlayed }
    else games.sortedWith(compareBy<LibraryGame, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
}

internal fun requireMatchingGame(expected: String?, actual: String) {
    if (expected != null && expected != actual) throw IOException("Different game. Select the original file to relink.")
}

internal fun coverSample(width: Int, height: Int): Int {
    require(width in 1..8192 && height in 1..8192)
    var sample = 1
    while (maxOf(width, height) > 192 * sample) sample *= 2
    return sample
}

// A fresh interval starts after each pause. Checkpoint time periodically for process death.
internal class PlayInterval(private var start: Long) {
    fun elapsed(now: Long): Long {
        val delta = (now - start).coerceAtLeast(0)
        start = now
        return delta
    }
}
