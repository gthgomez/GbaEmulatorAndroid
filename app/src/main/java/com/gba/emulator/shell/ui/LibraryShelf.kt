package com.gba.emulator.shell.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gba.emulator.shell.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PAGE_SIZE = 6

private class LocalCover : ActivityResultContracts.GetContent() {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
internal fun LibraryShelf(
    library: GameLibrary,
    activeId: String?,
    enabled: Boolean,
    open: (Uri, String?) -> Unit,
    resume: () -> Unit,
    scan: (Uri) -> Unit,
    report: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    var coverVersion by remember { mutableIntStateOf(0) }
    val games = remember(version, enabled) { library.games() }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(LibraryFilter.All) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var coverId by rememberSaveable { mutableStateOf<String?>(null) }
    var writingCover by remember { mutableStateOf(false) }
    val ready = enabled && !writingCover
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) scan(it)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val expected = selected
        selected = null
        if (uri != null) open(uri, expected)
    }
    fun setCover(id: String, uri: Uri?) {
        writingCover = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { library.updateCover(id, uri) }
                coverVersion++
            } catch (_: Exception) {
                report("Cover unavailable. Choose a local image up to 4 MB and 8192 pixels per side.")
            } finally {
                writingCover = false
            }
        }
    }
    val cover = rememberLauncherForActivityResult(LocalCover()) { uri ->
        if (uri != null) coverId?.let { setCover(it, uri) }
        coverId = null
    }
    fun play(game: LibraryGame) {
        if (activeId == game.id) resume() else open(Uri.parse(game.uri), game.id)
    }
    val recent = games.filter { it.lastPlayed > 0 }.maxByOrNull { it.lastPlayed }
    if (activeId == null && recent != null) {
        Button(onClick = { play(recent) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
            Text("Continue · ${recent.id.take(8)} · ${recent.name}", maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(
            enabled = ready,
            onClick = {
                selected = null
                picker.launch(arrayOf("*/*"))
            },
            modifier = Modifier.weight(1f),
        ) { Text(stringResource(R.string.open_rom)) }
        OutlinedButton(
            enabled = ready,
            onClick = { folder.launch(null) },
            modifier = Modifier.weight(1f),
        ) { Text("Add folder") }
    }
    if (games.isEmpty()) {
        Text("Open a game you own or choose a folder containing .gba files. Games stay in place.",
            style = MaterialTheme.typography.bodyMedium)
        return
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(128) },
                label = { Text("Search your games") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LibraryFilter.entries.forEach { option ->
                    FilterChip(selected = option == filter, onClick = { filter = option }, label = { Text(option.name) })
                }
            }
            val visible = remember(games, query, filter) { games.matching(query, filter) }
            var page by remember(query, filter, visible.size) { mutableIntStateOf(0) }
            if (visible.isEmpty()) {
                Text(when {
                    query.isNotBlank() -> "No matching games"
                    filter == LibraryFilter.Recent -> "Play a game to see it here."
                    else -> "Tap a star to add a favorite."
                })
            }
            for (game in visible.drop(page * PAGE_SIZE).take(PAGE_SIZE)) key(game.id) {
                var menu by remember { mutableStateOf(false) }
                val image by produceState<ImageBitmap?>(null, game.id, coverVersion) {
                    value = withContext(Dispatchers.IO) { library.cover(game.id)?.asImageBitmap() }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).clickable(enabled = ready, onClickLabel = "Play ${game.name} · ${game.id.take(8)}") { play(game) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Surface(
                            Modifier.size(48.dp), shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            val art = image
                            if (art != null) Image(art, null, contentScale = ContentScale.Crop)
                            else Box(contentAlignment = Alignment.Center) {
                                Text(game.name.take(2).uppercase(), fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                        }
                        Column {
                            Text(game.name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val minutes = game.playedMillis / 60000
                            val time = when {
                                game.lastPlayed == 0L -> "New"
                                minutes == 0L -> "<1 min"
                                minutes < 60 -> "$minutes min"
                                else -> "${minutes / 60} h ${minutes % 60} min"
                            }
                            val title = game.title.takeUnless { it.isBlank() || it == game.name || it == "Unknown" }
                            Text(listOfNotNull(game.id.take(8), title, time).joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    IconButton(enabled = ready, onClick = {
                        library.favorite(game)
                        version++
                    }) {
                        Icon(
                            if (game.favorite) Icons.Filled.Star else Icons.Outlined.StarOutline,
                            if (game.favorite) "Remove ${game.name} from favorites" else "Favorite ${game.name}",
                            tint = if (game.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Box {
                        IconButton(enabled = ready, onClick = { menu = true }) {
                            Icon(Icons.Filled.MoreVert, "Options for ${game.name}")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Relink game") }, onClick = {
                                menu = false
                                selected = game.id
                                picker.launch(arrayOf("*/*"))
                            })
                            DropdownMenuItem(text = { Text("Choose local cover") }, onClick = {
                                menu = false
                                coverId = game.id
                                cover.launch("image/*")
                            })
                            if (image != null) DropdownMenuItem(text = { Text("Remove cover") }, onClick = {
                                menu = false
                                setCover(game.id, null)
                            })
                            DropdownMenuItem(text = { Text("Reset speed and audio") }, onClick = {
                                menu = false
                                resetGamePreferences(context, game.id)
                                report("Speed and audio reset for ${game.name}.")
                            })
                        }
                    }
                }
            }
            if (visible.size > PAGE_SIZE) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { page-- }, enabled = page > 0) { Text("Back") }
                    Text("${page + 1} / ${(visible.size + PAGE_SIZE - 1) / PAGE_SIZE}")
                    TextButton(onClick = { page++ }, enabled = (page + 1) * PAGE_SIZE < visible.size) { Text("Next") }
                }
            }
        }
    }
}
