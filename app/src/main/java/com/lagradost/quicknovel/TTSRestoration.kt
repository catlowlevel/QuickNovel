package com.lagradost.quicknovel

/** Choose the text to restore without changing playback or inventing a speech-start event. */
internal fun ttsRestorationTarget(
    autoCenter: Boolean,
    status: TTSHelper.TTSStatus,
    spoken: TTSSentenceStart?,
    highlighted: TTSHelper.TTSLine?,
): TTSHelper.TTSLine? {
    if (!autoCenter) return null
    return when (status) {
        TTSHelper.TTSStatus.IsRunning -> spoken?.line
        TTSHelper.TTSStatus.IsPaused -> highlighted ?: spoken?.line
        TTSHelper.TTSStatus.IsStopped -> null
    }
}
