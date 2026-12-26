// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.bar

internal object AutofillKeyPolicy {
    fun separateKeyboardKey(pin: Boolean, monicaProvider: Boolean, keyboardEnabled: Boolean) =
        pin && !monicaProvider && keyboardEnabled

    fun visible(pinned: Boolean, suggestions: Boolean, expanded: Boolean) =
        pinned || (suggestions && !expanded)

    fun requestFill(pinned: Boolean, suggestions: Boolean) = pinned && !suggestions
}
