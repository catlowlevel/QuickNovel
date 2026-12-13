package com.lagradost.quicknovel

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TTSOverrideImportTest {
    private fun rule(find: String = "cat", replacement: String = "dog") =
        TTSWordOverride(find = find, replacement = replacement)

    private fun json(rules: List<TTSWordOverride>) =
        DataStore.mapper.writeValueAsString(TTSWordOverrides(rules))

    private fun bookJson(info: TTSOverrideBookInfo) = DataStore.mapper.writeValueAsString(info)

    @Test
    fun catalogListsNamedUnknownAndUnreadableSetsButNotCurrentOrEmpty() {
        val info = TTSOverrideBookInfo("known", "Book title", "Author", "EPUB")
        val values = mapOf(
            "$TTS_OVERRIDE_BOOKS/known" to bookJson(info),
            ttsLocalOverrideKey("known") to json(listOf(rule())),
            ttsLocalOverrideKey("unknown") to json(listOf(rule("fox"))),
            ttsLocalOverrideKey("bad") to "not json",
            ttsLocalOverrideKey("empty") to json(emptyList()),
            ttsLocalOverrideKey("current") to json(listOf(rule())),
            EPUB_TTS_WORD_OVERRIDES to json(listOf(rule())),
        )
        val sources = ttsOverrideImportSources(values, "current")
        assertEquals(3, sources.size)
        assertEquals(info, sources.first().book)
        assertNull(sources.first { it.key == ttsLocalOverrideKey("unknown") }.book)
        assertNull(sources.first { it.key == ttsLocalOverrideKey("bad") }.rules)
    }

    @Test
    fun knownAliasesAreHiddenOnlyWhenTheyDuplicateTheCanonicalCollection() {
        val saved = rule()
        val info = TTSOverrideBookInfo("current", "Title", aliases = listOf("same", "earlier"))
        val values = mapOf(
            "$TTS_OVERRIDE_BOOKS/current" to bookJson(info),
            ttsLocalOverrideKey("current") to json(listOf(saved)),
            ttsLocalOverrideKey("same") to json(listOf(saved.copy(id = "other-id"))),
            ttsLocalOverrideKey("earlier") to json(listOf(saved.copy(replacement = "fox"))),
        )
        val source = ttsOverrideImportSources(values, "current").single()
        assertTrue(source.earlier)
        assertEquals("Title", source.book!!.title)
        assertEquals(ttsLocalOverrideKey("earlier"), source.key)
    }

    @Test
    fun ambiguousAliasLabelsAreNotGuessedAndBrokenMetadataIsIgnored() {
        val values = mapOf(
            "$TTS_OVERRIDE_BOOKS/a" to bookJson(
                TTSOverrideBookInfo(
                    "a",
                    "A",
                    aliases = listOf("legacy")
                )
            ),
            "$TTS_OVERRIDE_BOOKS/b" to bookJson(
                TTSOverrideBookInfo(
                    "b",
                    "B",
                    aliases = listOf("legacy")
                )
            ),
            "$TTS_OVERRIDE_BOOKS/broken" to """{"bookId":"broken","title":null}""",
            ttsLocalOverrideKey("legacy") to json(listOf(rule())),
        )
        assertNull(ttsOverrideImportSources(values, "current").single().book)
    }

    @Test
    fun unreadableIndividualRulesStayVisibleAndCannotBeSelected() {
        val rules = decodeTTSRules("""{"rules":[null,{"find":"cat","replacement":"dog"}]}""")
        assertEquals(2, rules.size)
        val draft = TTSOverrideImportDraft(emptyList(), rules)
        draft.selectAll()
        assertFalse(draft.isValid(0))
        assertEquals(1, draft.selectedCount)
        assertEquals("cat", draft.review().local.single().find)
    }

    @Test
    fun legacySourceRulesDefaultToSentence() {
        val rules = decodeTTSRules("""{"rules":[{"find":"cat","replacement":"dog"}]}""")
        assertEquals(TTSMatchUnit.Sentence, rules.single().matchUnit)
    }

    @Test
    fun selectionStartsEmptyAndSelectAllExcludesInvalidRules() {
        val draft = TTSOverrideImportDraft(emptyList(), listOf(rule(), rule(""), rule("fox")))
        assertEquals(0, draft.selectedCount)
        assertFalse(draft.review().hasChanges)
        draft.selectAll()
        assertEquals(2, draft.selectedCount)
        draft.clearAll()
        assertEquals(0, draft.selectedCount)
    }

    @Test
    fun copiesHaveFreshStableIdsAndPreserveEveryOption() {
        val source = rule("(cat)", "\$1").copy(
            isRegex = true, caseSensitive = true,
            enabled = false, matchUnit = TTSMatchUnit.Paragraph
        )
        val draft = TTSOverrideImportDraft(emptyList(), listOf(source))
        draft.selectAll()
        val copied = draft.review().local.single()
        assertNotEquals(source.id, copied.id)
        assertEquals(source, copied.copy(id = source.id))
        assertEquals(copied.id, draft.review().local.single().id)
        assertFalse(source.enabled)
    }

    @Test
    fun exactCopiesAreSkippedEvenWithDifferentIdsOrIgnoredLiteralCase() {
        val existing = rule()
        val draft = TTSOverrideImportDraft(
            listOf(existing),
            listOf(existing.copy(id = "other", find = "CAT"))
        )
        draft.selectAll()
        val review = draft.review()
        assertEquals(listOf(existing), review.local)
        assertFalse(review.hasChanges)
        assertEquals(1, review.skipped)
        assertTrue(review.conflicts.isEmpty())
    }

    @Test
    fun repeatedImportDoesNotAddAnotherCopy() {
        val source = listOf(rule(), rule("fox"))
        val first = TTSOverrideImportDraft(emptyList(), source).apply { selectAll() }.review().local
        val second = TTSOverrideImportDraft(first, source).apply { selectAll() }.review()
        assertEquals(first, second.local)
        assertFalse(second.hasChanges)
    }

    @Test
    fun differencesDefaultToKeepingCurrentAndCanUseImportedInstead() {
        val current = rule()
        val incoming = current.copy(id = "source", replacement = "bird", enabled = false)
        val draft = TTSOverrideImportDraft(listOf(current), listOf(incoming)).apply { selectAll() }
        val conflict = draft.review().conflicts.single()
        assertFalse(conflict.useImported)
        assertEquals(listOf(current), draft.review().local)
        draft.chooseImported(conflict.group, true)
        val review = draft.review()
        assertEquals("bird", review.local.single().replacement)
        assertFalse(review.local.single().enabled)
        assertEquals(1, review.replaced)
        assertEquals(0, review.skipped)
        assertTrue(review.hasChanges)
    }

    @Test
    fun aMatchingGroupIsReplacedTogetherAtItsFirstExistingPosition() {
        val before = rule("before")
        val first = rule()
        val middle = rule("middle")
        val second = rule(replacement = "bird")
        val after = rule("after")
        val incoming = listOf(rule(replacement = "fox"), rule(replacement = "owl"))
        val draft = TTSOverrideImportDraft(
            listOf(before, first, middle, second, after),
            incoming
        ).apply { selectAll() }
        draft.chooseImported(draft.review().conflicts.single().group, true)
        val review = draft.review()
        assertEquals(listOf(before, middle, after), review.local.filter { !it.hasSameMatch(first) })
        assertEquals(listOf("dog", "fox", "owl", "dog", "dog"), review.local.map { it.replacement })
        assertEquals(2, review.replaced)
        assertEquals(incoming, draft.source)
    }

    @Test
    fun matchingUnitAndOptionsDistinguishPatternsThatCanCoexist() {
        val current = rule()
        val imports = listOf(
            current.copy(matchUnit = TTSMatchUnit.Paragraph), current.copy(isRegex = true),
            current.copy(caseSensitive = true)
        )
        val review = TTSOverrideImportDraft(listOf(current), imports).apply { selectAll() }.review()
        assertTrue(review.conflicts.isEmpty())
        assertEquals(4, review.local.size)
        assertEquals(3, review.added)
    }

    @Test
    fun newRulesKeepSourceOrderWithinMatchingUnitsAndFollowExistingRules() {
        val existing = rule("existing")
        val source =
            listOf(rule("s1"), rule("p1").copy(matchUnit = TTSMatchUnit.Paragraph), rule("s2"))
        val review = TTSOverrideImportDraft(listOf(existing), source).apply { selectAll() }.review()
        assertEquals(listOf("existing", "s1", "p1", "s2"), review.local.map { it.find })
        assertEquals(
            listOf("p1", "existing", "s1", "s2"),
            TTSOverrideCollections(local = review.local).orderedRules(TTSOverrideScope.Local)
                .map { it.find })
    }

    @Test
    fun changingASelectedConflictResetsThatGroupsDecision() {
        val draft = TTSOverrideImportDraft(
            listOf(rule()),
            listOf(rule(replacement = "fox"), rule(replacement = "bird"))
        )
        draft.selectAll()
        val id = draft.review().conflicts.single().group
        draft.chooseImported(id, true)
        draft.select(1, false)
        assertFalse(draft.review().conflicts.single().useImported)
    }

    @Test
    fun stagedPreviewIsTheResultThatWillBeSaved() {
        val old = rule("bird", "owl")
        val imported = rule("cat", "bird").copy(matchUnit = TTSMatchUnit.Paragraph)
        val review =
            TTSOverrideImportDraft(listOf(old), listOf(imported)).apply { selectAll() }.review()
        assertEquals(
            "owl.",
            TTSSpeechPlanner(TTSOverrideCollections(local = review.local).effectiveRules()).preview(
                "cat."
            ).text
        )
    }

    @Test
    fun registeringBookNamesPreservesPreviouslyObservedAliases() {
        val values = mutableMapOf<String, String>()
        val store = TTSOverrideImportStore(
            "book",
            { values.toMap() },
            { key, value -> values[key] = value })
        store.register(TTSOverrideBookInfo("book", "Old title", aliases = listOf("old")))
        store.register(
            TTSOverrideBookInfo(
                "book",
                "New title",
                aliases = listOf("new", "old", "book")
            )
        )
        val info = DataStore.mapper.readValue(
            values.getValue("$TTS_OVERRIDE_BOOKS/book"),
            TTSOverrideBookInfo::class.java
        )
        assertEquals("New title", info.title)
        assertEquals(listOf("old", "new"), info.aliases)
    }

    @Test
    fun commitChangesOnlyDestinationLocalAndRefreshesAfterSuccess() {
        val source = rule()
        val global = rule("global")
        val values = mutableMapOf(
            ttsLocalOverrideKey("source") to json(listOf(source)),
            EPUB_TTS_WORD_OVERRIDES to json(listOf(global)), "reader_bookmark/current" to "bookmark"
        )
        val before = values.toMap()
        var refreshes = 0
        val store = TTSOverrideImportStore(
            "current",
            { values.toMap() },
            { key, value -> values[key] = value },
            { refreshes++ })
        val expected = store.current()
        val draft = TTSOverrideImportDraft(expected.local, listOf(source)).apply { selectAll() }
        assertEquals(before, values) // Reviewing and previewing never write.
        val saved = store.commit(expected, draft.review().local) as TTSOverrideImportCommit.Saved
        assertEquals(draft.review().local, saved.collections.local)
        assertEquals(before, values.filterKeys { it != ttsLocalOverrideKey("current") })
        assertEquals(1, refreshes)
    }

    @Test
    fun changedDestinationOrGlobalsRequireAReviewWithoutWriting() {
        val values = mutableMapOf<String, String>()
        val store = TTSOverrideImportStore(
            "current",
            { values.toMap() },
            { _, _ -> fail("Must not overwrite newer data") })
        val expected = store.current()
        values[ttsLocalOverrideKey("current")] = json(listOf(rule("new")))
        assertTrue(store.commit(expected, listOf(rule())) is TTSOverrideImportCommit.Changed)
        val next = store.current()
        values[EPUB_TTS_WORD_OVERRIDES] = json(listOf(rule("global")))
        assertTrue(store.commit(next, listOf(rule())) is TTSOverrideImportCommit.Changed)
    }

    @Test
    fun unreadableDestinationIsNeverOverwritten() {
        val store = TTSOverrideImportStore(
            "current", { mapOf(ttsLocalOverrideKey("current") to "broken") },
            { _, _ -> fail("Must preserve unreadable data") })
        assertEquals(
            TTSOverrideImportCommit.Failed,
            store.commit(TTSOverrideCollections(), listOf(rule()))
        )
    }

    @Test
    fun damagedIndividualDestinationRulesAreNeverSilentlyReplaced() {
        val store = TTSOverrideImportStore(
            "current", { mapOf(ttsLocalOverrideKey("current") to """{"rules":[null]}""") },
            { _, _ -> fail("Must preserve unreadable data") })
        assertEquals(
            TTSOverrideImportCommit.Failed,
            store.commit(TTSOverrideCollections(), listOf(rule()))
        )
    }

    @Test
    fun aWriteFailureDoesNotReportSuccessOrRefreshPlayback() {
        var refreshed = false
        var reported = false
        val store = TTSOverrideImportStore(
            "current",
            { emptyMap() },
            { _, _ -> throw IllegalStateException("storage failure") },
            { refreshed = true },
            { reported = true })
        assertEquals(
            TTSOverrideImportCommit.Failed,
            store.commit(TTSOverrideCollections(), listOf(rule()))
        )
        assertFalse(refreshed)
        assertTrue(reported)
    }

    @Test
    fun existingInvalidRulesCanBePreservedWhileValidRulesAreImported() {
        val invalid = rule("[").copy(isRegex = true)
        val values = mutableMapOf(ttsLocalOverrideKey("current") to json(listOf(invalid)))
        val store = TTSOverrideImportStore(
            "current",
            { values.toMap() },
            { key, value -> values[key] = value })
        val current = store.current()
        val review =
            TTSOverrideImportDraft(current.local, listOf(rule())).apply { selectAll() }.review()
        val result = store.commit(current, review.local) as TTSOverrideImportCommit.Saved
        assertEquals(invalid, result.collections.local.first())
        assertEquals(2, result.collections.local.size)
    }

    @Test
    fun clearingSelectionsAndReturningToTheSameReviewNeverMutatesInputs() {
        val local = mutableListOf(rule("local"))
        val source = mutableListOf(rule("source"))
        val original = local.toList()
        val draft = TTSOverrideImportDraft(local, source)
        draft.selectAll()
        draft.review()
        draft.clearAll()
        assertEquals(original, draft.review().local)
        assertEquals(original, local)
        assertEquals("source", source.single().find)
        source.clear()
        assertEquals(1, draft.source.size)
    }

    @Test
    fun overlappingImportsCannotBothOverwriteTheSameDestinationSnapshot() {
        val values = ConcurrentHashMap<String, String>()
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = TTSOverrideImportStore("current", {
                val snapshot = values.toMap()
                ready.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                snapshot
            }, { key, value -> values[key] = value })
            val second = TTSOverrideImportStore(
                "current",
                { values.toMap() },
                { key, value -> values[key] = value })
            val one = listOf(rule("one"))
            val two = listOf(rule("two"))
            val writeOne = executor.submit<TTSOverrideImportCommit> {
                first.commit(
                    TTSOverrideCollections(),
                    one
                )
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val writeTwo = executor.submit<TTSOverrideImportCommit> {
                second.commit(
                    TTSOverrideCollections(),
                    two
                )
            }
            release.countDown()
            assertTrue(writeOne.get(5, TimeUnit.SECONDS) is TTSOverrideImportCommit.Saved)
            assertTrue(writeTwo.get(5, TimeUnit.SECONDS) is TTSOverrideImportCommit.Changed)
            assertEquals(one, decodeTTSRules(values[ttsLocalOverrideKey("current")]))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
