/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.view.WindowManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.securecapture.SecureUnlockGate
import org.fcitx.fcitx5.android.utils.toast
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.databinding.ActivityClipboardEditBinding
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.fcitx.fcitx5.android.utils.inputMethodManager
import org.fcitx.fcitx5.android.utils.str

class ClipboardEditActivity : Activity() {

    private val scope: CoroutineScope = MainScope()

    private lateinit var editText: EditText

    private var entryId: Int = -1
    private var entrySensitive: Boolean = false
    private var authenticating = false
    private val secure by lazy { ClipboardManager.isSecureMode }
    private var finishing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        org.fcitx.fcitx5.android.utils.UiLanguage.legacyApply(resources)
        super.onCreate(savedInstanceState)
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.attributes.gravity = Gravity.TOP
        val binding = ActivityClipboardEditBinding.inflate(layoutInflater).apply {
            editText = clipboardEditText
            clipboardEditCancel.setOnClickListener { finish() }
            clipboardEditOk.setOnClickListener { finishEditing() }
            if (secure) {
                clipboardEditCopy.isEnabled = false
                editText.isSaveEnabled = false
            }
            clipboardEditCopy.setOnClickListener { finishEditing(copy = true) }
        }
        setContentView(binding.root)
        inputMethodManager.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        processIntent(intent)
    }

    private fun finishEditing(copy: Boolean = false) {
        if (finishing || authenticating || entryId < 0 || secure != ClipboardManager.isSecureMode) return
        finishing = true
        val str = editText.str
        scope.launch {
            ClipboardManager.updateText(entryId, str)
            if (copy && !secure && !ClipboardManager.isSecureMode) {
                val clip = ClipData.newPlainText("", str).apply {
                    if (entrySensitive) {
                        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ClipDescription.EXTRA_IS_SENSITIVE
                        } else {
                            "android.content.extra.IS_SENSITIVE"
                        }
                        description.extras = (description.extras ?: PersistableBundle()).apply {
                            putBoolean(key, true)
                        }
                    }
                }
                clipboardManager.setPrimaryClip(clip)
            }
            if (!isFinishing && !isDestroyed) finish()
        }
    }

    private fun setEntry(entry: ClipboardEntry) {
        entryId = entry.id
        entrySensitive = entry.sensitive
        editText.setText(entry.text)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        processIntent(intent)
    }

    private fun processIntent(intent: Intent) {
        if (authenticating) return
        scope.launch {
            val id = intent.run {
                if (getBooleanExtra(LAST_ENTRY, false)) {
                    ClipboardManager.lastEntry?.id ?: -1
                } else {
                    getIntExtra(ENTRY_ID, -1)
                }
            }
            if (id < 0 || secure != ClipboardManager.isSecureMode) return@launch
            if (ClipboardManager.isSecureMode) {
                entryId = -1
                editText.text = null
                authenticating = true
                val auth = try {
                    SecureUnlockGate.requireAuthIfEnabled(this@ClipboardEditActivity)
                } finally {
                    authenticating = false
                }
                if (isFinishing || isDestroyed) return@launch
                when (auth) {
                    SecureUnlockGate.AuthCheckResult.Allowed -> Unit
                    SecureUnlockGate.AuthCheckResult.Unavailable -> {
                        toast(R.string.secure_paste_auth_unavailable)
                        finish()
                        return@launch
                    }

                    SecureUnlockGate.AuthCheckResult.Failed -> {
                        toast(R.string.auth_failed)
                        finish()
                        return@launch
                    }
                }
            }
            // get(id) only returns the masked display item in secure mode, so read exactly one
            // record with readEntry(id); the plaintext lives only as long as this activity.
            val entry = ClipboardManager.readEntry(id)
            if (entry == null) {
                finish()
                return@launch
            }
            setEntry(entry)
        }
    }

    override fun onStop() {
        super.onStop()
        if (!authenticating) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        const val ENTRY_ID = "id"
        const val LAST_ENTRY = "last_entry"
    }
}
