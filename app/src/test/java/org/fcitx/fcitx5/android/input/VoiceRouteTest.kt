// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input

import org.fcitx.fcitx5.android.input.voice.VoiceRoute
import org.junit.Assert.*
import org.junit.Test

class VoiceRouteTest {
    @Test fun inlineProRequiresExactSelectionAndOptInSetting() {
        val id = "com.brycewg.asrkb.pro/com.brycewg.asrkb.ime.AsrKeyboardService"
        assertTrue(VoiceRoute.inlinePro(id, true))
        assertFalse(VoiceRoute.inlinePro(id, false))
        assertFalse(VoiceRoute.inlinePro("", true))
        assertFalse(VoiceRoute.inlinePro("other/$id", true))
        assertFalse(VoiceRoute.inlinePro("google", true))
    }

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
