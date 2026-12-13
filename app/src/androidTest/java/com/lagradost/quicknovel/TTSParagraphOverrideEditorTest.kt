package com.lagradost.quicknovel

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.tabs.TabLayout
import com.lagradost.quicknovel.ui.settings.AiSettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TTSParagraphOverrideEditorTest {
    @Test
    fun previewInputsSurviveBackAndUnitChangesWhileNewDraftRulesAreApplied() {
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                TTSOverrideEditor(
                    activity, TTSOverrideCollections(), { fail("Preview must not save") },
                    previewContext = TTSOverridePreviewContext("First.", "First. Second. Last."),
                    createPreviewOutput = { throw AssertionError("Text preview must not initialize audio") },
                    pauseNarration = { fail("Opening Preview must not pause narration") },
                ).show()
            }
            onView(withId(android.R.id.button3)).perform(click()) // Add rule.
            onView(withId(R.id.find)).perform(replaceText("First"), closeSoftKeyboard())
            onView(withId(R.id.replacement)).perform(replaceText("Changed"), closeSoftKeyboard())
            onView(withId(android.R.id.button3)).perform(click())
            onView(withId(R.id.input)).check(matches(withText("First.")))
            onView(withId(R.id.input)).perform(
                replaceText("First. Custom sentence."),
                closeSoftKeyboard()
            )
            onView(withId(R.id.output)).check(matches(withText("Changed. Custom sentence.")))
            onView(withId(android.R.id.button2)).perform(click())
            onView(withId(R.id.replacement)).perform(replaceText("Updated"), closeSoftKeyboard())
            onView(withId(android.R.id.button3)).perform(click())
            onView(withId(R.id.input)).check(matches(withText("First. Custom sentence.")))
            onView(withId(R.id.output)).check(matches(withText("Updated. Custom sentence.")))
            onView(withId(android.R.id.button2)).perform(click())
            onView(withText(R.string.tts_override_paragraph)).perform(click())
            onView(withId(android.R.id.button3)).perform(click())
            onView(withId(R.id.input)).check(matches(withText("First. Second. Last.")))
            onView(withId(R.id.input)).perform(
                replaceText("First. Custom paragraph."),
                closeSoftKeyboard()
            )
            onView(withId(android.R.id.button2)).perform(click())
            onView(withText(R.string.tts_override_sentence)).perform(click())
            onView(withId(android.R.id.button3)).perform(click())
            onView(withId(R.id.input)).check(matches(withText("First. Custom sentence.")))
            onView(withId(android.R.id.button2)).perform(click())
            onView(withText(R.string.tts_override_paragraph)).perform(click())
            onView(withId(android.R.id.button3)).perform(click())
            onView(withId(R.id.input)).check(matches(withText("First. Custom paragraph.")))
            onView(withId(R.id.output)).check(matches(withText("Updated. Custom paragraph.")))
            onView(withId(android.R.id.button2)).perform(click())
            onView(withId(android.R.id.button2)).perform(click()) // Cancel rule.
            onView(withId(android.R.id.button1)).perform(click()) // Done.
        }
    }

    @Test
    fun paragraphPreviewUsesFullContextAndPreservesTheUnsavedMatchingUnit() {
        var saved: TTSOverrideCollections? = null
        ActivityScenario.launch(AiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                TTSOverrideEditor(
                    context = activity,
                    initialCollections = TTSOverrideCollections(),
                    save = { saved = it },
                    previewContext = TTSOverridePreviewContext("First.", "First. Second. Last."),
                    createPreviewOutput = { throw AssertionError("Text preview must not initialize audio") },
                    pauseNarration = {},
                ).show()
            }
            onView(withId(android.R.id.button3)).perform(click()) // Add rule
            onView(withId(R.id.match_unit)).check { view, error ->
                if (error != null) throw error
                assertEquals(TTSMatchUnit.Sentence.ordinal, (view as TabLayout).selectedTabPosition)
            }
            onView(withId(R.id.find)).perform(replaceText("First. Second."), closeSoftKeyboard())
            onView(withId(R.id.replacement)).perform(replaceText("Changed."), closeSoftKeyboard())
            onView(withText(R.string.tts_override_paragraph)).perform(click())
            // Matching unit remains independent of the regex toggle.
            onView(withId(R.id.regex)).perform(click(), click())
            onView(withId(android.R.id.button3)).perform(click()) // Preview unsaved rule
            onView(withId(R.id.input)).check(matches(withText("First. Second. Last.")))
            onView(withId(R.id.output)).check(matches(withText("Changed. Last.")))
            scenario.onActivity { assertNull(saved) }
            onView(withId(android.R.id.button2)).perform(click()) // Back to draft
            onView(withId(R.id.match_unit)).check { view, error ->
                if (error != null) throw error
                assertEquals(
                    TTSMatchUnit.Paragraph.ordinal,
                    (view as TabLayout).selectedTabPosition
                )
            }
            onView(withId(R.id.find)).check(matches(withText("First. Second.")))
            onView(withId(R.id.replacement)).check(matches(withText("Changed.")))
            onView(withId(android.R.id.button1)).perform(click()) // Save
            scenario.onActivity {
                val rule = saved!!.local.single()
                assertEquals(TTSMatchUnit.Paragraph, rule.matchUnit)
                assertFalse(rule.isRegex)
                assertEquals("First. Second.", rule.find)
            }
            onView(withId(android.R.id.button1)).perform(click()) // Done
        }
    }
}
