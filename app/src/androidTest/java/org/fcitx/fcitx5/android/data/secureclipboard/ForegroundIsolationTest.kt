package org.fcitx.fcitx5.android.data.secureclipboard

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

class ForegroundIsolationTest {
    private val support = SecureClipboardTestSupport
    private val context = support.targetContext()
    private val instrumentation = support.instrumentation()

    private fun observe(id: String, sandbox: Boolean): String {
        val ui = instrumentation.uiAutomation
        val pkg = "local.ifboard.check"
        context.startActivity(Intent().setClassName(pkg, "$pkg.MainActivity")
            .putExtra("sandbox", sandbox).putExtra("id", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        try {
            var result = ""
            assertTrue("Observer not in foreground", support.awaitUntil(10000) {
                val root = ui.rootInActiveWindow ?: return@awaitUntil false
                if (root.packageName?.toString() != pkg) return@awaitUntil false
                result = listOf("BLOCKED", "READABLE", "MATCH", "OTHER", "EMPTY", "DENIED", "INVALID_TEST").firstOrNull {
                    root.findAccessibilityNodeInfosByText(it).any { node -> node.text?.toString() == it }
                }.orEmpty()
                result.isNotEmpty()
            })
            return result
        } finally {
            ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            SystemClock.sleep(500)
        }
    }

    @Test fun syntheticClipboardOnly() {
        assumeTrue(Build.MODEL.contains("sdk") || Build.FINGERPRINT.contains("emulator"))
        assumeTrue(InstrumentationRegistry.getArguments().getString("enableSecureMode") == "true")
        assertTrue(support.isDefaultIme(context))
        val prefs = AppPrefs.getInstance().security
        fun id() = UUID.randomUUID().toString().replace("-", "")
        fun checkResult(mode: String, expected: String, token: String) {
            val result = observe(token, mode == "sandbox")
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("check", "$mode=$result") })
            assertEquals(mode, expected, result)
        }
        try {
            SecureMode.requireChannelBEnabled()
            val repo = support.repository()
            fun copyAndConfirm(token: String) {
                val marker = "IFBOARD_TEST_$token"
                support.putSystemClipboard(marker)
                assertTrue("Encrypted save missing", support.awaitUntil(15000, 200) {
                    runBlocking { repo.search(marker).any { it.text == marker } }
                })
                SystemClock.sleep(1000)
            }
            prefs.secureClipboardCompatMode.setValue(true)
            val control = id()
            copyAndConfirm(control)
            checkResult("compatibility", "MATCH", control)
            prefs.secureClipboardCompatMode.setValue(false)
            val protected = id()
            copyAndConfirm(protected)
            checkResult("after_clear", "EMPTY", protected)
            val privateId = id()
            val marker = "IFBOARD_TEST_$privateId"
            runBlocking {
                val saved = ClipboardManager.saveSecureCapture(CaptureRequest(text = marker, source = CaptureSource.ProcessText))
                assertTrue(saved is SaveResult.Success)
                assertTrue(repo.read((saved as SaveResult.Success).id)?.text == marker)
                repo.pin(saved.id, true)
                assertTrue(ClipboardManager.pinnedForSync().none { it.text == marker })
                assertTrue(ClipboardManager.recentTexts(0L, 100).isEmpty())
            }
            checkResult("private_capture", "EMPTY", privateId)
            support.assertNoPlaintextInAppStorage(marker)
            support.assertNoPlaintextInLogcat(marker)
            val db = context.getDatabasePath("secure_clbdb")
            assertTrue(db.absolutePath == "/data/user/0/io.github.wlaina.ifboard.debug/databases/secure_clbdb")
            assertTrue(db.isFile && db.canRead())
            checkResult("sandbox", "BLOCKED", id())
        } finally {
            SecureMode.restore()
        }
    }
}
