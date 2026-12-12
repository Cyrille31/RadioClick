/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import com.cgexcel.radioclic.model.PlayItem
import com.cgexcel.radioclic.model.Tile
import com.cgexcel.radioclic.net.Http
import com.cgexcel.radioclic.net.AdFree
import com.cgexcel.radioclic.net.FeedResolver
import com.cgexcel.radioclic.net.toUserMessage
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Construit l'enchaînement d'une tuile au moment de l'appui. */
@OptIn(UnstableApi::class)
object PlaylistBuilder {

    /** Clé des extras de métadonnées : durée maximale (ms) d'un direct. */
    const val EXTRA_MAX_DURATION_MS = "radioclic.maxDurationMs"

    /** Clé des extras d'un direct lu au fil de l'eau : adresse de son enregistrement (pour reculer). */
    const val EXTRA_BUFFER_URL = "radioclic.bufferUrl"

    /** Clés des extras d'un direct réparable : identifiant de l'élément et nom de la station. */
    const val EXTRA_LIVE_ITEM_ID = "radioclic.liveItemId"
    const val EXTRA_STATION_NAME = "radioclic.stationName"

    /** Clés des extras d'un direct (historique) : adresse d'origine du flux, station Radio France d'une émission reprise. */
    const val EXTRA_LIVE_SOURCE = "radioclic.liveSource"
    const val EXTRA_REPLAY_STATION = "radioclic.replayStation"

    /** Clé des extras d'un direct Radio France : station (« franceinter »), pour afficher ce qui passe. */
    const val EXTRA_RF_STATION = "radioclic.rfStation"

    class Result(val mediaItems: List<MediaItem>, val messages: List<String>)

    private sealed class Resolved {
        /** [note] : message facultatif à afficher bien que l'élément soit lu. */
        class Ok(val item: MediaItem, val note: String? = null) : Resolved()
        class Skipped(val message: String) : Resolved()
    }

    /** Résout tous les éléments en parallèle, puis les garde dans l'ordre. */
    /** Réglages de lecture utiles à la construction. */
    data class Options(
        val skipAds: Boolean = true,
        val liveRewindMinutes: Int = 0,
        /** Jour choisi dans le planning ; null : le plus récent (comportement habituel). */
        val day: LocalDate? = null,
    )

    /** Clés des extras d'un épisode de podcast (historique d'écoute). */
    const val EXTRA_EPISODE_KEY = "radioclic.episodeKey"
    const val EXTRA_EPISODE_TITLE = "radioclic.episodeTitle"
    const val EXTRA_PUB_DATE = "radioclic.pubDate"

    /** Métadonnées d'un épisode de podcast, communes aux tuiles et à l'historique. */
    fun episodeMetadata(
        show: String,
        tileTitle: String,
        key: String,
        episodeTitle: String,
        pubDate: Long?,
        image: String?,
    ): MediaMetadata {
        // La date et l'heure de l'épisode sont toujours affichées, quand le flux les donne.
        val dated = pubDate?.let { "${shortDate(it)} · $episodeTitle" } ?: episodeTitle
        return MediaMetadata.Builder()
            .setTitle(show)
            .setArtist(dated)
            .setAlbumTitle(tileTitle)
            .setArtworkUri(image?.let(Uri::parse))
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
            .setExtras(
                Bundle().apply {
                    putString(EXTRA_EPISODE_KEY, key)
                    putString(EXTRA_EPISODE_TITLE, episodeTitle)
                    pubDate?.let { putLong(EXTRA_PUB_DATE, it) }
                },
            )
            .build()
    }

    /** Clé des extras : élément repris dans le direct (créneau passé, pas un vrai direct). */
    const val EXTRA_REPLAY = "radioclic.replay"

    private val paris: ZoneId = ZoneId.of("Europe/Paris")

    /** Jour demandé s'il n'est pas aujourd'hui (heure de Paris), sinon null. */
    private fun pastDay(options: Options): LocalDate? =
        options.day?.takeIf { it != LocalDate.now(paris) }

    suspend fun build(tile: Tile, options: Options = Options()): Result = coroutineScope {
        val resolved = tile.items.mapIndexed { index, item ->
            async { resolve(tile, item, index, options) }
        }.awaitAll()
        Result(
            mediaItems = resolved.filterIsInstance<Resolved.Ok>().map { it.item },
            messages = resolved.mapNotNull {
                when (it) {
                    is Resolved.Skipped -> it.message
                    is Resolved.Ok -> it.note
                }
            },
        )
    }

