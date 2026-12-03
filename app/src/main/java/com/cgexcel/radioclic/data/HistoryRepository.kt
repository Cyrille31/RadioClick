/*
 * RadioClic — CGExcel — Cyrille Gindre — © 2026 — MIT + BAL 1.0
 */
package com.cgexcel.radioclic.data

import android.content.Context
import android.util.AtomicFile
import com.cgexcel.radioclic.model.HistoryEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

/**
 * Historique des épisodes écoutés (les plus récents d'abord), dans un fichier à part
 * de la configuration : il n'est ni exporté ni importé avec les tuiles.
 */
class HistoryRepository private constructor(context: Context) {

    private val file = AtomicFile(File(context.applicationContext.filesDir, "history.json"))
    private val lock = Any()
    private val serializer = ListSerializer(HistoryEntry.serializer())
    private val _entries = MutableStateFlow<List<HistoryEntry>?>(null)
    private val pendingWrite = MutableStateFlow<List<HistoryEntry>?>(null)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Épisodes écoutés, du plus récent au plus ancien. */
    val entries: StateFlow<List<HistoryEntry>?> = _entries.asStateFlow()

    init {
        ioScope.launch { current() }
        ioScope.launch {
            pendingWrite.filterNotNull().conflate().collect { list ->
                runCatching {
                    val out = file.startWrite()
                    try {
                        out.write(ConfigJson.encodeToString(serializer, list).toByteArray(Charsets.UTF_8))
                        file.finishWrite(out)
                    } catch (e: Exception) {
                        file.failWrite(out)
                        throw e
                    }
                }
            }
        }
    }

    fun current(): List<HistoryEntry> = _entries.value ?: synchronized(lock) {
        _entries.value ?: read().also { _entries.value = it }
    }

    fun find(key: String): HistoryEntry? = current().firstOrNull { it.key == key }

    /** Ajoute ou met à jour un épisode, placé en tête de liste. */
    fun record(entry: HistoryEntry) = update { list -> listOf(entry) + list.filter { it.key != entry.key } }

    fun remove(key: String) = update { list -> list.filter { it.key != key } }

    fun clear() = update { emptyList() }

    private fun update(transform: (List<HistoryEntry>) -> List<HistoryEntry>) {
        synchronized(lock) {
            val updated = transform(current()).take(MAX_ENTRIES)
            _entries.value = updated
            pendingWrite.value = updated
        }
    }

    private fun read(): List<HistoryEntry> {
        if (!file.baseFile.exists()) return emptyList()
        return runCatching {
            ConfigJson.decodeFromString(serializer, file.readFully().toString(Charsets.UTF_8))
        }.getOrElse { emptyList() }
    }

    companion object {
        private const val MAX_ENTRIES = 50

        @Volatile
        private var instance: HistoryRepository? = null

        fun get(context: Context): HistoryRepository =
            instance ?: synchronized(this) {
                instance ?: HistoryRepository(context).also { instance = it }
            }
    }
}
