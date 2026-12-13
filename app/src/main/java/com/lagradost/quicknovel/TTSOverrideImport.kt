package com.lagradost.quicknovel

import java.util.Locale
import java.util.UUID

internal const val TTS_OVERRIDE_BOOKS = "reader_tts_override_books"

internal data class TTSOverrideBookInfo(
    val bookId: String,
    val title: String,
    val author: String? = null,
    val sourceType: String = "",
    val aliases: List<String> = emptyList(),
)

internal data class TTSOverrideImportSource(
    val key: String,
    val book: TTSOverrideBookInfo?,
    val rules: List<TTSWordOverride>?,
    val earlier: Boolean = false,
) {
    val shortId: String get() = key.substringAfterLast('/').take(8)
}

internal fun equivalentTTSRule(a: TTSWordOverride, b: TTSWordOverride): Boolean =
    a.hasSameMatch(b) && a.replacement == b.replacement && a.enabled == b.enabled

internal fun equivalentTTSRules(a: List<TTSWordOverride>, b: List<TTSWordOverride>): Boolean =
    a.size == b.size && a.zip(b).all { (left, right) -> equivalentTTSRule(left, right) }

internal fun decodeTTSRules(raw: String?, strict: Boolean = false): List<TTSWordOverride> {
    if (raw == null) return emptyList()
    val root = DataStore.mapper.readTree(raw)
    require(root.isObject && root.path("rules").isArray) { "Unreadable override collection" }
    return root.path("rules").mapIndexed { index, node ->
        // Keep a damaged individual rule visible, but make it impossible to select/import.
        val rule = runCatching {
            DataStore.mapper.treeToValue(
                node,
                TTSWordOverride::class.java
            )
        }.getOrNull()
        if (strict) requireNotNull(rule) { "Unreadable rule" } else rule ?: TTSWordOverride(
            id = ttsPlaybackBookKey("invalid-rule", index.toString(), node.toString()),
            find = "",
            enabled = false,
        )
    }
}

internal fun ttsOverrideImportSources(
    values: Map<String, String>,
    currentBookId: String
): List<TTSOverrideImportSource> {
    val books = values.entries.filter { it.key.startsWith("$TTS_OVERRIDE_BOOKS/") }
        .mapNotNull { (key, raw) ->
            runCatching {
                DataStore.mapper.readValue(raw, TTSOverrideBookInfo::class.java)
                    .takeIf { it.bookId == key.substringAfter('/') && it.title.isNotBlank() }
            }.getOrNull()
        }
    val currentKey = ttsLocalOverrideKey(currentBookId)
    val current = runCatching { decodeTTSRules(values[currentKey]) }.getOrNull()
    return values.entries.filter { it.key.startsWith("$EPUB_TTS_LOCAL_WORD_OVERRIDES/") && it.key != currentKey }
        .mapNotNull { (key, raw) ->
            val id = key.substringAfter('/')
            val rules = runCatching { decodeTTSRules(raw) }.getOrNull()
            if (rules?.isEmpty() == true) return@mapNotNull null
            val book = books.firstOrNull { it.bookId == id }
                ?: books.filter { id in it.aliases }.singleOrNull()
            val earlier = book != null && book.bookId != id
            if (earlier && rules != null) {
                val canonical =
                    runCatching { decodeTTSRules(values[ttsLocalOverrideKey(book.bookId)]) }.getOrNull()
                if (canonical != null && equivalentTTSRules(
                        canonical,
                        rules
                    )
                ) return@mapNotNull null
            }
            if (book?.bookId == currentBookId && current != null && rules != null &&
                equivalentTTSRules(current, rules)
            ) return@mapNotNull null
            TTSOverrideImportSource(key, book, rules, earlier)
        }
        .sortedWith(compareBy<TTSOverrideImportSource> { it.book == null }
            .thenBy { it.book?.title?.lowercase(Locale.ROOT).orEmpty() }
            .thenBy { it.book?.author.orEmpty() }.thenBy { it.key })
}

internal data class TTSOverrideImportConflict(
    val group: Int,
    val current: List<TTSWordOverride>,
    val imported: List<TTSWordOverride>,
    val useImported: Boolean,
)

internal data class TTSOverrideImportReview(
    val local: List<TTSWordOverride>,
    val conflicts: List<TTSOverrideImportConflict>,
    val added: Int,
    val replaced: Int,
    val skipped: Int,
    val hasChanges: Boolean,
)

/** A draft owns copy IDs and choices; preview and back navigation never persist anything. */
internal class TTSOverrideImportDraft(
    current: List<TTSWordOverride>,
    source: List<TTSWordOverride>,
) {
    val current = current.toList()
    val source = source.toList()
    private val selected = linkedSetOf<Int>()
    private val choices = mutableSetOf<Int>()
    private val copies = source.map { it.copy(id = UUID.randomUUID().toString()) }
    private val valid = source.indices.filter { source[it].validationError() == null }.toSet()
    private fun group(index: Int): Int = source.indexOfFirst { it.hasSameMatch(source[index]) }
    val selectedCount: Int get() = selected.size
    fun isSelected(index: Int): Boolean = index in selected
    fun isValid(index: Int): Boolean = index in valid

    fun select(index: Int, checked: Boolean) {
        if (index !in valid || (index in selected) == checked) return
        if (checked) selected += index else selected -= index
        choices -= group(index)
    }

    fun selectAll() {
        valid.forEach { select(it, true) }
    }

    fun clearAll() {
        selected.toList().forEach { select(it, false) }
    }

    fun chooseImported(group: Int, useImported: Boolean) {
        if (useImported) choices += group else choices -= group
    }

    fun review(): TTSOverrideImportReview {
        val indices = source.indices.filter { it in selected }
        val groups = indices.groupBy(::group).mapValues { (_, members) ->
            members.fold(emptyList<Int>()) { distinct, i ->
                if (distinct.any {
                        equivalentTTSRule(
                            source[it],
                            source[i]
                        )
                    }) distinct else distinct + i
            }
        }
        val conflicts = groups.mapNotNull { (id, members) ->
            val existing = current.filter { it.hasSameMatch(source[id]) }
            val incoming = members.map(source::get)
            if (existing.isEmpty() || incoming.all { rule ->
                    existing.any {
                        equivalentTTSRule(
                            it,
                            rule
                        )
                    }
                }) null
            else TTSOverrideImportConflict(id, existing, incoming, id in choices)
        }
        val replacing = conflicts.filter { it.useImported }.associateBy { it.group }
        val inserted = mutableSetOf<Int>()
        val result = mutableListOf<TTSWordOverride>()
        var replaced = 0
        for (rule in current) {
            val conflict = replacing.values.firstOrNull { it.current.first().hasSameMatch(rule) }
            if (conflict == null) result += rule else {
                replaced++
                if (inserted.add(conflict.group)) result += groups.getValue(conflict.group)
                    .map(copies::get)
            }
        }
        val newIndices = indices.filter { i ->
            current.none { it.hasSameMatch(source[i]) } && i in groups.getValue(group(i))
        }
        result += newIndices.map(copies::get)
        val replacingCount = replacing.keys.sumOf { groups.getValue(it).size }
        return TTSOverrideImportReview(
            result, conflicts, newIndices.size, replaced,
            indices.size - newIndices.size - replacingCount, result != current
        )
    }
}
