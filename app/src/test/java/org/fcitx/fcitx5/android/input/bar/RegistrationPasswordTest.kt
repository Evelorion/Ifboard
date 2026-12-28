// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.bar

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationPasswordTest {
    private val pending = RegistrationPassword()

    @Test fun onlyMaskedTextPasswords() {
        val text = InputType.TYPE_CLASS_TEXT
        assertTrue(RegistrationPassword.accepts(text or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(RegistrationPassword.accepts(text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS))
        assertFalse(RegistrationPassword.accepts(text))
        assertFalse(RegistrationPassword.accepts(text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertFalse(RegistrationPassword.accepts(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertFalse(RegistrationPassword.accepts(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
    }

    @Test fun requiredGroupsAndLength() {
        repeat(100) {
            assertTrue(pending.fill("signup", 1, 0, false) { chars ->
                assertEquals(20, chars.size)
                assertTrue(chars.any { it in 'a'..'z' })
                assertTrue(chars.any { it in 'A'..'Z' })
                assertTrue(chars.any { it in '0'..'9' })
                assertTrue(chars.any { it in "!@#%_-+" })
                true
            })
        }
        pending.clear()
    }

    private fun generate(): CharArray {
        lateinit var buffer: CharArray
        assertTrue(pending.fill("signup", 1, 0, false) { buffer = it; true })
        return buffer
    }

    @Test fun confirmationIsSingleUseAndWiped() {
        val buffer = generate()
        val expected = buffer.copyOf()
        assertTrue(pending.fill("signup", 1, 59_999, true) { it.contentEquals(expected) })
        assertTrue(buffer.all { it == '\u0000' })
        assertFalse(pending.fill("signup", 1, 59_999, true) { error("already consumed") })
    }

    @Test fun timeoutOrOwnerChangeDiscardsPassword() {
        fun reject(pkg: String, uid: Int, time: Long) {
            val buffer = generate()
            assertFalse(pending.fill(pkg, uid, time, true) { error("wrong owner or expired") })
            assertTrue(buffer.all { it == '\u0000' })
            assertFalse(pending.available("signup", 1, 1))
        }
        reject("signup", 1, 60_000)
        reject("other", 1, 1)
        reject("signup", 2, 1)
    }

    @Test fun replacementCancellationAndFailedCommitWipeMemory() {
        val old = generate()
        val current = generate()
        assertTrue(old.all { it == '\u0000' })
        pending.clear()
        assertTrue(current.all { it == '\u0000' })
        assertFalse(pending.fill("signup", 1, 0, false) { false })
        assertFalse(pending.available("signup", 1, 1))
    }
}