package com.lagradost.quicknovel

/** A snapshot of narration, independent of the reader's visible chapter. */
class TTSPlaybackProgress
private constructor(
    val chapter: Int,
    val sentenceIndex: Int,
    val sentenceCount: Int,
    val sentenceFinished: Boolean
) {
    // Count completed sentences, rather than showing 100% as the last sentence starts.
    val progress: Int
        get() = ((sentenceIndex.toLong() + if (sentenceFinished) 1 else 0) * MAX / sentenceCount).toInt()

    companion object {
        const val MAX = 10_000

        internal fun fromSource(
            originals: List<TTSHelper.TTSLine>,
            source: TTSHelper.TTSLine,
            finished: Boolean = false,
        ): TTSPlaybackProgress? {
            if (originals.isEmpty()) return null
            if (source.startChar == source.endChar) {
                val completed = originals.count { it.endChar <= source.startChar }
                return if (completed == 0) from(originals, 0) else from(
                    originals,
                    completed - 1,
                    true
                )
            }
            val character =
                if (finished) maxOf(source.startChar, source.endChar - 1) else source.startChar
            val index = originals.indexOfLast { it.startChar <= character }.coerceAtLeast(0)
            return from(originals, index, finished)
        }

        fun from(
            lines: List<TTSHelper.TTSLine>,
            sentenceIndex: Int,
            sentenceFinished: Boolean = false,
        ): TTSPlaybackProgress? {
            val line = lines.getOrNull(sentenceIndex) ?: return null
            return TTSPlaybackProgress(line.index, sentenceIndex, lines.size, sentenceFinished)
        }
    }
}
