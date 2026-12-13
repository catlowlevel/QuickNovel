package com.lagradost.quicknovel

internal data class JoinedSentenceRange(val start: Int, val end: Int)

/** Mark appended continuations, from the removed break through the end of the affected sentence. */
internal fun joinedSentenceRanges(
    text: String,
    plan: ParagraphFormatPlan
): List<JoinedSentenceRange> {
    if (text.isEmpty() || plan.joins.isEmpty()) return emptyList()
    val sentences = TTSSentenceParser.split(text)
    if (sentences.isEmpty()) return emptyList()
    val ranges = ArrayList<JoinedSentenceRange>()
    var first = 0
    for (join in plan.joins) {
        val boundary = plan.displayCharacter(join.start)
        val right = (boundary + join.replacement.length).coerceIn(0, text.length)
        while (first < sentences.size && sentences[first].end <= right) first++
        val sentence = sentences.getOrNull(first) ?: break
        val start = maxOf(right, sentence.start)
        val end = sentence.end
        if (start >= end) continue
        val previous = ranges.lastOrNull()
        if (previous != null && start <= previous.end) {
            ranges[ranges.lastIndex] = JoinedSentenceRange(previous.start, maxOf(previous.end, end))
        } else ranges += JoinedSentenceRange(start, end)
    }
    return ranges
}

/** Clip to a reader row and leave rule-match backgrounds uncovered, regardless of span draw order. */
internal fun joinedHighlightsForParagraph(
    sentences: List<JoinedSentenceRange>,
    start: Int,
    end: Int,
    ruleMatches: List<TTSOverrideMatch>,
): List<JoinedSentenceRange> {
    if (end <= start) return emptyList()
    val exclusions = ruleMatches.filter { it.end > it.start }.sortedBy { it.start }
    return buildList {
        for (sentence in sentences) {
            var cursor = maxOf(sentence.start, start) - start
            val limit = minOf(sentence.end, end) - start
            if (cursor >= limit) continue
            for (match in exclusions) {
                if (match.end <= cursor) continue
                if (match.start >= limit) break
                if (match.start > cursor) add(JoinedSentenceRange(cursor, match.start))
                cursor = maxOf(cursor, match.end)
                if (cursor >= limit) break
            }
            if (cursor < limit) add(JoinedSentenceRange(cursor, limit))
        }
    }
}
