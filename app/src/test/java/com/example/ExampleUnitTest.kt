package com.example

import com.example.security.DeviceSecurityChecker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for Secure Exam 5-point readiness gating logic.
 */
class ExampleUnitTest {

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

        assertFalse(allPass.copy(internetConnected = false).isAllReady)
        assertFalse(
            allPass.copy(bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.FAIL_ON).isAllReady
        )
        assertFalse(
            allPass.copy(bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.FAIL_NO_PERMISSION).isAllReady
        )
        assertFalse(
            allPass.copy(overlayAppsDetected = listOf("Floating Calc")).isAllReady
        )
        assertFalse(allPass.copy(isSplitScreenActive = true).isAllReady)
        assertFalse(allPass.copy(isAppPinned = false).isAllReady)

        val unsupportedBluetoothIsAllowed = allPass.copy(
            bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.PASS_UNSUPPORTED
        )
        assertTrue(unsupportedBluetoothIsAllowed.isAllReady)
    }
}
