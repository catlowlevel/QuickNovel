package com.lagradost.quicknovel

import org.junit.Assert.*
import org.junit.Test

class TTSOverridePreviewContextTest {
    private val text = "Earlier. Still earlier.\nCurrent. More current.\nLater. Much later."

    @Test
    fun narrationAheadOfTheViewportSeedsItsOwnSentenceAndParagraph() {
        val start = text.indexOf("Current.")
        val context = ttsOverridePreviewContext(text, 0, TTSOverrideMatch(start, start + 8))
        assertEquals(TTSOverridePreviewContext("Current.", "Current. More current."), context)
    }

    @Test
    fun scrollingAheadDoesNotMoveAnActiveNarrationPreview() {
        val start = text.indexOf("Current.")
        assertEquals(
            TTSOverridePreviewContext("Current.", "Current. More current."),
            ttsOverridePreviewContext(
                text,
                text.indexOf("Much later."),
                TTSOverrideMatch(start, start + 8)
            )
        )
    }

    @Test
    fun withoutNarrationBothContextsFollowTheVisibleSentence() {
        assertEquals(
            TTSOverridePreviewContext("More current.", "Current. More current."),
            ttsOverridePreviewContext(text, text.indexOf("current."))
        )
    }

    @Test
    fun anchorsInWhitespaceChooseTheNextParagraph() {
        val input = "First.\r\n\r\nSecond. Last."
        assertEquals(
            TTSOverridePreviewContext("Second.", "Second. Last."),
            ttsOverridePreviewContext(input, 8)
        )
    }

    @Test
    fun viewportAnchorsOnTheLineBreakChooseTheNextParagraph() {
        assertEquals(
            TTSOverridePreviewContext("Current.", "Current. More current."),
            ttsOverridePreviewContext(text, text.indexOf('\n'))
        )
    }

    @Test
    fun generatedSpeechAtTheParagraphEndKeepsTheOriginalParagraph() {
        val boundary = text.indexOf('\n')
        assertEquals(
            TTSOverridePreviewContext("Still earlier.", "Earlier. Still earlier."),
            ttsOverridePreviewContext(
                text,
                text.indexOf("Later."),
                TTSOverrideMatch(boundary, boundary)
            )
        )
    }

    @Test
    fun generatedSpeechAtTheParagraphStartUsesTheFollowingSourceSentence() {
        val start = text.indexOf("Current.")
        assertEquals(
            TTSOverridePreviewContext("Current.", "Current. More current."),
            ttsOverridePreviewContext(text, 0, TTSOverrideMatch(start, start))
        )
    }

    @Test
    fun replacementsCoveringSeveralSentencesPreviewTheOriginalPassageOnce() {
        val input = "One. Two. End.\nOther."
        assertEquals(
            TTSOverridePreviewContext("One. Two.", "One. Two. End."),
            ttsOverridePreviewContext(input, input.indexOf("Other."), TTSOverrideMatch(0, 9))
        )
    }

    @Test
    fun unicodeUsesSourceUtf16OffsetsAndHighlightsWithinTheCapturedParagraph() {
        val input = "Before.\n😀 Cat. Dog.\nAfter."
        val start = input.indexOf("😀")
        val context =
            ttsOverridePreviewContext(input, input.lastIndex, TTSOverrideMatch(start, start + 7))
        assertEquals(TTSOverridePreviewContext("😀 Cat.", "😀 Cat. Dog."), context)
        val preview = TTSSpeechPlanner(
            listOf(
                TTSWordOverride(
                    find = "Cat", replacement = "Tiger",
                    matchUnit = TTSMatchUnit.Paragraph
                )
            )
        ).preview(context.paragraph)
        assertEquals("😀 Tiger. Dog.", preview.text)
        assertEquals(listOf(TTSOverrideMatch(3, 6)), preview.matches)
    }

    @Test
    fun outOfBoundsViewportAnchorsClampToExistingText() {
        assertEquals(
            TTSOverridePreviewContext("Earlier.", "Earlier. Still earlier."),
            ttsOverridePreviewContext(text, -100)
        )
        assertEquals(
            TTSOverridePreviewContext("Much later.", "Later. Much later."),
            ttsOverridePreviewContext(text, Int.MAX_VALUE)
        )
    }

    @Test
    fun invalidSelectionsFallBackToTheVisiblePosition() {
        for (range in listOf(
            TTSOverrideMatch(-1, 4),
            TTSOverrideMatch(5, 4),
            TTSOverrideMatch(0, text.length + 1)
        )) {
            assertEquals(
                TTSOverridePreviewContext("Current.", "Current. More current."),
                ttsOverridePreviewContext(text, text.indexOf("Current."), range)
            )
        }
    }

    @Test
    fun emptyAndWhitespaceOnlyChaptersHaveNoPreviewContext() {
        for (input in listOf("", " \r\n\t\n ")) assertEquals(
            TTSOverridePreviewContext(),
            ttsOverridePreviewContext(input, 0)
        )
    }
}
