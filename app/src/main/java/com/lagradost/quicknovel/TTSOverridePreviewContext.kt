package com.lagradost.quicknovel

/** Original sentence and its containing paragraph, captured together before opening the editor. */
internal data class TTSOverridePreviewContext(
    val sentence: String = "",
    val paragraph: String = sentence,
)

internal fun ttsOverridePreviewContext(
    text: String,
    character: Int,
    selected: TTSOverrideMatch? = null,
): TTSOverridePreviewContext {
    val selection =
        selected?.takeIf { it.start >= 0 && it.end >= it.start && it.end <= text.length }
    val anchor = (selection?.start ?: character).coerceIn(0, text.length)
    val paragraphs = ttsParagraphRanges(text)
    val paragraph = paragraphs.firstOrNull {
        anchor >= it.start && (anchor < it.end || selection != null && anchor == it.end)
    } ?: paragraphs.firstOrNull { anchor < it.end } ?: paragraphs.lastOrNull()
    ?: return TTSOverridePreviewContext()
    val original = text.substring(paragraph.start, paragraph.end)
    // Generated speech can cover a whole source passage, or have a zero-width insertion anchor.
    val sentence = selection?.takeIf {
        it.start >= paragraph.start && it.end <= paragraph.end && it.end > it.start
    }?.let { text.substring(it.start, it.end) } ?: run {
        val sentences = TTSSentenceParser.split(original)
        val range =
            sentences.firstOrNull { anchor - paragraph.start < it.end } ?: sentences.lastOrNull()
        range?.let { original.substring(it.start, it.end) }.orEmpty()
    }
    return TTSOverridePreviewContext(sentence, original)
}
