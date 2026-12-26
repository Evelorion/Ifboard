// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.voice

internal object VoiceRoute {
    fun useBuiltin(preferred: String, available: () -> Boolean) =
        preferred.isEmpty() && available()

    // Only automatic mode may choose an arbitrary available voice keyboard.
    fun <T> choose(preferred: String, methods: List<T>, id: (T) -> String): T? =
        if (preferred.isEmpty()) methods.firstOrNull() else methods.firstOrNull { id(it) == preferred }
}
