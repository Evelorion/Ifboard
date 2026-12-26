package org.fcitx.fcitx5.android.data.secureclipboard

import org.fcitx.fcitx5.android.data.secureclipboard.export.SecureClipboardExportCrypto
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class WindowsBackupInteropTest {
    @Test fun readsWindowsExport() {
        val password = "Ifboard-测试-1234".toCharArray()
        val sample = "安全摘录 😀\nsecond line"
        // Produced by Windows SecureClipStore.Export using this synthetic sample.
        val bytes = Base64.getDecoder().decode("RkNTQy1FWFBPUlQBbWOJAuDxPunYAzL8gMoJO6cf+qcCBrkEhHol9nC4ZahXcGWl3VjrBpDCUK2pznFuL9JIWSM1rKgdeUvzPJyBCNZflEB9JK5n33dO513/u0Jyd5W1ppaMPt3d/8EMhmmpwkVHmFD4xNuQxh2o53633k9FXS1Bt5PFjfFHocnbylDHcTSdbuNxOH+urZDI11WBqa2BW3SO886gQE9z9TpabevlTiKJyUZ/UgjoXgL0pN7Cq51AURXasSO0tSw/P9/ZH/k+xOIQQX0I5EKuXz7pD/aEq+rcV2Y6Dc8odkor")
        val record = SecureClipboardExportCrypto.decrypt(password, bytes).single()
        assertEquals(sample, record.text)
        assertEquals(CaptureSource.ProcessText, record.source)
        assertTrue(record.pinned)
    }
}
