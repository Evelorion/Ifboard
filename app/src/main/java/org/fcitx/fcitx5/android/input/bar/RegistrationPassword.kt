// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.bar

import android.text.InputType
import java.security.SecureRandom

/** One confirmation fill in the same app, never a persisted password history. */
internal class RegistrationPassword {
    companion object {
        const val TIMEOUT_MS = 60_000L
        private const val LENGTH = 20
        private val groups = listOf("abcdefghijkmnopqrstuvwxyz", "ABCDEFGHJKLMNPQRSTUVWXYZ", "23456789", "!@#%_-+")
        private val alphabet = groups.joinToString("")
        private val random = SecureRandom()

        fun accepts(type: Int): Boolean {
            if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
            return when (type and InputType.TYPE_MASK_VARIATION) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> true
                else -> false
            }
        }

        private fun generate(): CharArray {
            val chars = CharArray(LENGTH) { i ->
                val pool = groups.getOrElse(i) { alphabet }
                pool[random.nextInt(pool.length)]
            }
            for (i in chars.lastIndex downTo 1) {
                val j = random.nextInt(i + 1)
                val tmp = chars[i]
                chars[i] = chars[j]
                chars[j] = tmp
            }
            return chars
        }
    }

    private var password: CharArray? = null
    private var owner: String? = null
    private var ownerUid = -1
    private var expiresAt = 0L

    fun clear() {
        password?.fill('\u0000')
        password = null
        owner = null
        ownerUid = -1
        expiresAt = 0L
    }

    fun available(pkg: String, uid: Int, now: Long): Boolean {
        if (pkg != owner || uid != ownerUid || now >= expiresAt) clear()
        return password != null
    }

    fun fill(pkg: String, uid: Int, now: Long, repeat: Boolean, commit: (CharArray) -> Boolean): Boolean {
        if (repeat) {
            if (!available(pkg, uid, now)) return false
        } else {
            clear()
            password = generate()
            owner = pkg
            ownerUid = uid
            expiresAt = now + TIMEOUT_MS
        }
        var success = false
        try {
            success = commit(password ?: return false)
            return success
        } finally {
            if (!success || repeat) clear()
        }
    }
}