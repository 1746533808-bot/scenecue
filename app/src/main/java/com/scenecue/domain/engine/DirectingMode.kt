package com.scenecue.domain.engine

/**
 * Interaction state of the AI director within the Live workspace. This is independent from
 * DirectorPhase: phase describes where we are in the filmmaking flow, while DirectingMode
 * describes how the AI is interacting with the user right now.
 *
 * - OBSERVING: silently watches and updates visual hints, no proactive advice bubble.
 * - DIALOGUE: user is holding the talk control / conversing with the director.
 * - DIRECTING: AI has actionable advice for the current shot and shows a short instruction.
 */
enum class DirectingMode { OBSERVING, DIALOGUE, DIRECTING }
