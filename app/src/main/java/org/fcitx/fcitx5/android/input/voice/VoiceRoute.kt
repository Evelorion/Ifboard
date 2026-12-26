// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.voice

internal object VoiceRoute {
    const val PRO_PACKAGE = "com.brycewg.asrkb.pro"
    const val PRO_SERVICE = "com.brycewg.asrkb.api.FxliangFcitxVoiceInputProviderService"
    const val PREF_INLINE_PRO = "ifb_voice_inline_asr_pro"

    fun inlinePro(preferred: String, enabled: Boolean) =
        enabled && preferred == "$PRO_PACKAGE/com.brycewg.asrkb.ime.AsrKeyboardService"

    fun useBuiltin(preferred: String, available: () -> Boolean) =
        preferred.isEmpty() && available()

    // Only automatic mode may choose an arbitrary available voice keyboard.
    fun <T> choose(preferred: String, methods: List<T>, id: (T) -> String): T? =
        if (preferred.isEmpty()) methods.firstOrNull() else methods.firstOrNull { id(it) == preferred }
}
