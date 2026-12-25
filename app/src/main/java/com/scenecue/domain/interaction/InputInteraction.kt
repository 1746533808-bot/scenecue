package com.scenecue.domain.interaction

/**
 * Independent bottom interaction state machine.
 *
 * Input channels (TEXT / VOICE) are separate from the AI work modes
 * (OBSERVING / DIALOGUE / DIRECTING in DirectingMode). Switching channels or collapsing
 * the panel never clears the shared dialogue history.
 */
enum class InputChannel { NONE, TEXT, VOICE }

enum class InputInteractionState {
    COLLAPSED,
    TEXT_EXPANDED,
    VOICE_EXPANDED,
    VOICE_LISTENING,
    VOICE_PROCESSING,
    AI_RESPONDING
}

data class InputInteraction(
    val state: InputInteractionState = InputInteractionState.COLLAPSED,
    val channel: InputChannel = InputChannel.NONE
)

enum class InputInteractionEvent {
    OPEN_TEXT,
    OPEN_VOICE,
    COLLAPSE,
    VOICE_SPEECH_START,
    VOICE_SPEECH_END,
    VOICE_CANCELLED,
    VOICE_RECOGNIZED,
    TEXT_SUBMITTED,
    AI_RESPONSE_STARTED,
    RESPONSE_FINISHED,
    INTERRUPT
}

object InputInteractionReducer {

    fun reduce(current: InputInteraction, event: InputInteractionEvent): InputInteraction =
        when (event) {
            InputInteractionEvent.OPEN_TEXT ->
                InputInteraction(InputInteractionState.TEXT_EXPANDED, InputChannel.TEXT)

            InputInteractionEvent.OPEN_VOICE ->
                InputInteraction(InputInteractionState.VOICE_EXPANDED, InputChannel.VOICE)

            InputInteractionEvent.COLLAPSE ->
                InputInteraction(InputInteractionState.COLLAPSED, InputChannel.NONE)

            InputInteractionEvent.VOICE_SPEECH_START -> when {
                current.channel != InputChannel.VOICE -> current
                current.state == InputInteractionState.AI_RESPONDING ||
                    current.state == InputInteractionState.VOICE_EXPANDED ||
                    current.state == InputInteractionState.VOICE_LISTENING ->
                    InputInteraction(InputInteractionState.VOICE_LISTENING, InputChannel.VOICE)
                else -> current
            }

            InputInteractionEvent.VOICE_SPEECH_END -> when {
                current.channel == InputChannel.VOICE &&
                    current.state == InputInteractionState.VOICE_LISTENING ->
                    InputInteraction(InputInteractionState.VOICE_PROCESSING, InputChannel.VOICE)
                else -> current
            }

            InputInteractionEvent.VOICE_CANCELLED -> when {
                current.channel == InputChannel.VOICE &&
                    (current.state == InputInteractionState.VOICE_LISTENING ||
                        current.state == InputInteractionState.VOICE_PROCESSING) ->
                    InputInteraction(InputInteractionState.VOICE_EXPANDED, InputChannel.VOICE)
                else -> current
            }

            InputInteractionEvent.VOICE_RECOGNIZED -> when {
                current.channel == InputChannel.VOICE &&
                    (current.state == InputInteractionState.VOICE_PROCESSING ||
                        current.state == InputInteractionState.VOICE_LISTENING) ->
                    InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.VOICE)
                else -> current
            }

            InputInteractionEvent.TEXT_SUBMITTED -> when {
                current.channel == InputChannel.TEXT &&
                    (current.state == InputInteractionState.TEXT_EXPANDED ||
                        current.state == InputInteractionState.AI_RESPONDING) ->
                    InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.TEXT)
                else -> current
            }

            InputInteractionEvent.AI_RESPONSE_STARTED -> when {
                current.channel == InputChannel.TEXT &&
                    (current.state == InputInteractionState.TEXT_EXPANDED ||
                        current.state == InputInteractionState.AI_RESPONDING) ->
                    InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.TEXT)
                current.channel == InputChannel.VOICE &&
                    (current.state == InputInteractionState.VOICE_EXPANDED ||
                        current.state == InputInteractionState.VOICE_LISTENING ||
                        current.state == InputInteractionState.VOICE_PROCESSING) ->
                    InputInteraction(InputInteractionState.AI_RESPONDING, InputChannel.VOICE)
                else -> current
            }

            InputInteractionEvent.RESPONSE_FINISHED -> when (current.state) {
                InputInteractionState.AI_RESPONDING,
                InputInteractionState.VOICE_PROCESSING -> when (current.channel) {
                    InputChannel.TEXT -> InputInteraction(
                        InputInteractionState.TEXT_EXPANDED,
                        InputChannel.TEXT
                    )
                    InputChannel.VOICE -> InputInteraction(
                        InputInteractionState.VOICE_EXPANDED,
                        InputChannel.VOICE
                    )
                    InputChannel.NONE -> InputInteraction(
                        InputInteractionState.COLLAPSED,
                        InputChannel.NONE
                    )
                }
                else -> current
            }

            InputInteractionEvent.INTERRUPT -> when (current.state) {
                InputInteractionState.AI_RESPONDING -> when (current.channel) {
                    InputChannel.TEXT -> InputInteraction(
                        InputInteractionState.TEXT_EXPANDED,
                        InputChannel.TEXT
                    )
                    InputChannel.VOICE -> InputInteraction(
                        InputInteractionState.VOICE_LISTENING,
                        InputChannel.VOICE
                    )
                    InputChannel.NONE -> InputInteraction(
                        InputInteractionState.COLLAPSED,
                        InputChannel.NONE
                    )
                }
                else -> current
            }
        }
}
