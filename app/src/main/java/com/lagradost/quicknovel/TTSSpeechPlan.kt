package com.lagradost.quicknovel

internal data class TTSParagraphRange(val start: Int, val end: Int)

/** Rendered line breaks delimit paragraphs; visual wrapping never enters this text. */
internal fun ttsParagraphRanges(text: String): List<TTSParagraphRange> = buildList {
    var start = 0
    for (i in text.indices) {
        if (text[i] != '\r' && text[i] != '\n') continue
        if (text.substring(start, i).isNotBlank()) add(TTSParagraphRange(start, i))
        start = i + 1
    }
    if (text.substring(start).isNotBlank()) add(TTSParagraphRange(start, text.length))
}

internal data class TTSPreparedSentence(
    val source: TTSHelper.TTSLine,
    val spoken: TTSHelper.TTSLine,
    val paragraphStart: Int,
    val paragraphEnd: Int,
    val fingerprint: String,
    val ruleRevision: String,
    val ordinal: Int,
)

internal data class TTSSpeechParagraph(
    val original: String,
    val start: Int,
    val chapter: Int,
    val fingerprint: String,
    val ruleRevision: String,
    val hasRules: Boolean,
    val hasParagraphRules: Boolean,
    val sentences: List<TTSPreparedSentence>,
    val preview: TTSOverridePreview,
) {
    val end: Int get() = start + original.length
}

/** Immutable rule snapshot; preparation, preview and reader markers share this source map. */
internal class TTSSpeechPlanner(rules: List<TTSWordOverride>) {
    val rules = rules.toList()
    private val paragraphs =
        TTSOverrideEngine(rules.filter { it.matchUnit == TTSMatchUnit.Paragraph })
    private val sentences =
        TTSOverrideEngine(rules.filter { it.matchUnit == TTSMatchUnit.Sentence })
    val hasRules: Boolean get() = paragraphs.hasRules || sentences.hasRules
    val hasParagraphRules: Boolean get() = paragraphs.hasRules
    val revision: String = ttsPlaybackBookKey(DataStore.mapper.writeValueAsString(this.rules))

    private data class Key(
        val text: String,
        val start: Int,
        val chapter: Int,
        val boundaries: List<TTSSentenceRange>?
    )

    private val cache = linkedMapOf<Key, TTSSpeechParagraph>()

    @Synchronized
    fun paragraph(
        text: String,
        start: Int,
        chapter: Int,
        originals: List<TTSHelper.TTSLine>? = null
    ): TTSSpeechParagraph {
        val key =
            Key(text, start, chapter, originals?.map { TTSSentenceRange(it.startChar, it.endChar) })
        cache[key]?.let { return it }
        val mapped = paragraphs.transform(TTSMappedText.original(text, start))
        val ranges = if (mapped.text == text && originals != null) {
            originals.map { TTSSentenceRange(it.startChar - start, it.endChar - start) }
        } else TTSSentenceParser.split(mapped.text)
        val fingerprint = ttsPlaybackBookKey(
            "paragraph-speech",
            revision,
            text,
            start.toString(),
            chapter.toString()
        )
        val prepared = mutableListOf<TTSPreparedSentence>()
        val matches = mapped.matches.toMutableList()
        var count = mapped.matchCount
        val output = StringBuilder()
        var previous = 0
        for (range in ranges) {
            output.append(mapped.text, previous, range.start)
            val before = mapped.slice(range.start, range.end)
            val result = sentences.transform(before)
            output.append(result.text)
            previous = range.end
            matches += result.matches
            count += result.matchCount
            if (result.text.isBlank()) continue
            val source = before.sourceRange()
            val ordinal = prepared.size
            val line = TTSHelper.TTSLine(
                text.substring(
                    (source.start - start).coerceIn(0, text.length),
                    (source.end - start).coerceIn(0, text.length)
                ),
                source.start, source.end, chapter,
            )
            prepared += TTSPreparedSentence(
                line, line.copy(speakOutMsg = result.text, speechId = "$fingerprint/$ordinal"),
                start, start + text.length, fingerprint, revision, ordinal,
            )
        }
        output.append(mapped.text, previous, mapped.text.length)
        val merged = mergeTTSMatches(matches)
        val plan = TTSSpeechParagraph(
            text, start, chapter, fingerprint, revision, hasRules, hasParagraphRules,
            prepared, TTSOverridePreview(output.toString(), merged, count)
        )
        if (cache.size >= 128) cache.remove(cache.keys.first())
        cache[key] = plan
        return plan
    }

