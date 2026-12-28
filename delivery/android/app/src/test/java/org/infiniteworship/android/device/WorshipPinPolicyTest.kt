package org.infiniteworship.android.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorshipPinPolicyTest {

    @Test
    fun isValidPinAcceptsFourToSixAsciiDigits() {
        assertTrue(WorshipPinPolicy.isValidPin("1234"))
        assertTrue(WorshipPinPolicy.isValidPin("12345"))
        assertTrue(WorshipPinPolicy.isValidPin("123456"))
        assertTrue(WorshipPinPolicy.isValidPin("000000"))
    }

    @Test
    fun isValidPinRejectsWrongLengthAndNonDigits() {
        assertFalse(WorshipPinPolicy.isValidPin(""))
        assertFalse(WorshipPinPolicy.isValidPin("123"))
        assertFalse(WorshipPinPolicy.isValidPin("1234567"))
        assertFalse(WorshipPinPolicy.isValidPin("12a4"))
        assertFalse(WorshipPinPolicy.isValidPin("12 4"))
        assertFalse(WorshipPinPolicy.isValidPin("١٢٣٤"))
    }

    @Test
    fun validateNewPinReturnsResourceIndependentCodes() {
        assertNull(WorshipPinPolicy.validateNewPin("1234", "1234"))
        assertEquals("length", WorshipPinPolicy.validateNewPin("123", "123"))
        assertEquals("length", WorshipPinPolicy.validateNewPin("1234567", "1234567"))
        assertEquals("digits", WorshipPinPolicy.validateNewPin("12a4", "12a4"))
        assertEquals("mismatch", WorshipPinPolicy.validateNewPin("1234", "1235"))
    }

    @Test
    fun validateAdminCodeRequiresExactNonBlankMatch() {
        assertTrue(WorshipPinPolicy.validateAdminCode("24681357", "24681357"))
        assertFalse(WorshipPinPolicy.validateAdminCode("24681357", "24681358"))
        assertFalse(WorshipPinPolicy.validateAdminCode("", ""))
        assertFalse(WorshipPinPolicy.validateAdminCode("24681357", "   "))
        assertFalse(WorshipPinPolicy.validateAdminCode("24681357", ""))
    }

    @Test
    fun constantTimeEqualsComparesContentAndLength() {
        assertTrue(WorshipPinPolicy.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertTrue(WorshipPinPolicy.constantTimeEquals(ByteArray(0), ByteArray(0)))
        assertFalse(WorshipPinPolicy.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
        assertFalse(WorshipPinPolicy.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2)))
        assertFalse(WorshipPinPolicy.constantTimeEquals(byteArrayOf(0), byteArrayOf(-128)))
    }
}