    private suspend fun resolve(tile: Tile, item: PlayItem, index: Int, options: Options): Resolved {
        val label = item.title.ifBlank { "Élément ${index + 1}" }
        return try {
            when (item) {
                is PlayItem.Podcast -> resolvePodcast(tile, item, label, index, options)
                is PlayItem.Live -> pastDay(options)
                    ?.let { Resolved.Skipped("« $label » : direct ignoré pour un autre jour") }
                    ?: resolveLive(tile, item, label, index, options)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Resolved.Skipped("« $label » sauté : ${e.toUserMessage()}")
        }
    }

    private suspend fun resolvePodcast(
        tile: Tile,
        item: PlayItem.Podcast,
        label: String,
        index: Int,
        options: Options,
    ): Resolved {
        val skipAds = options.skipAds
        if (!item.hasSource) return Resolved.Skipped("« $label » sauté : émission non choisie")
        val feed = FeedResolver.fetchWithCompanions(item.feedUrl, item.appleId)
        val past = pastDay(options)
        val episode = if (past != null) {
            // Planning : l'épisode paru ce jour-là (le dernier du jour s'il y en a plusieurs).
            feed.episodes.firstOrNull { e -> e.pubDate?.let { Instant.ofEpochMilli(it).atZone(paris).toLocalDate() } == past }
                ?: return Resolved.Skipped("« $label » : pas d'épisode le ${dayFormat.format(past)}")
        } else {
            feed.episodes.firstOrNull()
                ?: return Resolved.Skipped("« $label » sauté : aucun épisode dans le flux")
        }
        // Épisode du jour pas encore en ligne, mais émission déjà diffusée : reprise dans le direct.
        var note: String? = null
        if (past == null) {
            // Station de l'émission : d'après le flux, sinon d'après l'annuaire Apple.
            val hint = if (BroadcastReplay.stationFor(feed.author) == null) item.appleId?.let { FeedResolver.authorFor(it) } else null
            val older = episode.pubDate?.let { "l'épisode du ${shortDate(it)}" } ?: "le dernier épisode"
            when (val decision = BroadcastReplay.decide(feed, stationHint = hint)) {
                is BroadcastReplay.Decision.Replay ->
                    return Resolved.Ok(replayItem(tile, item, label, index, decision.plan, item.imageUrl ?: feed.imageUrl))
                is BroadcastReplay.Decision.NotYetAired -> {
                    val at = timeFormat.format(Instant.ofEpochSecond(decision.startSec).atZone(ZoneId.systemDefault()))
                    if (item.onlyToday) return Resolved.Skipped("« $label » : pas encore diffusé aujourd'hui ($at)")
                    note = "« $label » d'aujourd'hui pas encore diffusé ($at) : lecture de $older."
                }
                is BroadcastReplay.Decision.Impossible -> {
                    if (item.onlyToday) return Resolved.Skipped("« $label » pas encore en ligne (${decision.reason})")
                    note = "« $label » d'aujourd'hui pas encore en ligne, reprise du direct impossible " +
                        "(${decision.reason}) : lecture de $older."
                }
                BroadcastReplay.Decision.NotNeeded -> Unit
            }
        }
        if (past == null && item.onlyToday && !isToday(episode.pubDate)) {
            return Resolved.Skipped("« $label » pas encore en ligne")
        }
        val metadata = episodeMetadata(
            show = label,
            tileTitle = tile.title,
            key = episode.audioUrl,
            episodeTitle = episode.title,
            pubDate = episode.pubDate,
            image = episode.imageUrl ?: item.imageUrl ?: feed.imageUrl,
        )
        return Resolved.Ok(
            MediaItem.Builder()
                .setMediaId("${item.id}#$index")
                .setUri(if (skipAds) AdFree.resolve(episode.audioUrl) else episode.audioUrl)
                .setMediaMetadata(metadata)
                .build(),
            note,
        )
    }

    private fun replayItem(
        tile: Tile,
        item: PlayItem.Podcast,
        label: String,
        index: Int,
        plan: BroadcastReplay.Plan,
        image: String?,
    ): MediaItem {
        val start = Instant.ofEpochSecond(plan.startSec).atZone(ZoneId.systemDefault())
        val metadata = MediaMetadata.Builder()
            .setTitle(label)
            .setArtist("Aujourd'hui ${timeFormat.format(start)} · repris du direct")
            .setAlbumTitle(tile.title)
            .setArtworkUri(image?.let(Uri::parse))
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
            .setExtras(
                Bundle().apply {
                    putBoolean(EXTRA_REPLAY, true)
                    putString(EXTRA_REPLAY_STATION, plan.station)
                },
            )
            .build()
        return MediaItem.Builder()
            .setMediaId("${item.id}#$index")
            .setUri(LiveTimeshift.replayUrl(plan.station, plan.startSec, plan.endSec))
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .setMediaMetadata(metadata)
            .build()
    }

    private val timeFormat = DateTimeFormatter.ofPattern("HH'h'mm", Locale.FRENCH)

    private val dayFormat = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.FRENCH)