    fun preview(text: String): TTSOverridePreview {
        val matches = mutableListOf<TTSOverrideMatch>()
        var count = 0
        var previous = 0
        val output = StringBuilder()
        for (range in ttsParagraphRanges(text)) {
            output.append(text, previous, range.start)
            val plan = paragraph(text.substring(range.start, range.end), range.start, 0)
            output.append(plan.preview.text)
            matches += plan.preview.matches
            count += plan.preview.matchCount
            previous = range.end
        }
        output.append(text, previous, text.length)
        return TTSOverridePreview(output.toString(), mergeTTSMatches(matches), count)
    }
}

internal fun mergeTTSMatches(matches: List<TTSOverrideMatch>): List<TTSOverrideMatch> = buildList {
    for (range in matches.filter { it.end > it.start }.sortedBy { it.start }) {
        val previous = lastOrNull()
        if (previous != null && range.start <= previous.end) {
            this[lastIndex] = previous.copy(end = maxOf(previous.end, range.end))
        } else add(range)
    }
}

/** Pin the active paragraph, while future paragraphs always use the newest rule snapshot. */
internal class TTSSpeechPlans {
    @Volatile
    private var planner = TTSSpeechPlanner(emptyList())
    @Volatile
    private var active: TTSSpeechParagraph? = null
    val rules: List<TTSWordOverride> get() = planner.rules
    val hasRules: Boolean get() = planner.hasRules || active?.hasRules == true
    val hasParagraphRules: Boolean get() = planner.hasParagraphRules
    val stateKey: Pair<String, String?>
        get() {
            val latest = planner
            val pinned = active
            return latest.revision to pinned?.takeIf {
                it.ruleRevision != latest.revision && (it.hasParagraphRules || latest.hasParagraphRules)
            }?.fingerprint
        }

    @Synchronized
    fun update(rules: List<TTSWordOverride>) {
        if (rules != planner.rules) planner = TTSSpeechPlanner(rules)
    }

    fun paragraph(
        text: String,
        start: Int,
        chapter: Int,
        originals: List<TTSHelper.TTSLine>? = null
    ): TTSSpeechParagraph {
        val snapshot = planner
        val pinned = active
        if (pinned != null && pinned.start == start && pinned.chapter == chapter && pinned.original == text &&
            (pinned.hasParagraphRules || snapshot.hasParagraphRules)
        ) return pinned
        return snapshot.paragraph(text, start, chapter, originals)
    }

    fun activate(paragraph: TTSSpeechParagraph): Boolean {
        val changed = active?.fingerprint != paragraph.fingerprint
        active = paragraph
        return changed
    }

    @Synchronized
    fun enter(
        text: String,
        start: Int,
        chapter: Int,
        originals: List<TTSHelper.TTSLine>
    ): TTSSpeechParagraph =
        paragraph(text, start, chapter, originals).also { active = it }

    fun clear() {
        active = null
    }
}

/** Select the next surviving speech for deleted text, or the first replacement covering an anchor. */
internal fun List<TTSPreparedSentence>.atSource(character: Int): Int? =
    indexOfFirst { it.source.endChar > character || it.source.startChar >= character }
        .takeIf { it >= 0 }

/** Rebase a selection after edits without confusing regenerated sentence indices with source offsets. */
internal fun List<TTSPreparedSentence>.cursorIndex(
    selection: TTSPreparedSentence,
    after: Boolean = false
): Int {
    val exact =
        indexOfFirst { it.fingerprint == selection.fingerprint && it.ordinal == selection.ordinal }
    if (exact >= 0) return exact + if (after) 1 else 0
    return if (after) indexOfFirst { it.source.startChar >= selection.source.endChar }.takeIf { it >= 0 }
        ?: size
    else atSource(selection.source.startChar) ?: size
}
