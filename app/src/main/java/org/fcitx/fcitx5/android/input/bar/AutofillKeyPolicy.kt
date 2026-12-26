// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.bar

internal object AutofillKeyPolicy {
    fun separateKeyboardKey(pin: Boolean, monicaProvider: Boolean, keyboardEnabled: Boolean) =
        pin && !monicaProvider && keyboardEnabled

    // A pinned Monica entry is a full provider-supplied chip unless the user swipes it away.
    fun expanded(pinned: Boolean, compact: Boolean, choice: Boolean?) = choice ?: (pinned || !compact)

    fun visible(pinned: Boolean, suggestions: Boolean, expanded: Boolean) =
        pinned || (suggestions && !expanded)

    fun requestFill(pinned: Boolean, suggestions: Boolean) = pinned && !suggestions
}
