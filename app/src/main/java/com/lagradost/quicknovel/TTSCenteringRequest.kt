package com.lagradost.quicknovel

/** Recheck speech after restoration; ordinary duplicate delivery and touch release do not start a scroll. */
internal class TTSCenteringRequest {
    private val starts = TTSSentenceStartCursor()
    var sentence: TTSHelper.TTSLine? = null
        private set
    private var pending = false
    private var restorable = false
    private var restoring = false
    private var visible = false
    private var touching = false

    val canRun: Boolean get() = pending && visible && !touching

    fun onSentenceStarted(start: TTSSentenceStart?): Boolean {
        sentence = starts.take(start) ?: return false
        restorable = true
        restoring = false
        pending = !touching
        return true
    }

    fun onVisibilityChanged(visible: Boolean) {
        val returning = visible && !this.visible
        this.visible = visible
        if (!visible) touching = false
        if (returning && restorable) {
            restoring = true
            pending = true
        }
    }

    fun onPositionRestored(line: TTSHelper.TTSLine? = null): Boolean {
        if (line != null) {
            sentence = line
            restorable = true
        }
        if (!restorable) return false
        restoring = true
        pending = !touching
        return true
    }

    fun onPlaybackPaused() {
        // Pause stops ordinary speech following, but an unlock restoration must still finish.
        if (!restoring) pending = false
    }

    fun onTouchStarted() {
        touching = true
        restoring = false
        // Yield now; a later app return may still need to restore the spoken sentence.
        pending = false
    }

    fun onTouchEnded() {
        touching = false
    }

    fun cancel(clearTouch: Boolean = false) {
        pending = false
        restorable = false
        restoring = false
        if (clearTouch) touching = false
    }

    fun complete() {
        // Completing a scroll does not make the utterance obsolete after a viewport restoration.
        pending = false
        restoring = false
    }
}
