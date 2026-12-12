/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.model

import kotlinx.serialization.Serializable

/**
 * Épisode écouté : on garde seulement de quoi le retrouver (adresse audio) et
 * l'endroit où l'écoute s'est arrêtée, jamais le fichier lui-même.
 */
@Serializable
data class HistoryEntry(
    /** Identifiant stable de l'épisode : son adresse audio d'origine. */
    val key: String,
    /** Émission (titre de l'élément de la tuile, ex. « Journal de 8h »). */
    val show: String,
    val episode: String,
    val tile: String = "",
    val imageUrl: String? = null,
    /** Adresse lue (éventuellement sans publicité). */
    val audioUrl: String,
    val pubDate: Long? = null,
    val durationMs: Long = 0,
    val positionMs: Long = 0,
    val lastPlayedAt: Long = 0,
    val finished: Boolean = false,
    /** « episode » (podcast) ou « live » (direct, ou émission reprise du direct). */
    val kind: String = KIND_EPISODE,
    /** Direct Radio France (« franceinter ») : on peut y revenir à une heure passée. */
    val station: String? = null,
    /** Direct : heure écoutée (ms Unix) au moment de l'arrêt ; 0 si inconnue. */
    val wallClockMs: Long = 0,
) {
    val isLive: Boolean get() = kind == KIND_LIVE

    /** Reprise possible : commencé, ni au tout début ni terminé. */
    val resumable: Boolean
        get() = !isLive && !finished && positionMs >= MIN_RESUME_MS

    /** Direct Radio France encore disponible à l'heure où l'écoute s'était arrêtée. */
    fun liveResumable(now: Long = System.currentTimeMillis()): Boolean =
        isLive && station != null && wallClockMs > 0 && now - wallClockMs in 0..LIVE_MAX_AGE_MS

    companion object {
        const val MIN_RESUME_MS = 30_000L
        /** En deçà de cette durée restante, l'épisode est considéré comme terminé. */
        const val END_MARGIN_MS = 30_000L

        const val KIND_EPISODE = "episode"
        const val KIND_LIVE = "live"

        /** Les directs Radio France restent disponibles environ 24 h ; marge de sécurité. */
        const val LIVE_MAX_AGE_MS = 22L * 3600 * 1000
    }
}
