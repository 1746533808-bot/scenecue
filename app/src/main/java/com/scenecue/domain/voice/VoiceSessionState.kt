package com.scenecue.domain.voice

/**
 * Continuous voice session state (tap-to-start, hands-free-ready):
 * OFF -> (user taps mic) -> LISTENING -> (speech end) -> ANSWERING -> (playback end) -> WAITING.
 * WAITING is the open-mic idle state for the next turn; no second tap is needed.
 * While ANSWERING, new user speech/input interrupts TTS and starts a new turn.
 */
enum class VoiceSessionState { OFF, LISTENING, ANSWERING, WAITING }

enum class VoiceSessionEvent {
    START,
    STOP,
    SPEECH_STARTED,
    SPEECH_ENDED,
    PLAYBACK_FINISHED,
    INTERRUPT
}

object VoiceSessionReducer {
    fun reduce(state: VoiceSessionState, event: VoiceSessionEvent): VoiceSessionState =
        when (event) {
            VoiceSessionEvent.START -> if (state == VoiceSessionState.OFF) {
                VoiceSessionState.LISTENING
            } else {
                state
            }
            VoiceSessionEvent.STOP -> VoiceSessionState.OFF
            VoiceSessionEvent.SPEECH_STARTED -> if (state == VoiceSessionState.OFF) {
                VoiceSessionState.OFF
            } else {
                VoiceSessionState.LISTENING
            }
            VoiceSessionEvent.SPEECH_ENDED -> if (state == VoiceSessionState.OFF) {
                VoiceSessionState.OFF
            } else {
                VoiceSessionState.ANSWERING
            }
            VoiceSessionEvent.PLAYBACK_FINISHED -> if (state == VoiceSessionState.ANSWERING) {
                VoiceSessionState.WAITING
            } else {
                state
            }
            VoiceSessionEvent.INTERRUPT -> if (state == VoiceSessionState.ANSWERING) {
                VoiceSessionState.LISTENING
            } else {
                state
            }
        }
}
