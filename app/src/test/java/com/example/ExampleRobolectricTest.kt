package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.security.DeviceSecurityChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("36ExamB", appName)
    }

    @Test
    fun `normalizeAndValidateExamUrl accepts valid web urls and rejects empty or invalid input`() {
        assertNull(DeviceSecurityChecker.normalizeAndValidateExamUrl(""))
        assertNull(DeviceSecurityChecker.normalizeAndValidateExamUrl("   "))
        assertNull(DeviceSecurityChecker.normalizeAndValidateExamUrl("not a url"))
        assertEquals(
            "https://ujian.sekolah.sch.id",
            DeviceSecurityChecker.normalizeAndValidateExamUrl("ujian.sekolah.sch.id")
        )
        assertEquals(
            "http://192.168.1.10/exam",
            DeviceSecurityChecker.normalizeAndValidateExamUrl("http://192.168.1.10/exam")
        )
        assertNotNull(DeviceSecurityChecker.normalizeAndValidateExamUrl("https://cbt.example.com/start"))
    }

    @Test
    fun `readiness snapshot requires all five checks to pass`() {
        val allPass = DeviceSecurityChecker.ReadinessSnapshot(
            internetConnected = true,
            bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.PASS_OFF,
            overlayAppsDetected = emptyList(),
            isSplitScreenActive = false,
            isAppPinned = true
        )
        assertTrue(allPass.isAllReady)

        val internetFail = allPass.copy(internetConnected = false)
        assertFalse(internetFail.isAllReady)

        val bluetoothFail = allPass.copy(
            bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.FAIL_ON
        )
        assertFalse(bluetoothFail.isAllReady)

        val overlayFail = allPass.copy(overlayAppsDetected = listOf("Floating Calc"))
        assertFalse(overlayFail.isAllReady)

        assertFalse(allPass.copy(isSplitScreenActive = true).isAllReady)
        assertFalse(allPass.copy(isAppPinned = false).isAllReady)
    }
}
