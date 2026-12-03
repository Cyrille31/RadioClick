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
) {
    /** Reprise possible : commencé, ni au tout début ni terminé. */
    val resumable: Boolean
        get() = !finished && positionMs >= MIN_RESUME_MS

    companion object {
        const val MIN_RESUME_MS = 30_000L
        /** En deçà de cette durée restante, l'épisode est considéré comme terminé. */
        const val END_MARGIN_MS = 30_000L
    }
}
