// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProVoiceSessionTest {
    @Test fun releaseIncludesFinalShortFrameWithoutStaleBytes() {
        val frames = mutableListOf<Pair<Int, Long>>()
        var done = false
        val sent = forwardProAudio({ false }, { done }, { block ->
            done = frames.isNotEmpty()
            if (done) 320 else block.size
        }) { frame, pts -> frames.add(frame.size to pts) }
        assertEquals(1600L, sent)
        assertEquals(listOf(1280 to 0L, 320 to 40L), frames)
    }

    @Test fun cancellationDuringReadDropsPendingAudio() {
        var cancelled = false
        val sent = forwardProAudio({ cancelled }, { false }, { data ->
            cancelled = true
            data.size
        }) { _, _ -> error("cancelled frame sent") }
        assertEquals(0L, sent)
    }

    @Test fun failedTransferClearsBuffers() {
        lateinit var input: ByteArray
        lateinit var output: ByteArray
        val attempt = runCatching {
            forwardProAudio({ false }, { false }, {
                input = it
                it.fill(1)
                320
            }) { data, _ ->
                output = data
                error("simulated disconnect")
            }
        }
        assertTrue(attempt.isFailure)
        assertTrue(input.all { it == 0.toByte() } && output.all { it == 0.toByte() })
    }
}
