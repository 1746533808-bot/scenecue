package com.scenecue

import com.scenecue.domain.interaction.InputChannel
import com.scenecue.domain.interaction.InputInteraction
import com.scenecue.domain.interaction.InputInteractionEvent
import com.scenecue.domain.interaction.InputInteractionReducer
import com.scenecue.domain.interaction.InputInteractionState
import org.junit.Assert.assertEquals
import org.junit.Test

class InputInteractionReducerTest {

    private fun reduce(
        current: InputInteraction,
        event: InputInteractionEvent
    ): InputInteraction = InputInteractionReducer.reduce(current, event)

    @Test
    fun openAndCollapseChannels() {
        val collapsed = InputInteraction()
        assertEquals(InputInteractionState.COLLAPSED, collapsed.state)
        assertEquals(InputChannel.NONE, collapsed.channel)

        val text = reduce(collapsed, InputInteractionEvent.OPEN_TEXT)
        assertEquals(InputInteractionState.TEXT_EXPANDED, text.state)
        assertEquals(InputChannel.TEXT, text.channel)

        val voice = reduce(text, InputInteractionEvent.OPEN_VOICE)
        assertEquals(InputInteractionState.VOICE_EXPANDED, voice.state)
        assertEquals(InputChannel.VOICE, voice.channel)

        val textAgain = reduce(voice, InputInteractionEvent.OPEN_TEXT)
        assertEquals(InputInteractionState.TEXT_EXPANDED, textAgain.state)

        val closed = reduce(textAgain, InputInteractionEvent.COLLAPSE)
        assertEquals(InputInteractionState.COLLAPSED, closed.state)
        assertEquals(InputChannel.NONE, closed.channel)
    }

    @Test
    fun textTurnGoesRespondingThenBackToTextExpanded() {
        val text = InputInteraction(InputInteractionState.TEXT_EXPANDED, InputChannel.TEXT)

        val responding = reduce(text, InputInteractionEvent.TEXT_SUBMITTED)
        assertEquals(InputInteractionState.AI_RESPONDING, responding.state)
        assertEquals(InputChannel.TEXT, responding.channel)

        val done = reduce(responding, InputInteractionEvent.RESPONSE_FINISHED)
        assertEquals(InputInteractionState.TEXT_EXPANDED, done.state)
        assertEquals(InputChannel.TEXT, done.channel)
    }

    @Test
    fun voiceTurnGoesListeningProcessingRespondingThenWaitingForNextTurn() {
        var state = InputInteraction(InputInteractionState.VOICE_EXPANDED, InputChannel.VOICE)

        state = reduce(state, InputInteractionEvent.VOICE_SPEECH_START)
        assertEquals(InputInteractionState.VOICE_LISTENING, state.state)

        state = reduce(state, InputInteractionEvent.VOICE_SPEECH_END)
        assertEquals(InputInteractionState.VOICE_PROCESSING, state.state)

        state = reduce(state, InputInteractionEvent.VOICE_RECOGNIZED)
        assertEquals(InputInteractionState.AI_RESPONDING, state.state)
        assertEquals(InputChannel.VOICE, state.channel)

        state = reduce(state, InputInteractionEvent.RESPONSE_FINISHED)
        assertEquals(InputInteractionState.VOICE_EXPANDED, state.state)
        assertEquals(InputChannel.VOICE, state.channel)
    }

    @Test
    fun cancellingVoiceListeningReturnsToVoiceWaitingState() {
        val listening = InputInteraction(InputInteractionState.VOICE_LISTENING, InputChannel.VOICE)
        val cancelled = reduce(listening, InputInteractionEvent.VOICE_CANCELLED)
        assertEquals(InputInteractionState.VOICE_EXPANDED, cancelled.state)
        assertEquals(InputChannel.VOICE, cancelled.channel)

        val text = InputInteraction(InputInteractionState.TEXT_EXPANDED, InputChannel.TEXT)
        assertEquals(text, reduce(text, InputInteractionEvent.VOICE_CANCELLED))
    }

    @Test
    fun textAndVoiceShareRespondingStateButReturnToTheirOwnChannel() {
        val textResponding = InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.TEXT)
        val voiceResponding = InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.VOICE)

        assertEquals(
            InputInteractionState.TEXT_EXPANDED,
            reduce(textResponding, InputInteractionEvent.RESPONSE_FINISHED).state
        )
        assertEquals(
            InputInteractionState.VOICE_EXPANDED,
            reduce(voiceResponding, InputInteractionEvent.RESPONSE_FINISHED).state
        )
    }

    @Test
    fun switchingChannelDuringRespondingStopsOldChannelAndKeepsChannel() {
        val textResponding = InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.TEXT)

        val switched = reduce(textResponding, InputInteractionEvent.OPEN_VOICE)
        assertEquals(InputInteractionState.VOICE_EXPANDED, switched.state)
        assertEquals(InputChannel.VOICE, switched.channel)

        val back = reduce(switched, InputInteractionEvent.OPEN_TEXT)
        assertEquals(InputInteractionState.TEXT_EXPANDED, back.state)
        assertEquals(InputChannel.TEXT, back.channel)
    }

    @Test
    fun interruptDuringVoiceAnsweringGoesToListeningAndDuringTextGoesToTextIdle() {
        val voiceAnswering = InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.VOICE)
        val interruptedVoice = reduce(voiceAnswering, InputInteractionEvent.INTERRUPT)
        assertEquals(InputInteractionState.VOICE_LISTENING, interruptedVoice.state)
        assertEquals(InputChannel.VOICE, interruptedVoice.channel)

        val textAnswering = InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.TEXT)
        val interruptedText = reduce(textAnswering, InputInteractionEvent.INTERRUPT)
        assertEquals(InputInteractionState.TEXT_EXPANDED, interruptedText.state)
        assertEquals(InputChannel.TEXT, interruptedText.channel)
    }

    @Test
    fun newSpeechDuringVoiceAnsweringInterruptsIntoListening() {
        val voiceAnswering = InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.VOICE)
        val listening = reduce(voiceAnswering, InputInteractionEvent.VOICE_SPEECH_START)
        assertEquals(InputInteractionState.VOICE_LISTENING, listening.state)
        assertEquals(InputChannel.VOICE, listening.channel)
    }

    @Test
    fun eventsOnWrongChannelAreIgnored() {
        val text = InputInteraction(InputInteractionState.TEXT_EXPANDED, InputChannel.TEXT)
        assertEquals(text, reduce(text, InputInteractionEvent.VOICE_SPEECH_START))
        assertEquals(text, reduce(text, InputInteractionEvent.VOICE_SPEECH_END))
        assertEquals(text, reduce(text, InputInteractionEvent.VOICE_RECOGNIZED))

        val collapsed = InputInteraction()
        assertEquals(collapsed, reduce(collapsed, InputInteractionEvent.TEXT_SUBMITTED))
        assertEquals(collapsed, reduce(collapsed, InputInteractionEvent.RESPONSE_FINISHED))
        assertEquals(collapsed, reduce(collapsed, InputInteractionEvent.INTERRUPT))
    }
}
