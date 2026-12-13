package com.lagradost.quicknovel

import org.junit.Assert.*
import org.junit.Test

class TTSSpeechPlanTest {
    private fun paragraph(find: String, replacement: String = "", regex: Boolean = false) =
        TTSWordOverride(
            find = find,
            replacement = replacement,
            isRegex = regex,
            matchUnit = TTSMatchUnit.Paragraph
        )

    @Test
    fun legacyJsonDefaultsToSentenceAndNewUnitsRoundTrip() {
        val rule = DataStore.mapper.readValue(
            """{"find":"cat","replacement":"dog"}""",
            TTSWordOverride::class.java
        )
        assertEquals(TTSMatchUnit.Sentence, rule.matchUnit)
        val saved = paragraph("cat", "dog")
        assertEquals(
            saved,
            DataStore.mapper.readValue(
                DataStore.mapper.writeValueAsString(saved),
                TTSWordOverride::class.java
            )
        )
    }

    @Test
    fun literalMatchCrossesSentencesButOnlyParagraphRulesCanMatchIt() {
        val text = "Keep this. Remove that. Keep the end."
        val rule = paragraph("Keep this. Remove that.", "New beginning.")
        val plan = TTSSpeechPlanner(listOf(rule)).paragraph(text, 20, 4)
        assertEquals(
            listOf("New beginning.", "Keep the end."),
            plan.sentences.map { it.spoken.speakOutMsg })
        assertEquals("Keep this. Remove that.", plan.sentences[0].source.speakOutMsg)
        assertEquals(20, plan.sentences[0].source.startChar)
        assertEquals(43, plan.sentences[0].source.endChar)
        assertEquals("New beginning. Keep the end.", plan.preview.text)
        assertEquals(
            text,
            TTSSpeechPlanner(listOf(rule.copy(matchUnit = TTSMatchUnit.Sentence))).preview(text).text
        )
    }

    @Test
    fun regexCapturesCanSpanSentencesAndParagraphRulesRunFirst() {
        val sentence = TTSWordOverride(find = "fox", replacement = "bird")
        val whole = paragraph("(One\\. Two\\.)", "fox.", true)
        val plan = TTSSpeechPlanner(listOf(sentence, whole)).paragraph("One. Two.", 0, 0)
        assertEquals("bird.", plan.preview.text)
        assertEquals("One. Two.", plan.sentences.single().source.speakOutMsg)
        assertEquals(listOf(TTSOverrideMatch(0, 9)), plan.preview.matches)
    }

    @Test
    fun anchorsReferToEachParagraphAndNeverCrossLineBreaks() {
        val rules = listOf(paragraph("^First\\. Second\\.$", "Replaced.", true))
        val planner = TTSSpeechPlanner(rules)
        assertEquals(
            "Replaced.\n\nReplaced.",
            planner.preview("First. Second.\n\nFirst. Second.").text
        )
        assertEquals("First.\nSecond.", planner.preview("First.\nSecond.").text)
        assertEquals(2, ttsParagraphRanges("First.\r\nSecond.").size)
    }

    @Test
    fun multipleReplacementsPreserveUntouchedTextAndSourceCoordinates() {
        val plan = TTSSpeechPlanner(listOf(paragraph("cat. dog.", "fox.")))
            .paragraph("cat. dog. Keep. cat. dog.", 100, 2)
        assertEquals(listOf("fox.", "Keep.", "fox."), plan.sentences.map { it.spoken.speakOutMsg })
        assertEquals(listOf(100, 110, 116), plan.sentences.map { it.source.startChar })
        assertEquals(
            listOf(TTSOverrideMatch(100, 109), TTSOverrideMatch(116, 125)),
            plan.preview.matches
        )
    }

