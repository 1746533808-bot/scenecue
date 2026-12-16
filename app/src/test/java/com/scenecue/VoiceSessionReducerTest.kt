package com.scenecue

import com.scenecue.domain.voice.VoiceSessionEvent
import com.scenecue.domain.voice.VoiceSessionReducer
import com.scenecue.domain.voice.VoiceSessionState
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSessionReducerTest {

    private fun step(state: VoiceSessionState, event: VoiceSessionEvent): VoiceSessionState =
        VoiceSessionReducer.reduce(state, event)

    @Test
    fun startAndStopSession() {
        assertEquals(
            VoiceSessionState.LISTENING,
            step(VoiceSessionState.OFF, VoiceSessionEvent.START)
        )
        assertEquals(
            VoiceSessionState.LISTENING,
            step(VoiceSessionState.LISTENING, VoiceSessionEvent.START)
        )
        assertEquals(
            VoiceSessionState.OFF,
            step(VoiceSessionState.ANSWERING, VoiceSessionEvent.STOP)
        )
    }

    @Test
    fun turnLifecycleListeningAnsweringWaiting() {
        var state = step(VoiceSessionState.OFF, VoiceSessionEvent.START)
        assertEquals(VoiceSessionState.LISTENING, state)

        state = step(state, VoiceSessionEvent.SPEECH_ENDED)
        assertEquals(VoiceSessionState.ANSWERING, state)

        state = step(state, VoiceSessionEvent.PLAYBACK_FINISHED)
        assertEquals(VoiceSessionState.WAITING, state)

        state = step(state, VoiceSessionEvent.SPEECH_STARTED)
        assertEquals(VoiceSessionState.LISTENING, state)

        state = step(state, VoiceSessionEvent.SPEECH_ENDED)
        assertEquals(VoiceSessionState.ANSWERING, state)
    }

    @Test
    fun interruptDuringAnsweringReturnsToListening() {
        val answering = step(VoiceSessionState.LISTENING, VoiceSessionEvent.SPEECH_ENDED)
        assertEquals(VoiceSessionState.ANSWERING, answering)

        assertEquals(
            VoiceSessionState.LISTENING,
            step(answering, VoiceSessionEvent.INTERRUPT)
        )
        assertEquals(
            VoiceSessionState.WAITING,
            step(VoiceSessionState.WAITING, VoiceSessionEvent.INTERRUPT)
        )
    }

    @Test
    fun speechEventsDoNotActivateAnOffSession() {
        assertEquals(
            VoiceSessionState.OFF,
            step(VoiceSessionState.OFF, VoiceSessionEvent.SPEECH_STARTED)
        )
        assertEquals(
            VoiceSessionState.OFF,
            step(VoiceSessionState.OFF, VoiceSessionEvent.SPEECH_ENDED)
        )
        assertEquals(
            VoiceSessionState.OFF,
            step(VoiceSessionState.OFF, VoiceSessionEvent.PLAYBACK_FINISHED)
        )
        assertEquals(
            VoiceSessionState.OFF,
            step(VoiceSessionState.OFF, VoiceSessionEvent.INTERRUPT)
        )
    }

    @Test
    fun playbackFinishedOnlyLeavesAnswering() {
        assertEquals(
            VoiceSessionState.WAITING,
            step(VoiceSessionState.ANSWERING, VoiceSessionEvent.PLAYBACK_FINISHED)
        )
        assertEquals(
            VoiceSessionState.WAITING,
            step(VoiceSessionState.WAITING, VoiceSessionEvent.PLAYBACK_FINISHED)
        )
        assertEquals(
            VoiceSessionState.LISTENING,
            step(VoiceSessionState.LISTENING, VoiceSessionEvent.PLAYBACK_FINISHED)
        )
    }
}
