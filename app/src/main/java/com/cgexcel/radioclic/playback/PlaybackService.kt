/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.cgexcel.radioclic.MainActivity
import com.cgexcel.radioclic.R
import com.cgexcel.radioclic.data.ConfigJson
import com.cgexcel.radioclic.data.ConfigRepository
import com.cgexcel.radioclic.data.HistoryRepository
import com.cgexcel.radioclic.model.HistoryEntry
import com.cgexcel.radioclic.model.PlayItem
import com.cgexcel.radioclic.model.Tile
import com.cgexcel.radioclic.net.Http
import com.cgexcel.radioclic.net.StreamRepair
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Service de lecture : ExoPlayer + MediaSession (arrière-plan, notification,
 * écran de verrouillage, Bluetooth, focus audio).
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private val scope = MainScope()
    private var loadJob: Job? = null

    /** Temps de lecture écoulé (ms) de l'élément en cours, pour les directs à durée limitée. */
    private var elapsedOnItemMs = 0L

    private val history by lazy { HistoryRepository.get(this) }

    /** Identifiant de l'élément en cours : une simple mise à jour de ses textes n'est pas un changement d'élément. */
    private var lastMediaId: String? = null

    /** Mise à jour périodique de « ce qui passe » sur un direct Radio France. */
    private var nowPlayingJob: Job? = null

    /** Lecteur de remplacement pendant une publicité signalée (musique FIP). */
    private var filler: ExoPlayer? = null
    private var adEndJob: Job? = null

    /** Dernier état connu de l'épisode en cours (mis à jour chaque seconde), pour l'historique. */
    private var lastSnapshot: HistoryEntry? = null
    private var ticksSinceSave = 0

    /** Temps réellement écouté sur l'élément en cours (un direct n'entre dans l'historique qu'après quelques secondes). */
    private var playedOnItemMs = 0L

    override fun onCreate() {
        super.onCreate()
        // Efface un éventuel enregistrement laissé par un arrêt brutal.
        LiveBuffer.init(cacheDir)

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(LiveTimeshift.Source.Factory(dataSourceFactory)))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(playerListener)

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setCallback(SessionCallback())
            .setSessionActivity(openApp)
            .build()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_notification)
            },
        )

        startDurationWatcher()

        // Titres et publicités signalés dans le flux d'un direct enregistré au fil de l'eau.
        LiveBuffer.onIcy = { src, raw -> scope.launch { onRecorderIcy(src, raw) } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        LiveBuffer.onIcy = null
        endAdBreak()
        filler?.release()
        filler = null
        saveProgress()
        LiveBuffer.stop()
        scope.cancel()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /** Lance une tuile : remplace l'enchaînement en cours. */
    private suspend fun playTile(tile: Tile, day: java.time.LocalDate? = null) {
        val name = tile.title.ifBlank { "la tuile" }
        if (tile.items.isEmpty()) {
            AppMessages.show(this, "« $name » ne contient aucun élément à lire.")
            return
        }
        if (!Http.isOnline(this)) {
            AppMessages.show(this, "Pas de connexion réseau : impossible de lancer « $name ».")
            return
        }
        player.pause()

        val config = runCatching { ConfigRepository.get(this).load() }.getOrNull()
        val options = PlaylistBuilder.Options(
            skipAds = config?.skipAds ?: true,
            liveRewindMinutes = config?.liveRewindMinutes ?: 15,
            day = day,
        )
        val result = PlaylistBuilder.build(tile, options)
        if (result.messages.isNotEmpty()) {
            AppMessages.show(this, result.messages.joinToString("\n"))
        }
        if (result.mediaItems.isEmpty()) {
            player.stop()
            player.clearMediaItems()
            AppMessages.show(this, "Rien à lire pour « $name ».")
            return
        }
        elapsedOnItemMs = 0
        player.setMediaItems(result.mediaItems, 0, C.TIME_UNSET)
        player.prepare()
        player.play()
    }

    /** Relance un épisode de l'historique, là où l'écoute s'était arrêtée. */
    private fun playEpisode(entry: HistoryEntry) {
        if (!Http.isOnline(this)) {
            AppMessages.show(this, "Pas de connexion réseau : impossible de reprendre « ${entry.show} ».")
            return
        }
        saveProgress()
        if (entry.isLive) {
            playLiveFromHistory(entry)
            return
        }
        val item = MediaItem.Builder()
            .setMediaId("history#${entry.key}")
            .setUri(entry.audioUrl)
            .setMediaMetadata(
                PlaylistBuilder.episodeMetadata(
                    show = entry.show,
                    tileTitle = entry.tile,
                    key = entry.key,
                    episodeTitle = entry.episode,
                    pubDate = entry.pubDate,
                    image = entry.imageUrl,
                ),
            )
            .build()
        elapsedOnItemMs = 0
        player.setMediaItems(listOf(item), 0, if (entry.resumable) entry.positionMs else 0)
        player.prepare()
        player.play()
    }

    /**
     * Direct de l'historique : Radio France garde environ 24 h de direct, on reprend donc
     * à l'heure où l'écoute s'était arrêtée ; sinon (autre radio, ou trop ancien), au direct.
     */
    private fun playLiveFromHistory(entry: HistoryEntry) {
        val station = entry.station
        if (station != null && entry.liveResumable()) {
            // Quelques secondes avant l'arrêt, pour retrouver le fil.
            val fromSec = entry.wallClockMs / 1000 - LIVE_RESUME_REWIND_SEC
            val at = java.time.format.DateTimeFormatter.ofPattern("HH'h'mm", java.util.Locale.FRENCH)
                .format(java.time.Instant.ofEpochMilli(entry.wallClockMs).atZone(java.time.ZoneId.systemDefault()))
            val item = MediaItem.Builder()
                .setMediaId("history#${entry.key}")
                .setUri(LiveTimeshift.replayUrl(station, fromSec, fromSec + LIVE_RESUME_SPAN_SEC))
                .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                .setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(entry.show)
                        .setArtist("Reprise · depuis $at")
                        .setAlbumTitle(entry.tile)
                        .setArtworkUri(entry.imageUrl?.let(android.net.Uri::parse))
                        .setIsPlayable(true)
                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                        .setExtras(
                            Bundle().apply {
                                putBoolean(PlaylistBuilder.EXTRA_REPLAY, true)
                                putString(PlaylistBuilder.EXTRA_REPLAY_STATION, station)
                                entry.audioUrl.takeIf { it.isNotBlank() }?.let { putString(PlaylistBuilder.EXTRA_LIVE_SOURCE, it) }
                            },
                        )
                        .build(),
                )
                .build()
            elapsedOnItemMs = 0
            player.setMediaItems(listOf(item), 0, C.TIME_UNSET)
            player.prepare()
            player.play()
            return
        }
        if (entry.audioUrl.isBlank()) {
            AppMessages.show(this, "« ${entry.show} » ne peut plus être repris.")
            return
        }
        AppMessages.show(
            this,
            if (station != null) "« ${entry.show} » : l'heure écoutée n'est plus disponible, reprise au direct."
            else "« ${entry.show} » : cette radio ne garde pas les heures passées, reprise au direct.",
        )
        val tile = Tile(
            title = entry.tile.ifBlank { entry.show },
            items = listOf(PlayItem.Live(title = entry.show, streamUrl = entry.audioUrl, imageUrl = entry.imageUrl)),
        )
        loadJob?.cancel()
        loadJob = scope.launch { playTile(tile) }
    }

    /**
     * Direct rattrapé en lecture accélérée : retour à la vitesse normale (on ne peut pas
     * aller plus vite que le direct lui-même).
     */
    private fun catchUpReached() {
        if (player.playbackParameters.speed == 1f || isEpisode(player.currentMediaItem)) return
        if (!player.isCurrentMediaItemLive) return
        val offset = player.currentLiveOffset
        if (offset == C.TIME_UNSET || offset > CATCH_UP_EDGE_MS) return
        player.setPlaybackSpeed(1f)
        AppMessages.show(this, "Direct rattrapé : retour à la vitesse normale.")
    }

    /** Vitesse choisie pour les podcasts ; les directs (et reprises du direct) restent à vitesse normale. */
    private fun applySpeed() {
        val speed = if (isEpisode(player.currentMediaItem)) {
            ConfigRepository.get(this).config.value?.podcastSpeed ?: 1f
        } else {
            1f
        }
        if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
    }

    private fun isEpisode(item: MediaItem?): Boolean =
        item?.mediaMetadata?.extras?.getString(PlaylistBuilder.EXTRA_EPISODE_KEY) != null

    /** État actuel de l'élément en cours, pour l'historique ; null s'il n'y a rien à garder. */
    private fun snapshot(): HistoryEntry? {
        val item = player.currentMediaItem ?: return null
        val meta = item.mediaMetadata
        val extras = meta.extras ?: return null
        val key = extras.getString(PlaylistBuilder.EXTRA_EPISODE_KEY) ?: return liveSnapshot(item)
        val position = player.currentPosition.coerceAtLeast(0)
        // Rien d'écouté (erreur, élément sauté tout de suite) : pas d'entrée.
        if (position < 1_000 && history.find(key) == null) return null
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        return HistoryEntry(
            key = key,
            show = meta.title?.toString().orEmpty(),
            episode = extras.getString(PlaylistBuilder.EXTRA_EPISODE_TITLE) ?: meta.artist?.toString().orEmpty(),
            tile = meta.albumTitle?.toString().orEmpty(),
            imageUrl = meta.artworkUri?.toString(),
            audioUrl = item.localConfiguration?.uri?.toString() ?: key,
            pubDate = extras.getLong(PlaylistBuilder.EXTRA_PUB_DATE, 0L).takeIf { it > 0 },
            durationMs = duration,
            positionMs = position,
            lastPlayedAt = System.currentTimeMillis(),
            finished = duration > 0 && position >= duration - HistoryEntry.END_MARGIN_MS,
        )
    }

    /**
     * Direct (ou émission reprise du direct) : station, adresse du flux et heure écoutée,
     * pour y revenir plus tard. Une entrée par station et par émission.
     */
    private fun liveSnapshot(item: MediaItem): HistoryEntry? {
        val meta = item.mediaMetadata
        val extras = meta.extras ?: return null
        val replayStation = extras.getString(PlaylistBuilder.EXTRA_REPLAY_STATION)
        val source = extras.getString(PlaylistBuilder.EXTRA_LIVE_SOURCE)
        val station = extras.getString(PlaylistBuilder.EXTRA_RF_STATION) ?: replayStation
            ?: source?.let(NowPlaying::stationOfHls)
        if (source == null && station == null) return null
        if (playedOnItemMs < MIN_LIVE_LISTEN_MS) return null
        val show = meta.title?.toString().orEmpty()
        val artist = meta.artist?.toString().orEmpty()
        val detail = when {
            artist.startsWith("En direct · ") -> artist.removePrefix("En direct · ")
            artist.isNotBlank() && artist != "En direct" -> artist
            else -> "En direct"
        }
        return HistoryEntry(
            key = "live:${station ?: source}:$show",
            show = show,
            episode = detail,
            tile = meta.albumTitle?.toString().orEmpty(),
            imageUrl = meta.artworkUri?.toString(),
            audioUrl = source.orEmpty(),
            lastPlayedAt = System.currentTimeMillis(),
            kind = HistoryEntry.KIND_LIVE,
            station = station,
            wallClockMs = wallClock(),
        )
    }

    /** Heure réellement écoutée : d'après l'horodatage du direct HLS, sinon maintenant. */
    private fun wallClock(): Long {
        val timeline = player.currentTimeline
        if (!timeline.isEmpty && player.currentMediaItemIndex < timeline.windowCount) {
            val window = timeline.getWindow(player.currentMediaItemIndex, androidx.media3.common.Timeline.Window())
            if (window.windowStartTimeMs != C.TIME_UNSET) return window.windowStartTimeMs + player.currentPosition
        }
        return System.currentTimeMillis()
    }

    /** Enregistre où en est l'épisode en cours (ou le dernier connu). */
    private fun saveProgress(finished: Boolean = false) {
        val entry = (snapshot() ?: lastSnapshot) ?: return
        history.record(if (finished && !entry.isLive) entry.copy(finished = true) else entry)
        ticksSinceSave = 0
    }

    /** Épisode déjà commencé : reprise là où l'écoute s'était arrêtée. */
    private fun resumeIfStarted(item: MediaItem?) {
        val key = item?.mediaMetadata?.extras?.getString(PlaylistBuilder.EXTRA_EPISODE_KEY) ?: return
        val entry = history.find(key)?.takeIf { it.resumable } ?: return
        // Déjà positionné (reprise depuis l'historique) : rien à faire.
        if (player.currentPosition > 5_000) return
        player.seekTo(entry.positionMs)
        AppMessages.show(this, "« ${entry.show} » repris à ${formatClock(entry.positionMs)}.")
    }

    private fun formatClock(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, (total % 3600) / 60, total % 60) else "%d:%02d".format(total / 60, total % 60)
    }

    private fun stopAndClear() {
        endAdBreak()
        nowPlayingJob?.cancel()
        saveProgress()
        player.stop()
        player.clearMediaItems()
        LiveBuffer.stop()
    }

    /** Passe à l'élément suivant quand un direct a atteint sa durée maximale. */
    private fun startDurationWatcher() {
        scope.launch {
            var pausedMs = 0L
            while (isActive) {
                delay(1_000)
                // Historique : position de l'épisode (ou heure du direct) en cours, enregistrée toutes les 10 s d'écoute.
                if (player.isPlaying) playedOnItemMs += 1_000
                catchUpReached()
                snapshot()?.let { lastSnapshot = it }
                if (player.isPlaying && lastSnapshot != null && ++ticksSinceSave >= 10) saveProgress()
                // Pause prolongée : l'enregistrement d'un direct est arrêté et ses fichiers supprimés
                // (il reprend au direct à la relecture).
                pausedMs = if (player.playWhenReady || !LiveBuffer.isRecording) 0 else pausedMs + 1_000
                if (pausedMs > MAX_BUFFER_PAUSE_MS) {
                    LiveBuffer.stop()
                    pausedMs = 0
                }
                val maxMs = player.currentMediaItem?.maxDurationMs() ?: continue
                if (!player.isPlaying) continue
                elapsedOnItemMs += 1_000
                if (elapsedOnItemMs >= maxMs) {
                    elapsedOnItemMs = 0
                    if (player.hasNextMediaItem()) player.seekToNextMediaItem() else stopAndClear()
                }
            }
        }
    }

    private fun MediaItem.maxDurationMs(): Long? =
        mediaMetadata.extras?.getLong(PlaylistBuilder.EXTRA_MAX_DURATION_MS, 0L)?.takeIf { it > 0 }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Même élément (textes « en ce moment » mis à jour, passage sur l'enregistrement) : on continue.
            val same = mediaItem != null && mediaItem.mediaId == lastMediaId
            lastMediaId = mediaItem?.mediaId
            if (!same) {
                // Épisode précédent : dernier état connu, terminé s'il est allé jusqu'au bout.
                lastSnapshot?.let { previous ->
                    val done = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && !previous.isLive
                    history.record(if (done) previous.copy(finished = true) else previous)
                }
                lastSnapshot = null
                ticksSinceSave = 0
                playedOnItemMs = 0
                applySpeed()
                resumeIfStarted(mediaItem)
                elapsedOnItemMs = 0
                endAdBreak()
                startNowPlaying(mediaItem)
            }
            // L'enregistrement ne sert qu'au direct en cours : libéré dès qu'on passe à autre chose.
            val uri = mediaItem?.localConfiguration?.uri
            if (uri == null || !LiveBuffer.handles(uri)) LiveBuffer.stop()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) saveProgress()
        }

        override fun onMetadata(metadata: androidx.media3.common.Metadata) {
            // Direct lu directement (sans enregistrement) : métadonnées ICY fournies par le lecteur, à l'heure.
            for (i in 0 until metadata.length()) {
                val entry = metadata.get(i) as? androidx.media3.extractor.metadata.icy.IcyInfo ?: continue
                val raw = NowPlaying.decodeIcy(entry.rawMetadata).ifBlank { "StreamTitle='${entry.title.orEmpty()}';" }
                handleIcy(NowPlaying.parseIcy(raw), lagMs = 0)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) endAdBreak()
            // Pause sur un direct lu au fil de l'eau : à la reprise, on repart d'où l'on s'était arrêté.
            val extras = player.currentMediaItem?.mediaMetadata?.extras
            if (extras?.getString(PlaylistBuilder.EXTRA_BUFFER_URL) == null) {
                teePausedAt = null
                return
            }
            if (!playWhenReady) {
                teePausedAt = System.currentTimeMillis()
            } else {
                val paused = teePausedAt?.let { System.currentTimeMillis() - it } ?: 0
                teePausedAt = null
                if (paused > 2_000) shiftToBuffer(paused)
            }
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) = applyPendingShift()

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) applyPendingShift()
            if (playbackState == Player.STATE_ENDED) {
                saveProgress(finished = true)
                lastSnapshot = null
                stopAndClear()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // Trop longtemps en arrière (pause plus longue que l'enregistrement) : retour au direct.
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && tryRepair()) return
            skipAfterError(error)
        }
    }

    // --- En ce moment / publicités des directs ------------------------------

    /** Bloc ICY reçu par l'enregistrement : utile seulement si l'on écoute ce flux au direct. */
    private fun onRecorderIcy(src: String, raw: String) {
        val uri = player.currentMediaItem?.localConfiguration?.uri ?: return
        if (!LiveBuffer.isTee(uri) || uri.getQueryParameter("src") != src) return
        // Le son reçu est entendu un peu plus tard (tampon du lecteur) : on attend d'autant.
        val lag = (player.bufferedPosition - player.currentPosition).coerceIn(0, 10_000)
        handleIcy(NowPlaying.parseIcy(raw), lag)
    }

    private fun handleIcy(icy: NowPlaying.Icy, lagMs: Long) {
        val mediaId = player.currentMediaItem?.mediaId
        scope.launch {
            if (lagMs > 0) delay(lagMs)
            if (player.currentMediaItem?.mediaId != mediaId) return@launch
            val ad = icy.adMs
            if (ad != null) {
                startAdBreak(ad)
            } else if (icy.text != null) {
                endAdBreak()
                setNowPlaying(icy.text)
            }
        }
    }

    /** Affiche ce qui passe sur le direct (mini-lecteur, notification, écran de la voiture). */
    private fun setNowPlaying(text: String) {
        val item = player.currentMediaItem ?: return
        val meta = item.mediaMetadata
        if (meta.mediaType != androidx.media3.common.MediaMetadata.MEDIA_TYPE_RADIO_STATION) return
        val artist = "En direct · $text"
        if (meta.artist?.toString() == artist) return
        player.replaceMediaItem(
            player.currentMediaItemIndex,
            item.buildUpon().setMediaMetadata(meta.buildUpon().setArtist(artist).build()).build(),
        )
    }

    /** Direct Radio France : émission ou chanson en cours, mise à jour régulièrement. */
    private fun startNowPlaying(item: MediaItem?) {
        nowPlayingJob?.cancel()
        val slug = item?.mediaMetadata?.extras?.getString(PlaylistBuilder.EXTRA_RF_STATION) ?: return
        val mediaId = item.mediaId
        nowPlayingJob = scope.launch {
            while (isActive && player.currentMediaItem?.mediaId == mediaId) {
                val live = runCatching { NowPlaying.radioFrance(slug) }.getOrNull()
                live?.text?.let(::setNowPlaying)
                delay(live?.refreshMs ?: 60_000)
            }
        }
    }

    /**
     * Publicité signalée par la radio : son du direct coupé pendant sa durée, et, au choix,
     * musique de FIP (sans publicité) à la place. Le direct continue en silence derrière.
     */
    private fun startAdBreak(durationMs: Long) {
        val mode = ConfigRepository.get(this).config.value?.liveAdMode ?: "music"
        if (mode == "off" || !player.playWhenReady) return
        adEndJob?.cancel()
        player.volume = 0f
        if (mode == "music") {
            val f = filler ?: ExoPlayer.Builder(this)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                    /* handleAudioFocus = */ false,
                )
                .build()
                .also { filler = it }
            if (!f.isPlaying) {
                f.setMediaItem(MediaItem.Builder().setUri(FILLER_URL).setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8).build())
                f.prepare()
                f.play()
            }
        }
        setNowPlaying(if (mode == "music") "publicité remplacée par FIP" else "publicité (son coupé)")
        adEndJob = scope.launch {
            delay(durationMs + 500)
            endAdBreak()
        }
    }

    private fun endAdBreak() {
        val active = adEndJob != null
        adEndJob?.cancel()
        adEndJob = null
        filler?.stop()
        if (active) player.volume = 1f
    }

    /** Début de la pause d'un direct lu au fil de l'eau. */
    private var teePausedAt: Long? = null

    /** Retard à appliquer une fois la liste de l'enregistrement chargée. */
    private var pendingShiftMs: Long? = null

    /**
     * Direct lu au fil de l'eau → enregistrement : remplace l'élément par la liste locale
     * et recule de [behindMs] par rapport au direct (au plus jusqu'au début de l'enregistrement).
     */
    private fun shiftToBuffer(behindMs: Long) {
        val index = player.currentMediaItemIndex
        val item = player.currentMediaItem ?: return
        val meta = item.mediaMetadata
        val bufferUrl = meta.extras?.getString(PlaylistBuilder.EXTRA_BUFFER_URL) ?: return
        val extras = Bundle(meta.extras).apply { remove(PlaylistBuilder.EXTRA_BUFFER_URL) }
        pendingShiftMs = behindMs
        player.replaceMediaItem(
            index,
            item.buildUpon()
                .setUri(bufferUrl)
                .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                .setMediaMetadata(meta.buildUpon().setExtras(extras).build())
                .build(),
        )
        player.prepare()
    }

    private fun applyPendingShift() {
        val behind = pendingShiftMs ?: return
        if (!player.isCurrentMediaItemLive || player.currentTimeline.isEmpty) return
        val window = player.currentTimeline.getWindow(player.currentMediaItemIndex, androidx.media3.common.Timeline.Window())
        if (window.defaultPositionMs == C.TIME_UNSET) return
        pendingShiftMs = null
        player.seekTo((window.defaultPositionMs - behind).coerceAtLeast(0))
    }

    /** Directs déjà réparés (ou tentés) depuis le démarrage du service : une seule tentative chacun. */
    private val repairAttempts = mutableSetOf<String>()

    /**
     * Flux introuvable : cherche sa nouvelle adresse sur le même serveur. Si elle existe,
     * relance la lecture et met la tuile à jour. Vrai si une tentative est lancée.
     */
    private fun tryRepair(): Boolean {
        val index = player.currentMediaItemIndex
        val item = player.currentMediaItem ?: return false
        val extras = item.mediaMetadata.extras ?: return false
        val itemId = extras.getString(PlaylistBuilder.EXTRA_LIVE_ITEM_ID) ?: return false
        val station = extras.getString(PlaylistBuilder.EXTRA_STATION_NAME) ?: return false
        val oldUrl = item.localConfiguration?.uri?.toString() ?: return false
        if (!repairAttempts.add(itemId)) return false
        scope.launch {
            val newUrl = runCatching { StreamRepair.findMoved(oldUrl, station) }.getOrNull()
            if (newUrl == null || player.currentMediaItem?.mediaId != item.mediaId) {
                if (player.currentMediaItem?.mediaId == item.mediaId) skipAfterError(null)
                return@launch
            }
            player.replaceMediaItem(index, item.buildUpon().setUri(newUrl).build())
            player.prepare()
            player.play()
            ConfigRepository.get(this@PlaybackService).update { config ->
                config.copy(
                    tiles = config.tiles.map { tile ->
                        tile.copy(
                            items = tile.items.map {
                                if (it is PlayItem.Live && it.id == itemId) it.copy(streamUrl = newUrl) else it
                            },
                        )
                    },
                )
            }
            AppMessages.show(this@PlaybackService, "« $station » a changé d'adresse : tuile mise à jour.")
        }
        return true
    }

    /** Élément illisible : passe au suivant, ou arrête s'il n'y en a pas. */
    private fun skipAfterError(error: PlaybackException?) {
        val title = player.currentMediaItem?.mediaMetadata?.title ?: "élément"
        val reason = if (error == null || error.errorCode in 2000..2999) "réseau ou flux indisponible" else "format non lisible"
        if (player.hasNextMediaItem()) {
            AppMessages.show(this, "« $title » sauté : $reason.")
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        } else {
            AppMessages.show(this, "« $title » : lecture impossible ($reason).")
            stopAndClear()
        }
    }

    private inner class SessionCallback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (controller.packageName != packageName) return super.onConnect(session, controller)
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(CMD_PLAY_TILE, Bundle.EMPTY))
                .add(SessionCommand(CMD_LIVE_SHIFT, Bundle.EMPTY))
                .add(SessionCommand(CMD_PLAY_EPISODE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == CMD_LIVE_SHIFT) {
                shiftToBuffer(args.getLong(KEY_BEHIND_MS, 0L).coerceAtLeast(0))
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == CMD_PLAY_EPISODE) {
                val entry = args.getString(KEY_EPISODE_JSON)?.let {
                    runCatching { ConfigJson.decodeFromString(HistoryEntry.serializer(), it) }.getOrNull()
                } ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                loadJob?.cancel()
                playEpisode(entry)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction != CMD_PLAY_TILE) {
                return super.onCustomCommand(session, controller, customCommand, args)
            }
            val tile = args.getString(KEY_TILE_JSON)?.let {
                runCatching { ConfigJson.decodeFromString(Tile.serializer(), it) }.getOrNull()
            } ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
            val day = args.getLong(KEY_EPOCH_DAY, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
                ?.let(java.time.LocalDate::ofEpochDay)

            val done = SettableFuture.create<SessionResult>()
            loadJob?.cancel()
            loadJob = scope.launch {
                try {
                    playTile(tile, day)
                } finally {
                    done.set(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return done
        }
    }

    companion object {
        /** Commande personnalisée : lancer une tuile (JSON dans KEY_TILE_JSON). */
        const val CMD_PLAY_TILE = "com.cgexcel.radioclic.PLAY_TILE"

        /** Commande personnalisée : passer d'un direct au fil de l'eau à son enregistrement, en retard de KEY_BEHIND_MS. */
        const val CMD_LIVE_SHIFT = "com.cgexcel.radioclic.LIVE_SHIFT"
        const val KEY_BEHIND_MS = "behindMs"
        const val KEY_TILE_JSON = "tile"

        /** Direct de l'historique : reprise quelques secondes avant l'arrêt, sur une plage qui s'allonge jusqu'au direct. */
        private const val LIVE_RESUME_REWIND_SEC = 5L
        private const val LIVE_RESUME_SPAN_SEC = 12L * 3600

        /** Écart au direct (ms) en dessous duquel le rattrapage accéléré s'arrête (≈ position « en direct » des listes HLS). */
        private const val CATCH_UP_EDGE_MS = 15_000L

        /** Écoute minimale d'un direct avant qu'il entre dans l'historique. */
        private const val MIN_LIVE_LISTEN_MS = 5_000L

        /** Musique jouée pendant une publicité signalée : FIP, sans publicité. */
        private const val FILLER_URL = "https://stream.radiofrance.fr/fip/fip_hifi.m3u8?id=radiofrance"

        /** Commande personnalisée : relancer un épisode de l'historique (JSON dans KEY_EPISODE_JSON). */
        const val CMD_PLAY_EPISODE = "com.cgexcel.radioclic.PLAY_EPISODE"
        const val KEY_EPISODE_JSON = "episode"

        /** Pause au-delà de laquelle l'enregistrement d'un direct est abandonné. */
        private const val MAX_BUFFER_PAUSE_MS = 30L * 60 * 1000

        /** Jour choisi dans le planning (LocalDate.toEpochDay), facultatif. */
        const val KEY_EPOCH_DAY = "epochDay"
    }
}
