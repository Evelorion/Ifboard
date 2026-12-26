// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input

import org.fcitx.fcitx5.android.input.voice.VoiceRoute
import org.junit.Assert.*
import org.junit.Test

class VoiceRouteTest {
    private val installed = listOf("google", "asr")
    @Test fun explicitSelectionBypassesBuiltinAndCanChange() {
        assertFalse(VoiceRoute.useBuiltin("asr") { error("must not probe builtin") })
        for (id in listOf("asr", "google", "asr"))
            assertEquals(id, VoiceRoute.choose(id, installed) { it })
    }
    @Test fun missingSelectionDoesNotSwitchToAnotherProvider() {
        assertNull(VoiceRoute.choose("removed", installed) { it })
        assertNull(VoiceRoute.choose("asr", emptyList<String>()) { it })
    }
    @Test fun autoKeepsBuiltinThenExternalFallback() {
        assertTrue(VoiceRoute.useBuiltin("") { true })
        assertFalse(VoiceRoute.useBuiltin("") { false })
        assertEquals("google", VoiceRoute.choose("", installed) { it })
    }
}
