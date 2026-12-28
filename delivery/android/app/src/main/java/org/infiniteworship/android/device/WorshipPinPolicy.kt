package org.infiniteworship.android.device

/** Pure validation and compare rules for the Kiosk Mode exit PIN and admin recovery code. */
object WorshipPinPolicy {
    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 6

    fun isValidPin(pin: String): Boolean =
        pin.length in MIN_LENGTH..MAX_LENGTH && pin.all { it in '0'..'9' }

    /**
     * Validates a new PIN + confirmation pair. Returns null when valid, otherwise
     * a resource-independent code: "length", "digits", or "mismatch".
     */
    fun validateNewPin(pin: String, confirm: String): String? {
        if (pin.length !in MIN_LENGTH..MAX_LENGTH) return "length"
        if (pin.any { it !in '0'..'9' }) return "digits"
        if (pin != confirm) return "mismatch"
        return null
    }

    /** Exact match; a blank expected code never matches anything. */
    fun validateAdminCode(input: String, expected: String): Boolean {
        if (expected.isBlank()) return false
        return input == expected
    }

    /** Returns false on different lengths; otherwise ORs all XOR bytes without early exit. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }
}
