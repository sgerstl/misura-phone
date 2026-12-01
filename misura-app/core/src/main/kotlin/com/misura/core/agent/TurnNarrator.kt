package com.misura.core.agent

import java.util.Locale
import kotlin.math.roundToInt

/**
 * What Misura says for one update of a running navigation (the SDK's step feed, about once a second): each turn once when it becomes
 * the next one, with its distance, and once more when it is [soonMetres] away. Pure, so the timing rules are tested here, not on a walk.
 */
class TurnNarrator(private val soonMetres: Int) {
    private var step: Int? = null
    private var close = false

    fun next(stepNumber: Int, instruction: String, metres: Int?): String? {
        val said = instruction.trim().takeIf { it.isNotEmpty() } ?: return null
        val near = metres == null || metres <= soonMetres
        if (stepNumber != step) {
            step = stepNumber; close = near
            return if (near) said else "In ${spokenDistance(metres!!)}, ${said.replaceFirstChar { it.lowercase(Locale.ROOT) }}"
        }
        if (!close && near) { close = true; return said }
        return null
    }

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
