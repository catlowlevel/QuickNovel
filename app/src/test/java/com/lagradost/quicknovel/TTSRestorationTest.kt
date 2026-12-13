package com.lagradost.quicknovel

import org.junit.Assert.*
import org.junit.Test

class TTSRestorationTest {
    private val spoken = TTSSentenceStart(1, TTSHelper.TTSLine("The bus arrived.", 0, 16, 3))
    private val selected = TTSHelper.TTSLine("Everyone stepped outside.", 17, 42, 3)

    @Test
    fun runningNarrationRestoresActualSpeechInsteadOfTheNextPreparedHighlight() {
        assertSame(
            spoken.line,
            ttsRestorationTarget(true, TTSHelper.TTSStatus.IsRunning, spoken, selected)
        )
    }

    @Test
    fun lockingThenPausingRestoresTheHighlightedSentenceOnUnlock() {
        assertSame(
            selected,
            ttsRestorationTarget(true, TTSHelper.TTSStatus.IsPaused, spoken, selected)
        )
    }

    @Test
    fun pausedSelectedTextCanBeRestoredBeforeAnySpeechStart() {
        assertSame(
            selected,
            ttsRestorationTarget(true, TTSHelper.TTSStatus.IsPaused, null, selected)
        )
    }

    @Test
    fun aPausedSessionCanFallBackToItsLastSpeechIfNoHighlightIsAvailable() {
        assertSame(
            spoken.line,
            ttsRestorationTarget(true, TTSHelper.TTSStatus.IsPaused, spoken, null)
        )
    }

    @Test
    fun aStoppedSessionCannotRestoreStaleSpeechOrHighlights() {
        assertNull(ttsRestorationTarget(true, TTSHelper.TTSStatus.IsStopped, spoken, selected))
    }

    @Test
    fun disabledAutoCenteringKeepsBookmarkRestorationForBothRunningAndPausedSessions() {
        for (status in listOf(TTSHelper.TTSStatus.IsRunning, TTSHelper.TTSStatus.IsPaused)) {
            assertNull(ttsRestorationTarget(false, status, spoken, selected))
        }
    }

    @Test
    fun aHighlightAloneDoesNotPretendSpeechStartedInARunningSession() {
        assertNull(ttsRestorationTarget(true, TTSHelper.TTSStatus.IsRunning, null, selected))
        assertNull(ttsRestorationTarget(true, TTSHelper.TTSStatus.IsPaused, null, null))
    }
}
