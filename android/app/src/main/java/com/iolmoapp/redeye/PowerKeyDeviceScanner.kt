package com.iolmoapp.redeye

internal data class InputDeviceInfo(
    val path: String,
    val name: String,
    val keyCodes: Set<String>,
    val hasAbsEvents: Boolean,
    val hasDirectOrPointerProp: Boolean
)

internal data class RawInputEvent(
    val type: Int,
    val code: Int,
    val value: Int
)

/**
 * Parses `getevent -p` output to strictly identify dedicated hardware Power-key evdev nodes
 * while refusing touchscreens, fingerprint sensors, headsets, and keyboards.
 */
internal object PowerKeyDeviceScanner {
    const val EV_KEY = 1
    const val KEY_VOLUMEDOWN = 114
    const val KEY_VOLUMEUP = 115
    const val KEY_POWER = 116
    const val KEY_POWER_HEX = "0074"

    // Linux input-event-codes.h: BTN_MISC (0x100) .. BTN_TOOL_QUADTAP (0x15f) cover mouse/gamepad/touchscreen buttons.
    private const val BTN_RANGE_START = 0x100
    private const val BTN_RANGE_END = 0x15f

    private const val MAX_ALLOWED_KEYS = 8
    private const val MAX_AUX_ALLOWED_KEYS = 24
    private val DEVICE_HEADER_REGEX = Regex("^add device \\d+:\\s+(/dev/input/event\\d+)\\s*$")
    private val NAME_REGEX = Regex("^name:\\s+\"(.*)\"\\s*$")
    private val HEX_CODE_REGEX = Regex("\\b[0-9a-f]{4}\\b")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val EXCLUDED_NAME_TOKENS = listOf(
        "touch",
        "fts",
        "goodix",
        "silead",
        "fingerprint",
        "fpc",
        "headset",
        "jack",
        "h2w",
        "mouse",
        "keyboard",
        "uinput",
        "virtual",
        "redeye",
        "stylus",
        "pen"
    )

    private val PREFERRED_POWER_NAME_TOKENS = listOf(
        "pwrkey",
        "pon",
        "power"
    )

    fun parseGetEventCapabilities(output: String): List<InputDeviceInfo> {
        val devices = mutableListOf<InputDeviceInfo>()
        var currentPath: String? = null
        var currentName = ""
        var currentKeys = mutableSetOf<String>()
        var currentHasAbs = false
        var currentHasDirectOrPointer = false
        var section = Section.NONE

        fun flush() {
            val path = currentPath ?: return
            devices.add(
                InputDeviceInfo(
                    path = path,
                    name = currentName,
                    keyCodes = currentKeys.toSet(),
                    hasAbsEvents = currentHasAbs,
                    hasDirectOrPointerProp = currentHasDirectOrPointer
                )
            )
            currentPath = null
            currentName = ""
            currentKeys = mutableSetOf()
            currentHasAbs = false
            currentHasDirectOrPointer = false
            section = Section.NONE
        }

        for (rawLine in output.lineSequence()) {
            val trimmed = rawLine.trim()
            val headerMatch = DEVICE_HEADER_REGEX.matchEntire(trimmed)
            if (headerMatch != null) {
                flush()
                currentPath = headerMatch.groupValues[1]
                continue
            }
            if (currentPath == null) continue

            val nameMatch = NAME_REGEX.matchEntire(trimmed)
            if (nameMatch != null) {
                currentName = nameMatch.groupValues[1]
                continue
            }

            when {
                trimmed.startsWith("events:") -> {
                    section = Section.EVENTS
                }
                trimmed.startsWith("input props:") -> {
                    section = Section.PROPS
                }
                trimmed.startsWith("KEY (0001):") -> {
                    section = Section.KEY_CODES
                    collectHexCodes(trimmed.substringAfter(':'), currentKeys)
                }
                trimmed.startsWith("ABS (0003):") -> {
                    section = Section.ABS
                    currentHasAbs = true
                }
                trimmed.contains("(00") && trimmed.contains("):") -> {
                    // Other event block (SYN, REL, SW, MSC, LED, etc.)
                    section = Section.EVENTS
                }
                section == Section.KEY_CODES -> {
                    collectHexCodes(trimmed, currentKeys)
                }
                section == Section.PROPS -> {
                    if (trimmed.contains("INPUT_PROP_DIRECT", ignoreCase = true) ||
                        trimmed.contains("INPUT_PROP_POINTER", ignoreCase = true)
                    ) {
                        currentHasDirectOrPointer = true
                    }
                }
            }
        }
        flush()
        return devices
    }

