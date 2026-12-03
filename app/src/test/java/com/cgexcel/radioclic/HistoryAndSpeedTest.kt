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
}
