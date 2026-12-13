package com.lagradost.quicknovel

import android.content.Context
import com.lagradost.quicknovel.DataStore.getSharedPrefs
import com.lagradost.quicknovel.mvvm.logError

/** Shared by normal editor saves, legacy migration and guarded imports in this process. */
internal val ttsOverrideWriteLock = Any()

internal sealed interface TTSOverrideImportCommit {
    data class Saved(val collections: TTSOverrideCollections) : TTSOverrideImportCommit
    data class Changed(val collections: TTSOverrideCollections) : TTSOverrideImportCommit
    data object Failed : TTSOverrideImportCommit
}

/** Only the destination local key can be written by commit; the catalog is metadata, not rule storage. */
internal class TTSOverrideImportStore(
    private val bookId: String,
    private val snapshot: () -> Map<String, String>,
    private val write: (String, String) -> Unit,
    private val onCommitted: () -> Unit = {},
    private val reportError: (Throwable) -> Unit = {},
) {
    constructor(context: Context, bookId: String, onCommitted: () -> Unit = {}) : this(
        bookId,
        snapshot = {
            context.applicationContext.getSharedPrefs().all.mapNotNull { (key, value) ->
                (value as? String)?.let { key to it }
            }.toMap()
        },
        write = { key, value ->
            context.applicationContext.getSharedPrefs().edit().putString(key, value).apply()
        },
        onCommitted = onCommitted,
        reportError = ::logError,
    )

    fun register(info: TTSOverrideBookInfo) {
        require(info.bookId == bookId)
        val key = "$TTS_OVERRIDE_BOOKS/$bookId"
        val old = snapshot()[key]
        val previous = old?.let {
            runCatching {
                DataStore.mapper.readValue(
                    it,
                    TTSOverrideBookInfo::class.java
                )
            }.getOrNull()
        }
        val registered =
            info.copy(aliases = (previous?.aliases.orEmpty() + info.aliases).filter { it != bookId }
                .distinct())
        val json = DataStore.mapper.writeValueAsString(registered)
        if (json != old) write(key, json)
    }

    fun sources(): List<TTSOverrideImportSource> = ttsOverrideImportSources(snapshot(), bookId)

    private fun collections(values: Map<String, String>) = TTSOverrideCollections(
        local = decodeTTSRules(values[ttsLocalOverrideKey(bookId)], strict = true),
        global = decodeTTSRules(values[EPUB_TTS_WORD_OVERRIDES], strict = true),
    )

    fun current(): TTSOverrideCollections = collections(snapshot())

    fun commit(
        expected: TTSOverrideCollections,
        local: List<TTSWordOverride>
    ): TTSOverrideImportCommit = synchronized(ttsOverrideWriteLock) {
        val current = runCatching { current() }.getOrElse { return TTSOverrideImportCommit.Failed }
        if (current != expected) return TTSOverrideImportCommit.Changed(current)
        if (local == current.local) return TTSOverrideImportCommit.Saved(current)
        if (local.any { it.validationError() != null && it !in current.local }) return TTSOverrideImportCommit.Failed
        try {
            write(
                ttsLocalOverrideKey(bookId),
                DataStore.mapper.writeValueAsString(TTSWordOverrides(local))
            )
        } catch (error: Exception) {
            reportError(error)
            return TTSOverrideImportCommit.Failed
        }
        runCatching(onCommitted).onFailure(reportError)
        return TTSOverrideImportCommit.Saved(current.copy(local = local))
    }
}
