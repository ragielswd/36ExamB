package com.example

import com.example.security.DeviceSecurityChecker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for 36ExamB 5-point readiness and Pinned App prerequisite gating logic.
 */
class ExampleUnitTest {

    @Test
    fun `pinned app activation requires all four prerequisite checks to pass`() {
        val readyToPin = DeviceSecurityChecker.ReadinessSnapshot(
            internetConnected = true,
            bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.PASS_OFF,
            overlayAppsDetected = emptyList(),
            isSplitScreenActive = false,
            isAppPinned = false
        )
        assertTrue(readyToPin.arePrerequisitesReady)
        assertFalse(readyToPin.isAllReady)

        assertFalse(readyToPin.copy(internetConnected = false).arePrerequisitesReady)
        assertFalse(
            readyToPin.copy(bluetoothStatus = DeviceSecurityChecker.BluetoothStatus.FAIL_ON).arePrerequisitesReady
        )
        assertFalse(
            readyToPin.copy(overlayAppsDetected = listOf("Floating Calc")).arePrerequisitesReady
        )
        assertFalse(readyToPin.copy(isSplitScreenActive = true).arePrerequisitesReady)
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
