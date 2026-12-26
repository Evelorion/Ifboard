// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.bar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutofillKeyPolicyTest {
    @Test fun keyboardOnlyModeKeepsOtherProviderAndAvoidsDuplicateKeys() {
        assertTrue(AutofillKeyPolicy.separateKeyboardKey(true, false, true))
        assertFalse(AutofillKeyPolicy.separateKeyboardKey(true, true, true))
        assertFalse(AutofillKeyPolicy.separateKeyboardKey(false, false, true))
        assertFalse(AutofillKeyPolicy.separateKeyboardKey(true, false, false))
    }

    @Test fun monicaShowsFullSuggestionsEvenInCompactModeAndHonorsDismissal() {
        assertTrue(AutofillKeyPolicy.expanded(true, true, null))
        assertFalse(AutofillKeyPolicy.expanded(true, false, false))
        assertFalse(AutofillKeyPolicy.expanded(false, true, null))
        assertTrue(AutofillKeyPolicy.expanded(false, true, true))
    }

    @Test fun passwordRowStillOffersFillAfterEmptyResponse() {
        assertTrue(AutofillKeyPolicy.visible(true, false, false))
        assertTrue(AutofillKeyPolicy.requestFill(true, false))
    }

    @Test fun expandedOrDismissedSuggestionsKeepShortcutWithoutRequestingAgain() {
        assertTrue(AutofillKeyPolicy.visible(true, true, true))
        assertTrue(AutofillKeyPolicy.visible(true, true, false))
        assertFalse(AutofillKeyPolicy.requestFill(true, true))
    }

    @Test fun otherProvidersAndDisabledPinRetainOriginalBehaviour() {
        assertFalse(AutofillKeyPolicy.visible(false, false, false))
        assertFalse(AutofillKeyPolicy.visible(false, true, true))
        assertTrue(AutofillKeyPolicy.visible(false, true, false))
        assertFalse(AutofillKeyPolicy.requestFill(false, false))
    }
}