    @Test
    fun emptyParagraphsAndRemovedSentencesProduceNoSpeech() {
        val whole = TTSSpeechPlanner(listOf(paragraph(".*", "", true))).paragraph("One. Two.", 0, 0)
        assertTrue(whole.sentences.isEmpty())
        assertEquals("", whole.preview.text)
        val sentence = TTSSpeechPlanner(listOf(TTSWordOverride(find = "One.", replacement = "")))
            .paragraph("One. Two.", 0, 0)
        assertEquals("Two.", sentence.sentences.single().spoken.speakOutMsg)
        assertEquals(5, sentence.sentences.single().source.startChar)
        assertEquals(0, sentence.sentences.atSource(0))
        assertNull(sentence.sentences.atSource(100))
    }

    @Test
    fun replacementCanCreateSeveralSentencesSharingTheOriginalPassage() {
        val plan = TTSSpeechPlanner(listOf(paragraph("Original.", "Same. Same."))).paragraph(
            "Original.",
            0,
            0
        )
        assertEquals(2, plan.sentences.size)
        assertEquals(plan.sentences[0].source, plan.sentences[1].source)
        assertNotEquals(plan.sentences[0].spoken, plan.sentences[1].spoken)
        val last = plan.sentences.last()
        val bookmark = TTSPlaybackBookmark(0, 0, "chapter", 0, 0, last.fingerprint, last.ordinal)
        assertEquals(1, bookmark.resolvePrepared(plan.sentences) { it })
        val edited = TTSSpeechPlanner(
            listOf(
                paragraph(
                    "Original.",
                    "Changed. More."
                )
            )
        ).paragraph("Original.", 0, 0)
        assertEquals(0, bookmark.resolvePrepared(edited.sentences) { it })
    }

    @Test
    fun bookmarksInDeletedPassagesAdvanceInsteadOfReplayingThePreviousSentence() {
        val plan = TTSSpeechPlanner(listOf(paragraph("Remove.", ""))).paragraph(
            "First. Remove. Last.",
            0,
            0
        )
        val bookmark = TTSPlaybackBookmark(0, 1, "chapter", 8)
        assertEquals(1, bookmark.resolvePrepared(plan.sentences) { it })
        val lastRemoved =
            TTSSpeechPlanner(listOf(paragraph("Last.", ""))).paragraph("First. Last.", 0, 0)
        assertNull(bookmark.copy(character = 9).resolvePrepared(lastRemoved.sentences) { it })
    }

    @Test
    fun zeroWidthInsertionsUseTheirActualSourceAnchorWithoutInventedHighlights() {
        val plan =
            TTSSpeechPlanner(listOf(paragraph("$", " Added.", true))).paragraph("Text.", 50, 0)
        assertEquals(55, plan.sentences.last().source.startChar)
        assertEquals(55, plan.sentences.last().source.endChar)
        assertTrue(plan.preview.matches.isEmpty())
    }

    @Test
    fun activeParagraphUsesPinnedRulesAndFutureParagraphUsesNewRules() {
        val plans = TTSSpeechPlans()
        plans.update(listOf(paragraph("cat", "dog")))
        val active = plans.paragraph("cat.", 0, 0)
        plans.activate(active)
        val prefetched = plans.paragraph("cat.", 10, 0)
        plans.update(listOf(paragraph("cat", "fox")))
        assertSame(active, plans.paragraph("cat.", 0, 0))
        assertEquals("fox.", plans.paragraph("cat.", 10, 0).preview.text)
        assertNotEquals(prefetched.fingerprint, plans.paragraph("cat.", 10, 0).fingerprint)
        plans.clear()
        assertEquals("fox.", plans.paragraph("cat.", 0, 0).preview.text)
    }

    @Test
    fun enablingOrRemovingParagraphRulesDoesNotRewriteAnActiveParagraph() {
        val plans = TTSSpeechPlans()
        val active = plans.paragraph("cat.", 0, 0)
        plans.activate(active)
        plans.update(listOf(paragraph("cat", "dog")))
        assertSame(active, plans.paragraph("cat.", 0, 0))
        plans.activate(plans.paragraph("cat.", 10, 0))
        plans.update(emptyList())
        assertEquals("dog.", plans.paragraph("cat.", 10, 0).preview.text)
        assertEquals("cat.", plans.paragraph("cat.", 20, 0).preview.text)
    }

