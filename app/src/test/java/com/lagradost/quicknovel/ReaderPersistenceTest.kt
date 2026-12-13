package com.lagradost.quicknovel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ag2s.epublib.domain.Author
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.Identifier
import me.ag2s.epublib.domain.Resource
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import javax.xml.namespace.QName

class ReaderPersistenceTest {
    private fun epub(identifier: String? = "urn:uuid:book-a", title: String = "Same title") =
        EpubBook().apply {
            metadata.addTitle(title)
            metadata.addAuthor(Author("An Author"))
            if (identifier != null) metadata.addIdentifier(Identifier("UUID", identifier))
            addSection("Chapter 1", Resource("one.xhtml"))
            addSection("Chapter 2", Resource("two.xhtml"))
        }

    @Test
    fun replacingTheExportedFileDoesNotChangeBookIdentity() {
        val first = epub()
        val replaced = epub()
        assertEquals(epubPlaybackBookKey(first), epubPlaybackBookKey(replaced))
        assertNotEquals(epubPlaybackBookKey(first), epubPlaybackBookKey(epub("urn:uuid:book-b")))
        assertNotEquals(
            epubPlaybackBookKey(first),
            epubPlaybackBookKey(epub(title = "Another title"))
        )
    }

    @Test
    fun generatedBooksKeepIdentityWhenTheirRandomIdentifiersAndChaptersChange() {
        val first = epub().apply { metadata.otherProperties[QName("QuickNovel-id")] = "123" }
        val updated = epub("new-export-uuid").apply {
            metadata.otherProperties[QName("QuickNovel-id")] = "123"
            addSection("Chapter 3", Resource("three.xhtml"))
        }
        val other = epub().apply { metadata.otherProperties[QName("QuickNovel-id")] = "456" }
        assertEquals(epubPlaybackBookKey(first), epubPlaybackBookKey(updated))
        assertNotEquals(epubPlaybackBookKey(first), epubPlaybackBookKey(other))
    }

    @Test
    fun missingIdentifiersDoNotUseTheLibrarysRandomDefaultUuid() {
        assertEquals(epubPlaybackBookKey(epub(null)), epubPlaybackBookKey(epub(null)))
        val emptyIdentifiers = epub(null).apply { metadata.identifiers = emptyList() }
        assertEquals(epubPlaybackBookKey(epub(null)), epubPlaybackBookKey(emptyIdentifiers))
        val differentSpine = epub(null).apply { addSection("Other", Resource("other.xhtml")) }
        assertNotEquals(epubPlaybackBookKey(epub(null)), epubPlaybackBookKey(differentSpine))
    }

    @Test
    fun currentUriRulesAndNarrationMigrateTogetherAndSurviveTheNextUriChange() {
        val stableId = epubPlaybackBookKey(epub())
        val oldUriId = ttsPlaybackBookKey("epub", "content://downloads/old-id")
        val newUriId = ttsPlaybackBookKey("epub", "content://downloads/new-id")
        val rules = TTSWordOverrides(
            listOf(
                TTSWordOverride(
                    find = "Li",
                    replacement = "Lee",
                    enabled = false
                )
            )
        )
        val position = TTSPlaybackBookmark(4, 7, "chapter-five.xhtml", 120)
        val values = mutableMapOf(
            ttsLocalOverrideKey(oldUriId) to DataStore.mapper.writeValueAsString(rules),
            "$EPUB_TTS_POSITION/$oldUriId" to DataStore.mapper.writeValueAsString(position),
        )
        migrateReaderPreferences(
            stableId,
            listOf(oldUriId),
            values::get
        ) { key, value -> values[key] = value }
        migrateReaderPreferences(
            stableId,
            listOf(newUriId),
            values::get
        ) { key, value -> values[key] = value }
        assertEquals(
            rules,
            DataStore.mapper.readValue(
                values[ttsLocalOverrideKey(stableId)],
                TTSWordOverrides::class.java
            )
        )
        assertEquals(
            position,
            DataStore.mapper.readValue(
                values["$EPUB_TTS_POSITION/$stableId"],
                TTSPlaybackBookmark::class.java
            )
        )
        assertTrue(values.containsKey(ttsLocalOverrideKey(oldUriId)))
    }

    @Test
    fun migrationDoesNotResurrectDeletedRulesOrOverwriteNewerBookmarks() {
        val emptyRules = DataStore.mapper.writeValueAsString(TTSWordOverrides())
        val current = DataStore.mapper.writeValueAsString(TTSPlaybackBookmark(4, 1, "five.xhtml"))
        val values = mutableMapOf(
            ttsLocalOverrideKey("stable") to emptyRules,
            "$EPUB_TTS_POSITION/stable" to current,
            ttsLocalOverrideKey("old") to "old rules",
            "$EPUB_TTS_POSITION/old" to "old position",
        )
        migrateReaderPreferences(
            "stable",
            listOf("old"),
            values::get
        ) { _, _ -> fail("Must preserve existing state") }
        assertEquals(emptyRules, values[ttsLocalOverrideKey("stable")])
        assertEquals(current, values["$EPUB_TTS_POSITION/stable"])
    }

    @Test
    fun duplicateTitlesDoNotMoveLegacyResumeBackToTheFirstMatch() {
        assertEquals(4, legacyReaderChapter(4, "Chapter", List(6) { "Chapter" }))
        assertEquals(2, legacyReaderChapter(1, "Two", listOf("Intro", "One", "Two")))
        assertEquals(4, legacyReaderChapter(4, null, List(6) { "Chapter" }))
        assertEquals(4, legacyReaderChapter(4, "Removed", List(6) { "Chapter" }))
        assertEquals(0, legacyReaderChapter(null, null, emptyList()))
    }

    @Test
    fun readerBookmarkUsesChapterIdentityAndOriginalCharactersAcrossReordering() {
        val saved = ReaderBookmark(4, "five.xhtml", 125)
        val restored = DataStore.mapper.readValue(
            DataStore.mapper.writeValueAsString(saved),
            ReaderBookmark::class.java
        )
        assertEquals(saved, restored)
        assertEquals(1, restored.resolveChapter(listOf("intro.xhtml", "five.xhtml")))
        assertNull(restored.resolveChapter(listOf("other.xhtml")))
        assertNull(restored.copy(character = -1).resolveChapter(listOf("five.xhtml")))
    }

    @Test
    fun finalFlushSavesChapterFiveEvenAfterTheViewModelScopeIsCancelled() = runBlocking {
        val writes = mutableListOf<ReaderBookmark>()
        val progress = ReaderProgressSaver<ReaderBookmark>(writes::add)
        val chapterThree = ReaderBookmark(2, "three.xhtml", 10)
        val chapterFive = ReaderBookmark(4, "five.xhtml", 120)
        progress.update(chapterThree)
        progress.flush()
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        scope.cancel()
        progress.update(chapterFive)
        scope.launch { progress.flush() }.join()
        assertEquals(chapterThree, writes.last())
        progress.flush()
        assertEquals(listOf(chapterThree, chapterFive), writes)
    }

    @Test
    fun queuedPeriodicSaveCannotOverwriteTheFinalPosition() {
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val writes = mutableListOf<Int>()
            val progress = ReaderProgressSaver<Int>(writes::add)
            val waiting = CountDownLatch(1)
            executor.submit { waiting.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            progress.update(3)
            val queued = executor.submit { progress.flush() }
            progress.update(5)
            progress.flush()
            release.countDown()
            queued.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(5), writes)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