    private suspend fun resolveLive(
        tile: Tile,
        item: PlayItem.Live,
        label: String,
        index: Int,
        options: Options,
    ): Resolved {
        if (item.streamUrl.isBlank()) return Resolved.Skipped("« $label » sauté : aucune adresse de flux")
        val original = item.streamUrl.trim()
        val rewind = options.liveRewindMinutes
        // Flux HLS Radio France : sans publicité au lancement, et permet de reculer dans le direct.
        val hls = when {
            LiveTimeshift.isRadioFranceHls(original) -> original
            options.skipAds || rewind > 0 -> AdFree.resolveLive(original).takeIf { it != original }
            else -> null
        }
        val direct = if (hls == null) resolveStreamPlaylist(original) else null
        // Autres radios : flux MP3 / AAC enregistré pendant l'écoute pour pouvoir reculer.
        val format = if (direct != null && rewind > 0) LiveBuffer.probe(direct) else null
        val buffered = format != null
        val url = when {
            hls != null && rewind > 0 -> LiveTimeshift.wrap(hls, rewind)
            hls != null -> hls
            // Démarrage immédiat sur le flux reçu, enregistré en même temps.
            buffered -> LiveBuffer.teeUrl(direct!!, rewind)
            else -> direct!!
        }
        val extras = Bundle()
        extras.putString(EXTRA_LIVE_SOURCE, original)
        hls?.let(NowPlaying::stationOfHls)?.let { extras.putString(EXTRA_RF_STATION, it) }
        item.maxMinutes?.takeIf { it > 0 }?.let { extras.putLong(EXTRA_MAX_DURATION_MS, it * 60_000L) }
        if (buffered) extras.putString(EXTRA_BUFFER_URL, LiveBuffer.playlistUrl(direct!!, rewind))
        if (hls == null && !buffered) {
            // Flux ordinaire : s'il a été déplacé, le service pourra le retrouver (StreamRepair).
            extras.putString(EXTRA_LIVE_ITEM_ID, item.id)
            extras.putString(EXTRA_STATION_NAME, label)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(label)
            .setArtist("En direct")
            .setAlbumTitle(tile.title)
            .setArtworkUri(item.imageUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
            .setExtras(extras)
            .build()
        return Resolved.Ok(
            MediaItem.Builder()
                .setMediaId("${item.id}#$index")
                .setUri(url)
                .apply {
                    when {
                        hls != null -> setMimeType(MimeTypes.APPLICATION_M3U8)
                        format == "aac" -> setMimeType(MimeTypes.AUDIO_AAC)
                        format == "mp3" -> setMimeType(MimeTypes.AUDIO_MPEG)
                    }
                }
                .setMediaMetadata(metadata)
                .build(),
        )
    }

    private val shortDateFormat = DateTimeFormatter.ofPattern("EEE d MMM, HH'h'mm", Locale.FRENCH)

    private fun shortDate(millis: Long): String =
        shortDateFormat.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

    /** Les fichiers .pls / .m3u ne sont pas lus directement : on en extrait la première URL. */
    private suspend fun resolveStreamPlaylist(url: String): String {
        val path = Uri.parse(url).path?.lowercase() ?: return url
        if (!path.endsWith(".pls") && !path.endsWith(".m3u")) return url
        val text = Http.getText(url)
        return text.lineSequence()
            .map { it.trim() }
            .map { line -> if (line.startsWith("http", ignoreCase = true)) line else line.substringAfter('=', "").trim() }
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
            ?: throw IOException("liste de lecture radio vide")
    }

    private fun isToday(pubDate: Long?): Boolean {
        if (pubDate == null) return false
        val zone = ZoneId.systemDefault()
        return Instant.ofEpochMilli(pubDate).atZone(zone).toLocalDate() == LocalDate.now(zone)
    }
}