    @Test
    fun sentenceOnlyEditsRetainImmediateNextSentenceBehavior() {
        val plans = TTSSpeechPlans()
        plans.update(listOf(TTSWordOverride(find = "cat", replacement = "dog")))
        plans.activate(plans.paragraph("cat.", 0, 0))
        plans.update(listOf(TTSWordOverride(find = "cat", replacement = "fox")))
        assertEquals("fox.", plans.paragraph("cat.", 0, 0).preview.text)
    }

    @Test
    fun localRulesOnlyShadowGlobalsWithTheSameMatchingUnit() {
        val local = paragraph("cat", "dog")
        val global = local.copy(id = "global", matchUnit = TTSMatchUnit.Sentence)
        val collections = TTSOverrideCollections(local = listOf(local), global = listOf(global))
        assertFalse(local.hasSameMatch(global))
        assertFalse(collections.overridesGlobal(global))
        assertEquals(listOf(local, global), collections.effectiveRules())
        assertTrue(collections.duplicateScopes(local, TTSOverrideScope.Local).isEmpty())
    }

    @Test
    fun sentenceAnchorsAreAppliedAfterParagraphRulesCreateNewSentences() {
        val rules = listOf(
            paragraph("Original.", "Red fox. Blue bird."),
            TTSWordOverride(find = "^", replacement = "Look: ", isRegex = true)
        )
        val plan = TTSSpeechPlanner(rules).paragraph("Original.", 0, 0)
        assertEquals(
            listOf("Look: Red fox.", "Look: Blue bird."),
            plan.sentences.map { it.spoken.speakOutMsg })
    }

    @Test
    fun paragraphAndSentenceStagesEachRetainTheirOwnRuleOrder() {
        val rules = listOf(
            TTSWordOverride(find = "fox", replacement = "bird"),
            paragraph("cat", "dog"),
            TTSWordOverride(find = "bird", replacement = "owl"),
            paragraph("dog", "fox"),
        )
        assertEquals("owl.", TTSSpeechPlanner(rules).preview("cat.").text)
    }

    @Test
    fun deletedParagraphIsSkippedAndNextSurvivingSourceKeepsItsCoordinates() {
        val planner = TTSSpeechPlanner(listOf(paragraph("^Skip.*$", "", true)))
        val text = "Skip this. And that.\nKeep this."
        val paragraphs = ttsParagraphRanges(text).map {
            planner.paragraph(text.substring(it.start, it.end), it.start, 2)
        }
        assertTrue(paragraphs[0].sentences.isEmpty())
        val next = paragraphs[1].sentences.single()
        assertEquals(text.indexOf("Keep"), next.source.startChar)
        assertEquals("Keep this.", next.spoken.speakOutMsg)
        assertEquals(listOf(TTSOverrideMatch(0, 20)), planner.preview(text).matches)
    }

    @Test
    fun joinedParagraphsUseTheDisplayedTextAndBookmarksMapBackToOriginalCharacters() {
        val original = "a small\n\nfox jumped. It left."
        val formatting = ParagraphFormatting.plan(original)
        val displayed = formatting.apply(original)
        assertEquals(1, ttsParagraphRanges(displayed).size)
        val plan =
            TTSSpeechPlanner(listOf(paragraph("fox jumped. It left.", "Bird flew. Bird rested.")))
                .paragraph(displayed, 0, 0)
        assertEquals(
            listOf("a small Bird flew.", "Bird rested."),
            plan.sentences.map { it.spoken.speakOutMsg })
        val last = plan.sentences.last()
        val saved = TTSPlaybackBookmark(
            0, 0, "book", formatting.sourceCharacter(last.source.startChar),
            formatting.sourceCharacter(last.paragraphStart), last.fingerprint, last.ordinal
        )
        val restored = DataStore.mapper.readValue(
            DataStore.mapper.writeValueAsString(saved),
            TTSPlaybackBookmark::class.java
        )
        assertEquals(1, restored.resolvePrepared(plan.sentences, formatting::displayCharacter))
    }

