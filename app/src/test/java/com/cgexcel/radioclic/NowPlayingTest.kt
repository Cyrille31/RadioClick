/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic

import com.cgexcel.radioclic.playback.NowPlaying
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Exemples relevés sur de vrais directs (décembre 2026). */
class NowPlayingTest {

    @Test
    fun titlesAreCleaned() {
        assertEquals("Dr Dre feat. Snoop Dogg - Still D.R.E", NowPlaying.parseIcy("StreamTitle='Dr Dre feat. Snoop Dogg - Still D.R.E §7807519';StreamUrl='';").text)
        assertEquals("Paroles d'auteurs || Philippe Gilbert || 18:58:35-19:54:05", NowPlaying.parseIcy("StreamTitle='Paroles d'auteurs || Philippe Gilbert || 18:58:35-19:54:05';").text)
        assertEquals("Samedi à 20h, concert de l'Orchestre national du Capitole", NowPlaying.parseIcy("StreamTitle=':-) Samedi à 20h, concert de l'Orchestre national du Capitole';").text)
        assertEquals("Europe 1 - La radio libre", NowPlaying.parseIcy("StreamTitle='Europe 1 - La radio libre';StreamUrl='';").text)
        // Numéros internes et textes vides : rien à afficher.
        assertNull(NowPlaying.parseIcy("StreamTitle='287635 - 404660';").text)
        assertNull(NowPlaying.parseIcy("StreamTitle='nrjaudio_314015 - nrjaudio_314015';").text)
        assertNull(NowPlaying.parseIcy("StreamTitle='9999999 - 9999999';").text)
        assertNull(NowPlaying.parseIcy("StreamTitle='';").text)
        assertEquals("SKYROCK - Le 16/20", NowPlaying.parseIcy("StreamTitle='SKYROCK - Le 16/20';StreamUrl='';").text)
    }

    @Test
    fun adsAreDetectedWithTheirDuration() {
        val ad = NowPlaying.parseIcy("StreamTitle='';StreamUrl='';adw_ad='true';durationMilliseconds='20035';adId='16556';insertionType='preroll';")
        assertEquals(20035L, ad.adMs)
        assertNull(ad.text)
        assertNull(NowPlaying.parseIcy("StreamTitle='Le Flash info de 19h';").adMs)
    }

    @Test
    fun radioFranceStationFromHls() {
        assertEquals("franceinter", NowPlaying.stationOfHls("https://stream.radiofrance.fr/franceinter/franceinter_hifi.m3u8?id=radiofrance"))
        assertEquals("fip", NowPlaying.stationOfHls("rclive://stream.radiofrance.fr/fip/fip_hifi.m3u8?id=radiofrance&rcback=15"))
        assertNull(NowPlaying.stationOfHls("https://stream.radiofrance.fr/fbtoulouse/fbtoulouse_hifi.m3u8"))
    }

    @Test
    fun icyMetadataIsSeparatedFromAudio() {
        val meta = "StreamTitle='Titre';".toByteArray()
        val blocks = (meta.size + 15) / 16
        val padded = meta.copyOf(blocks * 16)
        val stream = ByteArray(8) { 1 } + byteArrayOf(blocks.toByte()) + padded + ByteArray(8) { 2 } + byteArrayOf(0) + ByteArray(3) { 3 }
        val audio = java.io.ByteArrayOutputStream()
        val texts = mutableListOf<String>()
        val demuxer = NowPlaying.IcyDemuxer(8, { b, n -> audio.write(b, 0, n) }) { texts += it }
        // Envoi par petits morceaux, pour couper au milieu des blocs.
        stream.toList().chunked(5).forEach { part -> demuxer.feed(part.toByteArray(), part.size) }
        assertArrayEquals(ByteArray(8) { 1 } + ByteArray(8) { 2 } + ByteArray(3) { 3 }, audio.toByteArray())
        assertEquals(listOf("StreamTitle='Titre';"), texts)
    }

    @Test
    fun accentsWhateverTheEncoding() {
        val text = "StreamTitle='Été à Noël - Chérie';"
        assertEquals(text, NowPlaying.decodeIcy(text.toByteArray(Charsets.UTF_8)))
        assertEquals(text, NowPlaying.decodeIcy(text.toByteArray(Charsets.ISO_8859_1)))
        // Texte UTF-8 relu en Latin-1 avant envoi (« Ã© » au lieu de « é »).
        val doubled = String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        assertEquals(text, NowPlaying.decodeIcy(doubled.toByteArray(Charsets.UTF_8)))
        // Remplissage de fin de bloc ignoré.
        assertEquals("StreamTitle='A';", NowPlaying.decodeIcy("StreamTitle='A';".toByteArray() + ByteArray(5)))
    }
}
