// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.bar

import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.utils.toast

/** Manual fallback alongside the provider's inline suggestions. All calls run on the IME thread. */
internal class PasswordCreation(private val service: FcitxInputMethodService) {
    companion object {
        fun eligible(info: EditorInfo?) = info != null && !info.packageName.isNullOrBlank() &&
            info.packageName != AutofillApp.MONICA && RegistrationPassword.accepts(info.inputType)
    }

    private val pending = RegistrationPassword()
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { pending.clear() }
    private var editorGeneration = 0L

    fun clear() {
        editorGeneration++
        handler.removeCallbacks(expire)
        pending.clear()
    }

    fun onEditor(info: EditorInfo) {
        editorGeneration++
        val uid = service.currentInputBinding?.uid
        if (uid == null || !eligible(info) || !pending.available(info.packageName, uid, SystemClock.elapsedRealtime())) {
            clear()
        }
    }

    fun show() {
        val info = service.currentInputEditorInfo ?: return
        val connection = service.currentInputConnection ?: return
        val uid = service.currentInputBinding?.uid ?: return service.toast(R.string.password_fill_failed)
        val generation = editorGeneration
        val pkg = info.packageName
        if (!eligible(info)) return

        fun validTarget() = generation == editorGeneration && service.isInputViewShown &&
            service.currentInputBinding?.uid == uid && service.currentInputEditorInfo === info &&
            service.currentInputConnection === connection && info.packageName == pkg && eligible(info) &&
            AppPrefs.getInstance().keyboard.pinMonica.getValue() && AutofillApp.isMonicaProvider(service)

        // A cursor at (0, 0) rules out an active selection. Probe at most one character,
        // never request the whole field or pass it through the prediction engine.
        fun empty() = service.cursorAtStart() && connection.getTextBeforeCursor(1, 0)?.isEmpty() == true &&
            connection.getTextAfterCursor(1, 0)?.isEmpty() == true

        if (!validTarget()) return service.toast(R.string.password_fill_failed)
        if (!empty()) return service.toast(R.string.password_empty_required)
        val canRepeat = pending.available(pkg, uid, SystemClock.elapsedRealtime())

        fun fill(repeat: Boolean) {
            if (!validTarget()) return service.toast(R.string.password_fill_failed)
            if (!empty()) return service.toast(R.string.password_empty_required)
            handler.removeCallbacks(expire)
            val success = pending.fill(pkg, uid, SystemClock.elapsedRealtime(), repeat) { chars ->
                connection.commitText(String(chars), 1)
            }
            if (!success) service.toast(R.string.password_fill_failed)
            else if (!repeat) handler.postDelayed(expire, RegistrationPassword.TIMEOUT_MS)
        }

        val dialog = AlertDialog.Builder(service)
            .setTitle(R.string.password_generate_title)
            .setMessage(if (canRepeat) R.string.password_repeat_message else R.string.password_generate_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (canRepeat) R.string.password_repeat else R.string.password_generate_fill) { _, _ ->
                fill(canRepeat)
            }
            .apply {
                if (canRepeat) setNeutralButton(R.string.password_generate_new) { _, _ -> fill(false) }
            }
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        service.showDialog(dialog)
    }
}