/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.playback

import com.cgexcel.radioclic.net.Http
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * « En ce moment » sur un direct : titre de la chanson, émission ou message défilant
 * (comme l'écran d'un autoradio), et signalement des publicités.
 *
 * Deux sources : les métadonnées ICY envoyées dans le flux par la plupart des radios
 * (« StreamTitle='Artiste - Titre'; »), et le service public de Radio France.
 */
object NowPlaying {

    /**
     * Texte d'un bloc ICY : les radios l'envoient en UTF-8 ou dans l'ancien codage occidental
     * (Latin-1 / Windows-1252) selon les serveurs. UTF-8 s'il est valide, sinon Windows-1252 ;
     * un texte « doublement codé » (« Ã© » pour « é ») est aussi réparé.
     */
    fun decodeIcy(bytes: ByteArray): String {
        val utf8 = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            null
        }
        val text = utf8 ?: String(bytes, java.nio.charset.Charset.forName("windows-1252"))
        return repairDoubleEncoding(text).trimEnd('\u0000')
    }

    private val doubleEncoded = Regex("[ÂÃ][\u0080-\u00BF]")

    /** « Ã©tÃ© » → « été » : texte UTF-8 relu par erreur en Latin-1 avant d'être envoyé. */
    fun repairDoubleEncoding(text: String): String {
        if (!doubleEncoded.containsMatchIn(text)) return text
        if (text.any { it.code > 0xFF }) return text
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            text
        }
    }

    /** Contenu d'un bloc ICY : texte à afficher, et durée de la publicité qui commence (ms). */
    data class Icy(val text: String?, val adMs: Long?)

    private val pair = Regex("(\\w+)='(.*?)';(?=\\s*\\w+='|\\s*$)", RegexOption.DOT_MATCHES_ALL)

    /** Lit un bloc ICY brut (« StreamTitle='…';StreamUrl='';adw_ad='true';durationMilliseconds='20035'; »). */
    fun parseIcy(raw: String): Icy {
        val text = raw.trim().trimEnd('\u0000')
        val values = pair.findAll(if (text.endsWith(";")) text else "$text;")
            .associate { it.groupValues[1].lowercase() to it.groupValues[2] }
        val ad = values["adw_ad"]?.equals("true", ignoreCase = true) == true
        val adMs = if (ad) values["durationmilliseconds"]?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_AD_MS else null
        return Icy(text = if (ad) null else clean(values["streamtitle"]), adMs = adMs)
    }

    /** Publicité signalée sans durée : durée supposée. */
    private const val DEFAULT_AD_MS = 30_000L

    /**
     * Texte lisible, ou null s'il n'apporte rien : vide, simples numéros internes
     * (« 287635 - 404660 », « nrjaudio_314015 »), suffixe technique (« … §7807519 »).
     */
    fun clean(title: String?): String? {
        var t = title?.trim() ?: return null
        t = t.replace(Regex("\\s*§\\d+\\s*$"), "")
            .removePrefix(":-)").trim()
            .trim('-', ' ', '|')
        if (t.isEmpty()) return null
        val parts = t.split(Regex("\\s+-\\s+")).map { it.trim() }
        if (parts.all { it.isEmpty() || it.all(Char::isDigit) || it.startsWith("nrjaudio_") }) return null
        if (parts.size == 2 && parts[0] == parts[1]) t = parts[0]
        return t
    }

    /** Numéros des stations dans le service « en direct » de Radio France. */
    private val radioFranceIds = mapOf(
        "franceinter" to 1, "franceinfo" to 2, "francemusique" to 4,
        "franceculture" to 5, "mouv" to 6, "fip" to 7,
    )

    fun isRadioFranceStation(slug: String?): Boolean = slug in radioFranceIds

    /** Station Radio France d'une adresse de direct HLS (« …/franceinter/franceinter_hifi.m3u8 »). */
    fun stationOfHls(url: String): String? =
        Regex("stream\\.radiofrance\\.fr/([a-z]+)/").find(url)?.groupValues?.get(1)?.takeIf(::isRadioFranceStation)

    data class Live(val text: String?, val refreshMs: Long)

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Ce qui passe sur une station Radio France : la chanson (« Artiste • Titre ») sur
     * les stations musicales, sinon le nom de l'émission en cours.
     */
    suspend fun radioFrance(slug: String): Live {
        val id = radioFranceIds[slug] ?: return Live(null, 60_000)
        val song = fetch("https://api.radiofrance.fr/livemeta/live/$id/transistor_musical_player")
        val songText = song?.now("secondLine")?.takeIf { " • " in it }
        val show = if (songText == null) {
            fetch("https://api.radiofrance.fr/livemeta/live/$id/webrf_${slug}_player")
                ?.now("firstLine")?.trim()?.takeIf { it.isNotEmpty() && !it.equals("Le direct", ignoreCase = true) }
        } else {
            null
        }
        val refresh = ((song?.get("delayToRefresh") as? JsonPrimitive)?.longOrNull ?: 30_000L).coerceIn(10_000L, 60_000L)
        return Live(songText ?: show, refresh)
    }

    private suspend fun fetch(url: String): JsonObject? = runCatching {
        json.parseToJsonElement(Http.getText(url)) as? JsonObject
    }.getOrNull()

    private fun JsonObject.now(key: String): String? =
        ((this["now"] as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull

    /**
     * Sépare les métadonnées ICY du son : le serveur insère tous les [metaint] octets
     * d'audio un octet de longueur (× 16) puis le bloc de texte.
     */
    class IcyDemuxer(
        private val metaint: Int,
        private val onAudio: (ByteArray, Int) -> Unit,
        private val onMeta: (String) -> Unit,
    ) {
        private var untilMeta = metaint
        private var metaLeft = -1
        private var meta = java.io.ByteArrayOutputStream()

        fun feed(buf: ByteArray, n: Int) {
            var i = 0
            while (i < n) {
                when {
                    metaLeft > 0 -> {
                        val take = minOf(metaLeft, n - i)
                        meta.write(buf, i, take)
                        i += take
                        metaLeft -= take
                        if (metaLeft == 0) finishMeta()
                    }
                    untilMeta == 0 -> {
                        metaLeft = (buf[i].toInt() and 0xFF) * 16
                        i++
                        if (metaLeft == 0) finishMeta()
                    }
                    else -> {
                        val take = minOf(untilMeta, n - i)
                        onAudio(buf.copyOfRange(i, i + take), take)
                        i += take
                        untilMeta -= take
                    }
                }
            }
        }

        private fun finishMeta() {
            val bytes = meta.toByteArray()
            meta = java.io.ByteArrayOutputStream()
            metaLeft = -1
            untilMeta = metaint
            if (bytes.isNotEmpty()) onMeta(decodeIcy(bytes))
        }
    }
}
