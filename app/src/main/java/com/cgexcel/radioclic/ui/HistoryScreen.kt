/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.cgexcel.radioclic.model.HistoryEntry
import com.cgexcel.radioclic.net.StationPodcasts
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Historique : derniers épisodes écoutés, à reprendre là où l'écoute s'était arrêtée. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(vm: AppViewModel) {
    val entries by vm.historyEntries.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    /** Direct qui ne peut pas être repris à l'heure : choix parmi les émissions de la radio. */
    var podcastsFor by remember { mutableStateOf<HistoryEntry?>(null) }
    val list = entries.orEmpty()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Historique") },
                navigationIcon = {
                    IconButton(onClick = vm::back) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Retour")
                    }
                },
                actions = {
                    if (list.isNotEmpty()) {
                        IconButton(onClick = { confirmClear = true }) {
                            Icon(Icons.Filled.DeleteSweep, contentDescription = "Effacer l'historique")
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (list.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(Icons.Filled.History, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(12.dp))
                Text(
                    "Les émissions et les directs que vous écoutez s'afficheront ici, pour les reprendre là où vous vous étiez arrêté.",
                    textAlign = TextAlign.Center,
                )
            }
            return@Scaffold
        }
        LazyColumn(
            Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item {
                Text(
                    "Touchez une émission pour la reprendre là où vous vous étiez arrêté, si elle est encore en ligne.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            items(list, key = { it.key }) { entry ->
                HistoryRow(
                    entry,
                    onClick = {
                        if (entry.isLive && !entry.liveResumable()) podcastsFor = entry else vm.resume(entry)
                    },
                    onForget = { vm.forget(entry) },
                )
                HorizontalDivider()
            }
        }
    }

    podcastsFor?.let { live ->
        StationPodcastsDialog(
            live = live,
            onLive = {
                podcastsFor = null
                vm.resume(live)
            },
            onEpisode = { found ->
                podcastsFor = null
                vm.resume(vm.historyEntryFor(found, live))
            },
            onDismiss = { podcastsFor = null },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Effacer l'historique ?") },
            text = { Text("La liste des émissions écoutées et les positions de reprise seront oubliées.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    vm.clearHistory()
                }) { Text("Effacer") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Annuler") } },
        )
    }
}

@Composable
private fun HistoryRow(entry: HistoryEntry, onClick: () -> Unit, onForget: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
            Icon(if (entry.isLive) Icons.Filled.Radio else Icons.Filled.Podcasts, null)
            if (entry.imageUrl != null) {
                AsyncImage(
                    model = entry.imageUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.show,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(entry.episode, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val published = entry.pubDate?.let { "Paru " + dayLabel(it) }
            val progress = when {
                entry.isLive && entry.liveResumable() -> "Reprise à l'heure écoutée : " + dayLabel(entry.wallClockMs)
                entry.isLive && entry.station != null ->
                    "Écouté " + dayLabel(entry.wallClockMs.takeIf { it > 0 } ?: entry.lastPlayedAt) + " · direct ou podcasts"
                entry.isLive -> "Écouté " + dayLabel(entry.lastPlayedAt) + " · direct ou podcasts"
                entry.finished -> "Écouté en entier"
                entry.durationMs > 0 -> "${formatTime(entry.positionMs)} / ${formatTime(entry.durationMs)}"
                else -> "Arrêté à ${formatTime(entry.positionMs)}"
            }
            Text(
                listOfNotNull(published, progress).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!entry.isLive && !entry.finished && entry.durationMs > 0) {
                LinearProgressIndicator(
                    progress = { (entry.positionMs.toFloat() / entry.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                )
            }
        }
        IconButton(onClick = onForget) {
            Icon(Icons.Filled.Close, contentDescription = "Retirer de l'historique")
        }
    }
}

private val dayFormat = DateTimeFormatter.ofPattern("EEE d MMM, HH'h'mm", Locale.FRENCH)

/** « aujourd'hui 08h00 », « hier 08h00 », sinon « lun. 1 déc., 08h00 ». */
private fun dayLabel(millis: Long): String {
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(millis).atZone(zone)
    val today = LocalDate.now(zone)
    val time = DateTimeFormatter.ofPattern("HH'h'mm", Locale.FRENCH).format(at)
    return when (at.toLocalDate()) {
        today -> "aujourd'hui $time"
        today.minusDays(1) -> "hier $time"
        else -> dayFormat.format(at)
    }
}

/**
 * Direct d'une radio qui ne garde pas ses heures passées : reprise au direct, ou une
 * de ses émissions publiées en podcast autour de l'heure d'écoute.
 */
@Composable
private fun StationPodcastsDialog(
    live: HistoryEntry,
    onLive: () -> Unit,
    onEpisode: (StationPodcasts.Found) -> Unit,
    onDismiss: () -> Unit,
) {
    val at = live.wallClockMs.takeIf { it > 0 } ?: live.lastPlayedAt
    var found by remember { mutableStateOf<List<StationPodcasts.Found>?>(null) }
    LaunchedEffect(live.key) {
        found = runCatching { StationPodcasts.around(live.show, at) }.getOrDefault(emptyList())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(live.show) },
        text = {
            Column {
                Text(
                    "Écouté ${dayLabel(at)}. " +
                        (if (live.station != null) "Cette heure n'est plus disponible dans le direct : " else "Cette radio ne garde pas ses heures passées : ") +
                        "reprenez le direct, ou une de ses émissions publiées en podcast autour de cette heure.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                val list = found
                when {
                    list == null -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                    }
                    list.isEmpty() -> Text("Aucune émission de cette radio trouvée en podcast autour de cette heure.")
                    else -> LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(list, key = { it.episode.audioUrl }) { f ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onEpisode(f) }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val image = f.episode.imageUrl ?: f.podcast.artwork
                                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Filled.Podcasts, null)
                                    if (image != null) {
                                        AsyncImage(
                                            model = image,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(RoundedCornerShape(6.dp)),
                                        )
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(f.podcast.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(f.episode.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val details = listOfNotNull(
                                        f.episode.pubDate?.let { "Paru " + dayLabel(it) },
                                        f.episode.durationSec?.let { formatTime(it * 1000L) },
                                    ).joinToString(" · ")
                                    Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onLive) { Text("Reprendre au direct") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}