    @Test
    fun newlyRestoredFutureParagraphIsNotSkippedAfterLiveEdits() {
        val plans = TTSSpeechPlans()
        plans.update(listOf(paragraph("^Middle\\.$", "", true)))
        val first = plans.paragraph("First.", 0, 0)
        plans.activate(first)
        assertTrue(plans.paragraph("Middle.", 7, 0).sentences.isEmpty())
        plans.update(emptyList())
        val updated = first.sentences + plans.paragraph("Middle.", 7, 0).sentences +
                plans.paragraph("Last.", 15, 0).sentences
        assertEquals(1, updated.cursorIndex(first.sentences.single(), after = true))
        assertEquals("Middle.", updated[1].spoken.speakOutMsg)
    }

    @Test
    fun cursorRebasesAfterEarlierParagraphSentenceCountsChange() {
        val old = TTSSpeechPlanner(listOf(paragraph("First.", "One. Two.")))
        val current = old.paragraph("Current.", 10, 0).sentences.single()
        val updated = TTSSpeechPlanner(listOf(paragraph("First.", "One. Two. Three.")))
        val lines = updated.paragraph("First.", 0, 0).sentences + updated.paragraph(
            "Current.",
            10,
            0
        ).sentences
        assertEquals(3, lines.cursorIndex(current))
        assertEquals(4, lines.cursorIndex(current, after = true))
    }

    @Test
    fun completedSentenceIsNotReplayedAfterSentenceOnlyEdits() {
        val old = TTSSpeechPlanner(emptyList()).paragraph("First. Last.", 0, 0)
        val changed =
            TTSSpeechPlanner(listOf(TTSWordOverride(find = "First.", replacement = "Changed.")))
                .paragraph("First. Last.", 0, 0)
        assertEquals(1, changed.sentences.cursorIndex(old.sentences[0], after = true))
    }

    @Test
    fun sourceProgressDoesNotReachCompletionUntilTheReplacementHasFinished() {
        val text = "First. Second."
        val originals = TTSHelper.ttsParseText(text, 0)
        val plan = TTSSpeechPlanner(listOf(paragraph(text, "One. Two."))).paragraph(text, 0, 0)
        val first = plan.sentences.first().source
        val last = plan.sentences.last().source
        assertEquals(0, TTSPlaybackProgress.fromSource(originals, first)!!.progress)
        assertEquals(0, TTSPlaybackProgress.fromSource(originals, last)!!.progress)
        assertEquals(
            TTSPlaybackProgress.MAX,
            TTSPlaybackProgress.fromSource(originals, last, true)!!.progress
        )
        val inserted = last.copy(startChar = text.length, endChar = text.length)
        assertEquals(
            TTSPlaybackProgress.MAX,
            TTSPlaybackProgress.fromSource(originals, inserted)!!.progress
        )
    }

    @Test
    fun activeParagraphDoesNotInvalidateChapterCacheAtEveryNormalBoundary() {
        val plans = TTSSpeechPlans()
        plans.update(listOf(paragraph("cat", "dog")))
        val key = plans.stateKey
        plans.activate(plans.paragraph("cat.", 0, 0))
        assertEquals(key, plans.stateKey)
        plans.activate(plans.paragraph("cat.", 10, 0))
        assertEquals(key, plans.stateKey)
        plans.update(listOf(paragraph("cat", "fox")))
        assertNotEquals(key, plans.stateKey)
        assertNotNull(plans.stateKey.second)
        plans.activate(plans.paragraph("cat.", 20, 0))
        assertNull(plans.stateKey.second)
    }

    @Test
    fun groupingDoesNotChangeTheOrderWithinEitherUnit() {
        val sentence1 = TTSWordOverride(find = "s1")
        val paragraph1 = paragraph("p1")
        val sentence2 = TTSWordOverride(find = "s2")
        val paragraph2 = paragraph("p2")
        val collections =
            TTSOverrideCollections(local = listOf(sentence1, paragraph1, sentence2, paragraph2))
        assertEquals(
            listOf(paragraph1, paragraph2, sentence1, sentence2),
            collections.orderedRules(TTSOverrideScope.Local)
        )
    }
}
