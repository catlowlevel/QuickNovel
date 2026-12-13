package com.lagradost.quicknovel

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lagradost.quicknovel.DataStore.getKey
import com.lagradost.quicknovel.DataStore.getSharedPrefs
import com.lagradost.quicknovel.DataStore.setKey
import com.lagradost.quicknovel.ui.ScrollIndex
import com.lagradost.quicknovel.ui.ScrollVisibilityIndex
import com.lagradost.quicknovel.ui.TextVisualLine
import com.lagradost.quicknovel.ui.settings.AiSettingsActivity
import kotlinx.coroutines.cancel
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.domain.Identifier
import me.ag2s.epublib.domain.Resource
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ReaderPersistenceLifecycleTest {
    private fun epub(title: String) = EpubBook().apply {
        metadata.addTitle(title)
        metadata.addIdentifier(Identifier("UUID", title))
        repeat(6) { index ->
            addSection(
                "Chapter ${index + 1}",
                Resource("chapter${index + 1}.xhtml")
            )
        }
    }

    private fun model(store: ViewModelStore) =
        ViewModelProvider(
            store,
            ViewModelProvider.NewInstanceFactory()
        )[ReadActivityViewModel::class.java]

    @Test
    fun clearingTheActualViewModelPersistsTheLastBackgroundNarrationPositionAfterScopeCancellation() {
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val title = "reader-persistence-${UUID.randomUUID()}"
                val book = RegularBook(epub(title), "content://test/$title")
                val store = ViewModelStore()
                val prefs = activity.getSharedPrefs()
                try {
                    val reader = model(store)
                    reader.init(book, activity)
                    reader.leftApp()
                    assertTrue(reader.followBackgroundNarration(ScrollIndex(2, 0, 10)))
                    reader.leftApp() // Make chapter three the previously persisted position.
                    assertEquals(
                        2,
                        activity.getKey<ReaderBookmark>(
                            EPUB_READER_BOOKMARK,
                            book.playbackId()
                        )?.chapter
                    )
                    reader.rememberNarrationPosition(ReaderBookmark(4, book.chapterId(4), 120))
                    reader.resumedApp()
                    // The chapter above the spoken sentence remains at the top of the viewport.
                    val oldViewport = TextVisualLine(10, 20, 2, 0, 100, 120)
                    reader.onScroll(
                        ScrollVisibilityIndex(
                            oldViewport, oldViewport, oldViewport,
                            oldViewport, oldViewport, oldViewport
                        )
                    )
                    reader.viewModelScope.cancel()
                    store.clear() // ViewModel.onCleared must flush without launching another coroutine.
                    assertEquals(
                        ReaderBookmark(4, book.chapterId(4), 120),
                        activity.getKey<ReaderBookmark>(EPUB_READER_BOOKMARK, book.playbackId()),
                    )
                    assertEquals(4, activity.getKey<Int>(EPUB_CURRENT_POSITION, title))
                    assertEquals(
                        "Chapter 5",
                        activity.getKey<String>(EPUB_CURRENT_POSITION_CHAPTER, title)
                    )
                } finally {
                    store.clear()
                    val editor = prefs.edit()
                    prefs.all.keys.filter {
                        it.contains(title) || it.endsWith("/${book.playbackId()}") ||
                                it.endsWith("/${book.id}")
                    }.forEach(editor::remove)
                    editor.apply()
                }
            }
        }
    }

    @Test
    fun deliberatelyNavigatingAfterStoppingNarrationReplacesTheNarrationResumePoint() {
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val title = "reader-navigation-${UUID.randomUUID()}"
                val book = RegularBook(epub(title), "content://test/$title")
                val store = ViewModelStore()
                val prefs = activity.getSharedPrefs()
                try {
                    val reader = model(store)
                    reader.init(book, activity)
                    reader.rememberNarrationPosition(ReaderBookmark(4, book.chapterId(4), 120))
                    reader.onReaderNavigation()
                    val manualPosition = TextVisualLine(25, 35, 3, 0, 100, 120)
                    reader.onScroll(
                        ScrollVisibilityIndex(
                            manualPosition, manualPosition, manualPosition,
                            manualPosition, manualPosition, manualPosition
                        )
                    )
                    reader.leftApp()
                    assertEquals(
                        ReaderBookmark(3, book.chapterId(3), 25),
                        activity.getKey<ReaderBookmark>(EPUB_READER_BOOKMARK, book.playbackId())
                    )
                } finally {
                    store.clear()
                    val editor = prefs.edit()
                    prefs.all.keys.filter {
                        it.contains(title) || it.endsWith("/${book.playbackId()}") ||
                                it.endsWith("/${book.id}")
                    }.forEach(editor::remove)
                    editor.apply()
                }
            }
        }
    }

    @Test
    fun openingTheSameBookFromAReplacedExportRetainsMigratedLocalOverrides() {
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val title = "reader-overrides-${UUID.randomUUID()}"
                val data = epub(title)
                val originalUri = "content://test/$title/old"
                val oldKey = ttsLocalOverrideKey(ttsPlaybackBookKey("epub", originalUri))
                val bookId = epubPlaybackBookKey(data)
                val store = ViewModelStore()
                val nextStore = ViewModelStore()
                val rules =
                    listOf(TTSWordOverride(find = "Li", replacement = "Lee", enabled = false))
                try {
                    activity.setKey(oldKey, TTSWordOverrides(rules))
                    val original = model(store)
                    original.init(RegularBook(data, originalUri), activity)
                    assertEquals(rules, original.pronunciationOverrideCollections().local)
                    store.clear()
                    val reopened = model(nextStore)
                    reopened.init(RegularBook(data, "content://test/$title/replaced"), activity)
                    assertEquals(rules, reopened.pronunciationOverrideCollections().local)
                } finally {
                    store.clear()
                    nextStore.clear()
                    activity.getSharedPrefs().edit().remove(oldKey)
                        .remove(ttsLocalOverrideKey(bookId)).apply()
                }
            }
        }
    }
}
