package com.scenecue.domain.engine

/**
 * Interaction state of the AI director within the Live workspace. This is independent from
 * DirectorPhase: phase describes where we are in the filmmaking flow, while DirectingMode
 * describes how the AI is interacting with the user right now.
 *
 * - OBSERVING: default; silently watches and updates visual hints, no proactive advice bubble.
 * - DIALOGUE: user is holding the talk control / conversing with the director.
 * - DIRECTING: user explicitly enabled director mode; shows short proactive advice.
 *
 * Analysis results never auto-switch this mode. `DirectorState.directorModeEnabled` stores
 * the user's choice, and leaving DIALOGUE returns to DIRECTING/OBSERVING based on it.
 */
enum class DirectingMode { OBSERVING, DIALOGUE, DIRECTING }
