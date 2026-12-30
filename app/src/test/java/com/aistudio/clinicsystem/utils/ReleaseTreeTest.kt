package com.aistudio.clinicsystem.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ReleaseTreeTest {
    private val tree = ReleaseTree()

    @Test
    fun `redactPhi masks Russian and Uzbek phone numbers`() {
        val ru = tree.redactPhi("Booking for +79991234567 confirmed")
        val uz = tree.redactPhi("Booking for +998901234567 confirmed")

        assertEquals("Booking for [PHONE] confirmed", ru)
        assertEquals("Booking for [PHONE] confirmed", uz)
    }

    @Test
    fun `redactPhi masks JWT bearer token and JSON PHI fields`() {
        val raw =
            "Authorization: Bearer abc123_def456 " +
                """{"patient_phone":"+998901234567","diagnosis":"acute"} """ +
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijk"

        val redacted = tree.redactPhi(raw)

        assertFalse(redacted.contains("+998901234567"))
        assertFalse(redacted.contains("acute"))
        assertFalse(redacted.contains("abc123_def456"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"))
    }
}
