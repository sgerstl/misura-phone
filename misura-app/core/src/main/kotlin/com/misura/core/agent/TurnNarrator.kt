package com.misura.core.agent

import java.util.Locale
import kotlin.math.roundToInt

/** The step after the current one: what to do there and how far it is from the current one. */
data class NextStep(val stepNumber: Int, val instruction: String, val metres: Int?)

/**
 * What Misura says for one update of a running navigation (the SDK's step feed, about once a second): each turn once when it becomes
 * the next one, with its distance, and once more when it is [soonMetres] away. Pure, so the timing rules are tested here, not on a walk.
 *
 * The start of a route says the road and the first turn ("Follow Main Street for 600 metres, then turn left onto Park Lane"): the
 * SDK's own start line names a compass direction, which means nothing on foot with the phone in a pocket (2 Dec walk).
 */
class TurnNarrator(private val soonMetres: Int) {
    private var step: Int? = null
    private var close = false
    /** A step whose "in N metres" the start line already said. */
    private var announced: Int? = null
    /** What was last said, so a new route that starts the same way is not said twice. */
    private var lastKey: String? = null
    private var rerouted = false

    /**
     * [depart] = the SDK marks this step as the start of the route; [road] its road; [after] the step that follows it.
     * Returns the line to say, or null.
     */
    fun next(stepNumber: Int, instruction: String, metres: Int?, depart: Boolean = false, road: String? = null, after: NextStep? = null): String? {
        val said = instruction.trim().takeIf { it.isNotEmpty() } ?: return null
        val near = metres == null || metres <= soonMetres
        if (stepNumber != step) {
            step = stepNumber
            val then = after?.takeIf { it.instruction.isNotBlank() }
            val line: String; val key: String
            if (depart && (road?.isNotBlank() == true || then != null)) {
                close = true
                val follow = road?.trim()?.takeIf { it.isNotEmpty() }?.let { "Follow $it" }
                line = when {
                    then?.metres != null -> {
                        announced = then.stepNumber
                        val turn = lower(then.instruction.trim())
                        if (follow != null) "$follow for ${spokenDistance(then.metres)}, then $turn" else "In ${spokenDistance(then.metres)}, $turn"
                    }
                    follow != null -> follow
                    else -> said
                }
                key = "start|${road?.trim()}|${then?.instruction?.trim()}"
            } else if (stepNumber == announced) {
                // The start line already said this turn with its distance: only the "close" call is left.
                announced = null; close = near
                return if (near) said.also { lastKey = it } else null
            } else {
                close = near
                line = if (near) said else "In ${spokenDistance(metres!!)}, ${lower(said)}"
                // The whole line: the same turn now close is news even if it was said from afar (Codex P2).
                key = line
            }
            // After a reroute, a route that goes on the same way is not news.
            val repeat = rerouted && key == lastKey
            rerouted = false; lastKey = key
            return if (repeat) null else line
        }
        if (!close && near) { close = true; lastKey = said; return said }
        return null
    }

    /**
     * The route changed: its steps are new (step numbers may repeat), but what was just said is remembered. [lastUnheard]: the last line
     * was dropped before it played, so the new route says it again (Codex re-check: a line never heard must not count as said).
     */
    fun reroute(lastUnheard: Boolean = false) { step = null; announced = null; close = false; rerouted = true; if (lastUnheard) lastKey = null }

    private fun lower(s: String) = s.replaceFirstChar { it.lowercase(Locale.ROOT) }

    companion object {
        /** How close a turn is before it is said again, by way of travel: a bike needs more warning than feet. */
        fun forMode(mode: String) = TurnNarrator(when (mode) { "bicycling" -> 60; "driving" -> 150; else -> 25 })
    }
}

/** "240 metres", "1.3 kilometres": rounded the way people say it. */
fun spokenDistance(metres: Int): String {
    if (metres < 995) return "${maxOf(10, (metres / 10.0).roundToInt() * 10)} metres"
    val km = (metres / 100.0).roundToInt() / 10.0
    return if (km % 1.0 == 0.0) "${km.toInt()} kilometre${if (km.toInt() == 1) "" else "s"}" else "$km kilometres"
}
