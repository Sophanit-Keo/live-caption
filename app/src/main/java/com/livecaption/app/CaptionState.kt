package com.livecaption.app

import kotlinx.coroutines.flow.MutableStateFlow

/** Service status, observed by the settings screen. */
sealed interface CaptionStatus {
    data object Idle : CaptionStatus
    data class Preparing(val message: String) : CaptionStatus
    data object Running : CaptionStatus
    data class Error(val message: String) : CaptionStatus
}

/** Captions are running or about to. */
val CaptionStatus.isActive get() = this is CaptionStatus.Preparing || this is CaptionStatus.Running

object CaptionState {
    val status = MutableStateFlow<CaptionStatus>(CaptionStatus.Idle)

    /** The floating captions ignore touches (see [CaptionOverlay.setLocked]). */
    val locked = MutableStateFlow(false)

    /**
     * A line of a transcript is being read aloud. Captions keep quiet meanwhile, and don't
     * listen to it through the microphone.
     */
    val readingAloud = MutableStateFlow(false)

    /** The spoken languages that the running captions can go on translating when Gemini can't be reached. */
    var offlineLanguages = emptyList<SpeechLanguage>()

    /** Id of the transcript being recorded right now, if any. */
    val currentTranscript = MutableStateFlow<String?>(null)

    /** Bumped after every line added to [currentTranscript], so open screens can refresh. */
    val transcriptVersion = MutableStateFlow(0L)
}
