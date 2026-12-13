package com.lagradost.quicknovel

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.quicknovel.ui.settings.AiSettingsActivity
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap

@RunWith(AndroidJUnit4::class)
class TTSOverrideImportEditorTest {
    private fun json(rules: List<TTSWordOverride>) =
        DataStore.mapper.writeValueAsString(TTSWordOverrides(rules))

    private fun text(id: Int) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private class Fixture {
        val source = listOf(
            TTSWordOverride(find = "cat", replacement = "bird"),
            TTSWordOverride(find = "fox", replacement = "owl", enabled = false)
        )
        val local = listOf(TTSWordOverride(find = "cat", replacement = "dog"))
        val global = listOf(TTSWordOverride(find = "bird", replacement = "eagle"))
        private fun json(rules: List<TTSWordOverride>) =
            DataStore.mapper.writeValueAsString(TTSWordOverrides(rules))

        val values = ConcurrentHashMap(
            mapOf(
                "$TTS_OVERRIDE_BOOKS/source" to DataStore.mapper.writeValueAsString(
                    TTSOverrideBookInfo("source", "Source book")
                ),
                ttsLocalOverrideKey("source") to json(source),
                ttsLocalOverrideKey("current") to json(local),
                EPUB_TTS_WORD_OVERRIDES to json(global),
            )
        )
        val store = TTSOverrideImportStore(
            "current",
            { values.toMap() },
            { key, value -> values[key] = value })

        fun show(activity: AiSettingsActivity) {
            TTSOverrideEditor(
                activity,
                store.current(),
                { fail("Import must not use the whole-collection save") },
                previewContext = TTSOverridePreviewContext("cat.", "cat. fox."),
                createPreviewOutput = { throw AssertionError("Text preview must not initialize audio") },
                pauseNarration = {},
                importStore = store,
            ).show()
        }
    }

    /** Wait through the IO catalog load without sleeps or a production test hook. */
    private fun awaitText(text: String) {
        onView(isRoot()).inRoot(isDialog()).perform(object : ViewAction {
            override fun getConstraints(): Matcher<View> = isRoot()
            override fun getDescription(): String = "wait for import page text"
            override fun perform(controller: UiController, root: View) {
                fun contains(view: View): Boolean =
                    view.isShown && ((view is TextView && view.text.toString() == text) ||
                            (view is ViewGroup && (0 until view.childCount).any {
                                contains(
                                    view.getChildAt(
                                        it
                                    )
                                )
                            }))

                val deadline = SystemClock.uptimeMillis() + 5000
                do {
                    if (contains(root)) return
                    controller.loopMainThreadForAtLeast(25)
                } while (SystemClock.uptimeMillis() < deadline)
                throw AssertionError("Import page did not appear: $text")
            }
        })
    }

    private fun chooseAll() {
        onView(withId(R.id.import_rules)).perform(click())
        awaitText("Source book")
        onView(withId(R.id.search)).perform(replaceText("Source book"), closeSoftKeyboard())
        onView(allOf(withId(R.id.title), withText("Source book"))).perform(scrollTo(), click())
        onView(withId(R.id.select_all)).perform(click())
        onView(withId(android.R.id.button1)).perform(click())
        onView(withText(R.string.tts_import_keep_current)).check(matches(isChecked()))
    }

    @Test
    fun previewAndBackKeepSelectionsAndChoicesAndOnlyImportWritesLocalRules() {
        val fixture = Fixture()
        val before = fixture.values.toMap()
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity(fixture::show)
            chooseAll()
            onView(withText(R.string.tts_import_use_imported)).perform(scrollTo(), click())
            onView(withId(android.R.id.button3)).perform(click())
            onView(withId(R.id.output)).check(matches(withText("eagle.")))
            scenario.onActivity { assertEquals(before, fixture.values) }
            onView(withId(android.R.id.button2)).perform(click())
            onView(withText(R.string.tts_import_use_imported)).check(matches(isChecked()))
            onView(withId(android.R.id.button2)).perform(click()) // Selection remains checked.
            onView(withId(R.id.summary)).check(
                matches(
                    withText(
                        InstrumentationRegistry.getInstrumentation()
                            .targetContext.resources.getQuantityString(
                                R.plurals.tts_import_selected_count,
                                2,
                                2
                            )
                    )
                )
            )
            onView(withId(android.R.id.button1)).perform(click())
            onView(withText(R.string.tts_import_use_imported)).check(matches(isChecked()))
            onView(withId(android.R.id.button1)).perform(click())
            awaitText(text(R.string.tts_pronunciation_overrides))
            scenario.onActivity {
                val saved = fixture.store.current()
                assertEquals(listOf("bird", "owl"), saved.local.map { it.replacement })
                assertFalse(saved.local.last().enabled)
                assertEquals(fixture.global, saved.global)
                assertEquals(
                    before.filterKeys { it != ttsLocalOverrideKey("current") },
                    fixture.values.filterKeys { it != ttsLocalOverrideKey("current") })
            }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }

    @Test
    fun backingOutOfTheImportFlowDoesNotSaveAnything() {
        val fixture = Fixture()
        val before = fixture.values.toMap()
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity(fixture::show)
            chooseAll()
            onView(withText(R.string.tts_import_use_imported)).perform(scrollTo(), click())
            repeat(3) { onView(withId(android.R.id.button2)).perform(click()) }
            scenario.onActivity { assertEquals(before, fixture.values) }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }

    @Test
    fun newerDestinationRequiresAReviewAndResetsConflictChoices() {
        val fixture = Fixture()
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity(fixture::show)
            chooseAll()
            onView(withText(R.string.tts_import_use_imported)).perform(scrollTo(), click())
            val external = json(listOf(TTSWordOverride(find = "cat", replacement = "external")))
            scenario.onActivity { fixture.values[ttsLocalOverrideKey("current")] = external }
            onView(withId(android.R.id.button1)).perform(click())
            awaitText(text(R.string.tts_import_keep_current))
            onView(withText(R.string.tts_import_keep_current)).check(matches(isChecked()))
            scenario.onActivity {
                assertEquals(
                    external,
                    fixture.values[ttsLocalOverrideKey("current")]
                )
            }
            repeat(3) { onView(withId(android.R.id.button2)).perform(click()) }
            onView(withId(R.id.replacement)).check(
                matches(
                    withText(
                        InstrumentationRegistry.getInstrumentation()
                            .targetContext.getString(R.string.tts_override_read_as, "external")
                    )
                )
            )
            onView(withId(android.R.id.button1)).perform(click())
        }
    }
}