    fun selectSafePowerKeyDevices(devices: List<InputDeviceInfo>): List<InputDeviceInfo> {
        val candidates = devices.filter { isSafePowerKeyCandidate(it) }
        if (candidates.isEmpty()) return emptyList()

        // Prefer dedicated Power-key-only or PMIC/PON nodes over shared gpio-keys.
        val dedicated = candidates.filter { dev ->
            val lower = dev.name.lowercase()
            dev.keyCodes == setOf(KEY_POWER_HEX) ||
                PREFERRED_POWER_NAME_TOKENS.any { lower.contains(it) }
        }
        return if (dedicated.isNotEmpty()) dedicated else candidates
    }

    fun isSafePowerKeyCandidate(dev: InputDeviceInfo): Boolean {
        if (!isSafeHardwareKeyDevice(dev, MAX_ALLOWED_KEYS)) return false
        return KEY_POWER_HEX in dev.keyCodes
    }

    /**
     * Selects non-grabbed physical button devices (e.g. `pmic_resin` VolDown, `gpio-keys` VolUp,
     * side/camera keys) for read-only passive observation so multi-button combos with Power
     * (like Power + VolDown screenshot) never trigger Screen-Off Awake.
     */
    fun selectAuxiliaryKeyDevices(
        devices: List<InputDeviceInfo>,
        excludedPaths: Set<String>
    ): List<InputDeviceInfo> {
        return devices.filter { dev ->
            dev.path !in excludedPaths &&
                isSafeHardwareKeyDevice(dev, MAX_AUX_ALLOWED_KEYS) &&
                dev.keyCodes.any { hex ->
                    val code = hex.toIntOrNull(16)
                    code != null && isOtherPhysicalButton(code)
                }
        }
    }

    fun isOtherPhysicalButton(code: Int): Boolean {
        if (code <= 0 || code == KEY_POWER) return false
        if (code in BTN_RANGE_START..BTN_RANGE_END) return false
        return true
    }

    /**
     * Parses a raw `getevent` EV_KEY line (numeric hex or symbolic `-l` format) into a
     * `(linuxKeyCode, isDown)` pair, ignoring key repeats (`2`) and non-EV_KEY events.
     */
    fun parseGetEventKeyLine(line: String): Pair<Int, Boolean>? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(WHITESPACE_REGEX)
        if (parts.size < 4) return null

        val type = parts[1].lowercase()
        if (type != "0001" && type != "ev_key") return null

        val value = parts[3].lowercase()
        val isDown = when (value) {
            "00000001", "down" -> true
            "00000000", "up" -> false
            else -> return null
        }

        val rawCode = parts[2].lowercase()
        val code = when (rawCode) {
            "key_power" -> KEY_POWER
            "key_volumedown" -> KEY_VOLUMEDOWN
            "key_volumeup" -> KEY_VOLUMEUP
            else -> rawCode.toIntOrNull(16) ?: return null
        }
        return code to isDown
    }

    private fun isSafeHardwareKeyDevice(dev: InputDeviceInfo, maxKeys: Int): Boolean {
        if (!dev.path.startsWith("/dev/input/event")) return false
        if (dev.keyCodes.isEmpty()) return false
        if (dev.hasAbsEvents) return false
        if (dev.hasDirectOrPointerProp) return false
        if (dev.keyCodes.size > maxKeys) return false

        val lower = dev.name.lowercase()
        if (EXCLUDED_NAME_TOKENS.any { lower.contains(it) }) return false
        return true
    }

    fun parseRawInputEvent(buf: ByteArray, offset: Int, is64Bit: Boolean): RawInputEvent {
        val typeOff = offset + if (is64Bit) 16 else 8
        val type = (buf[typeOff].toInt() and 0xFF) or
            ((buf[typeOff + 1].toInt() and 0xFF) shl 8)
        val code = (buf[typeOff + 2].toInt() and 0xFF) or
            ((buf[typeOff + 3].toInt() and 0xFF) shl 8)
        val value = (buf[typeOff + 4].toInt() and 0xFF) or
            ((buf[typeOff + 5].toInt() and 0xFF) shl 8) or
            ((buf[typeOff + 6].toInt() and 0xFF) shl 16) or
            ((buf[typeOff + 7].toInt() and 0xFF) shl 24)
        return RawInputEvent(type, code, value)
    }

    private fun collectHexCodes(text: String, dest: MutableSet<String>) {
        // Strip trailing key-value metadata if any; KEY blocks list 4-digit hex codes (with optional '*')
        for (match in HEX_CODE_REGEX.findAll(text.lowercase())) {
            dest.add(match.value)
        }
    }

    private enum class Section {
        NONE,
        EVENTS,
        KEY_CODES,
        ABS,
        PROPS
    }
}
