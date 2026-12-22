package com.iolmoapp.redeye

import kotlin.math.abs

internal enum class VolumeKeyAction {
    NONE,
    BLANK_DISPLAY,
    WAKE_DISPLAY
}

/**
 * Pure state machine parsing raw `getevent` lines for hardware Volume keys:
 * - Simultaneous Vol Up + Vol Down press (within 400ms) -> BLANK_DISPLAY
 * - Any single Volume key press while display is blanked -> WAKE_DISPLAY
 */
internal class VolumeChordDetector(
    private val chordWindowMs: Long = DEFAULT_CHORD_WINDOW_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS
) {
    private var volUpDown = false
    private var volDownDown = false
    private var volUpDownAtMs = 0L
    private var volDownDownAtMs = 0L
    private var chordConsumed = false
    private var lastActionAtMs = Long.MIN_VALUE / 4

    fun onGetEventLine(line: String, nowMs: Long, isDisplayBlanked: Boolean): VolumeKeyAction {
        val parsed = parseKeyEvent(line) ?: return VolumeKeyAction.NONE
        return onKeyEvent(parsed.code, parsed.isDown, nowMs, isDisplayBlanked)
    }

    fun onKeyEvent(code: String, isDown: Boolean, nowMs: Long, isDisplayBlanked: Boolean): VolumeKeyAction {
        if (code != CODE_VOLUME_UP && code != CODE_VOLUME_DOWN) return VolumeKeyAction.NONE

        if (code == CODE_VOLUME_UP) {
            volUpDown = isDown
            if (isDown) volUpDownAtMs = nowMs
        } else {
            volDownDown = isDown
            if (isDown) volDownDownAtMs = nowMs
        }

        if (!isDown) {
            if (!volUpDown && !volDownDown) {
                chordConsumed = false
            }
            return VolumeKeyAction.NONE
        }

        val elapsedSinceLastAction = nowMs - lastActionAtMs
        if (isDisplayBlanked) {
            if (elapsedSinceLastAction >= cooldownMs) {
                lastActionAtMs = nowMs
                chordConsumed = true
                return VolumeKeyAction.WAKE_DISPLAY
            }
            return VolumeKeyAction.NONE
        }

        if (volUpDown && volDownDown && !chordConsumed) {
            val delta = abs(volUpDownAtMs - volDownDownAtMs)
            if (delta <= chordWindowMs && elapsedSinceLastAction >= cooldownMs) {
                chordConsumed = true
                lastActionAtMs = nowMs
                return VolumeKeyAction.BLANK_DISPLAY
            }
        }
        return VolumeKeyAction.NONE
    }

    fun reset() {
        volUpDown = false
        volDownDown = false
        chordConsumed = false
    }

    internal data class ParsedKeyEvent(val code: String, val isDown: Boolean)

    companion object {
        const val TYPE_EV_KEY = "0001"
        const val CODE_VOLUME_DOWN = "0072"
        const val CODE_VOLUME_UP = "0073"
        const val VALUE_UP = "00000000"
        const val VALUE_DOWN = "00000001"

        const val DEFAULT_CHORD_WINDOW_MS = 400L
        const val DEFAULT_COOLDOWN_MS = 600L

        fun parseKeyEvent(line: String): ParsedKeyEvent? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(WHITESPACE_REGEX)
            if (parts.size < 4) return null

            val type = parts[1].lowercase()
            val code = parts[2].lowercase()
            val value = parts[3].lowercase()

            if (type != TYPE_EV_KEY && type != "ev_key") return null

            val normalizedCode = when (code) {
                CODE_VOLUME_UP, "key_volumeup" -> CODE_VOLUME_UP
                CODE_VOLUME_DOWN, "key_volumedown" -> CODE_VOLUME_DOWN
                else -> return null
            }

            val isDown = when (value) {
                VALUE_DOWN, "down" -> true
                VALUE_UP, "up" -> false
                else -> return null // Ignore key repeats (00000002)
            }
            return ParsedKeyEvent(normalizedCode, isDown)
        }

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
