/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.net

import com.cgexcel.radioclic.model.Episode
import com.cgexcel.radioclic.model.ITunesPodcast
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs

/**
 * Émissions publiées en podcast par une radio, autour d'une heure d'écoute : sert à
 * retrouver dans l'historique ce qu'on écoutait sur un direct qui ne garde pas ses heures passées.
 */
object StationPodcasts {

    data class Found(val podcast: ITunesPodcast, val episode: Episode)

    /** Podcasts examinés au plus (un flux téléchargé pour chacun). */
    private const val MAX_SHOWS = 10

    /** Épisodes parus de 6 h avant à 36 h après l'écoute (mise en ligne souvent différée). */
    private const val BEFORE_MS = 6L * 3600 * 1000
    private const val AFTER_MS = 36L * 3600 * 1000

    suspend fun around(stationName: String, atMs: Long): List<Found> = coroutineScope {
        val shows = showsOf(stationName)
        shows.map { podcast ->
            async {
                val feed = runCatching { FeedResolver.fetch(podcast.feedUrl.orEmpty(), podcast.collectionId.takeIf { it > 0 }) }
                    .getOrNull() ?: return@async emptyList()
                feed.episodes
                    .filter { e -> e.pubDate?.let { it in (atMs - BEFORE_MS)..(atMs + AFTER_MS) } == true }
                    .map { Found(podcast, it) }
            }
        }.awaitAll().flatten()
            .distinctBy { it.episode.audioUrl }
            // Les plus proches de l'heure d'écoute d'abord, en préférant ceux parus après.
            .sortedBy { found ->
                val delta = found.episode.pubDate!! - atMs
                if (delta >= 0) delta else abs(delta) * 3
            }
            .take(25)
    }

    /** Podcasts dont l'éditeur est la station (« RTL », « Radio Présence » pour « Radio Présence Toulouse »…). */
    private suspend fun showsOf(stationName: String): List<ITunesPodcast> {
        val station = norm(stationName)
        if (station.isEmpty()) return emptyList()
        val terms = buildList {
            add(stationName)
            station.split(' ').take(2).joinToString(" ").takeIf { it != station }?.let(::add)
        }
        val results = terms.flatMap { runCatching { PodcastSearch.search(it) }.getOrDefault(emptyList()) }
        return results
            .filter { isSameStation(station, norm(it.artistName.orEmpty())) }
            .distinctBy { it.collectionId }
            .take(MAX_SHOWS)
    }

    /** Vrai si l'éditeur [artist] est la station [station] (noms normalisés). */
    fun isSameStation(station: String, artist: String): Boolean {
        if (station.isEmpty() || artist.isEmpty()) return false
        return artist == station || station.startsWith("$artist ") || artist.startsWith("$station ")
    }

    fun norm(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
}
