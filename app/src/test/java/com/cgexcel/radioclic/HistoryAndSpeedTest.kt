/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic

import com.cgexcel.radioclic.model.HistoryEntry
import com.cgexcel.radioclic.ui.formatSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryAndSpeedTest {

    private val entry = HistoryEntry(
        key = "https://a/ep.mp3",
        show = "Journal de 8h",
        episode = "Le journal du 3 décembre",
        audioUrl = "https://a/ep.mp3",
        durationMs = 20 * 60_000L,
    )

    @Test
    fun resumeOnlyWhenStartedAndNotFinished() {
        assertFalse(entry.copy(positionMs = 10_000).resumable)
        assertTrue(entry.copy(positionMs = 12 * 60_000L).resumable)
        assertFalse(entry.copy(positionMs = 12 * 60_000L, finished = true).resumable)
    }

    @Test
    fun speedLabels() {
        assertEquals("1×", formatSpeed(1f))
        assertEquals("1,2×", formatSpeed(1.2f))
        assertEquals("1,5×", formatSpeed(1.5f))
        assertEquals("1,75×", formatSpeed(1.75f))
        assertEquals("2×", formatSpeed(2f))
        assertEquals("0,8×", formatSpeed(0.8f))
    }

    @Test
    fun liveCanBeResumedAtTheListenedTimeOnlyOnRadioFranceAndRecently() {
        val now = 1_800_000_000_000L
        val live = HistoryEntry(
            key = "live:franceinter:France Inter", show = "France Inter", episode = "En direct",
            audioUrl = "https://icecast.radiofrance.fr/franceinter-hifi.aac",
            kind = HistoryEntry.KIND_LIVE, station = "franceinter", wallClockMs = now - 3 * 3600_000L,
        )
        assertTrue(live.liveResumable(now))
        assertFalse(live.resumable)
        assertFalse(live.copy(wallClockMs = now - 23 * 3600_000L).liveResumable(now))
        assertFalse(live.copy(station = null).liveResumable(now))
        assertFalse(entry.liveResumable(now))
    }
}

class StationPodcastsTest {
    @Test
    fun publisherMatchesTheStation() {
        val n = com.cgexcel.radioclic.net.StationPodcasts::norm
        val same = com.cgexcel.radioclic.net.StationPodcasts::isSameStation
        assertEquals("radio presence toulouse", n("Radio Présence Toulouse"))
        assertTrue(same(n("Radio Présence Toulouse"), n("Radio Présence")))
        assertTrue(same(n("RTL"), n("RTL")))
        assertTrue(same(n("Europe 1"), n("Europe 1")))
        assertFalse(same(n("RTL"), n("RTL2")))
        assertFalse(same(n("Radio Classique"), n("France Culture")))
    }
}
