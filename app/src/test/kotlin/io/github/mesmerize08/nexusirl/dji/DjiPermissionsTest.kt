package io.github.mesmerize08.nexusirl.dji

import android.Manifest
import android.os.Build
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DjiPermissionsTest {
    @Test
    fun connectPermissionsDefaultsToSdkIntNotConstantSAndHandlesApi29Through34() {
        // On JVM unit tests Build.VERSION.SDK_INT is 0 (< Build.VERSION_CODES.S), so calling with
        // no argument must follow SDK_INT (emptyList) rather than defaulting to constant S.
        val expectedDefaultConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyList()
        }
        assertEquals(expectedDefaultConnect, DjiPermissions.connectPermissions())
        assertEquals(Build.VERSION.SDK_INT < Build.VERSION_CODES.S, DjiPermissions.requiresLocationForScan())

        // Android 10 (API 29) and Android 11 (API 30): location for scan, no runtime connect permission.
        for (api in listOf(Build.VERSION_CODES.Q, Build.VERSION_CODES.R)) {
            assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), DjiPermissions.scanPermissions(api))
            assertEquals(emptyList(), DjiPermissions.connectPermissions(api))
            assertTrue(DjiPermissions.requiresLocationForScan(api))
            assertTrue(
                DjiPermissions.hasPermissions(DjiPermissions.connectPermissions(api)) { false },
                "Android $api must allow connect without BLUETOOTH_CONNECT",
            )
            assertFalse(DjiPermissions.hasPermissions(DjiPermissions.scanPermissions(api)) { false })
            assertTrue(
                DjiPermissions.hasPermissions(DjiPermissions.scanPermissions(api)) {
                    it == Manifest.permission.ACCESS_FINE_LOCATION
                },
            )
        }

        // Android 12+ (API 31, API 34): BLUETOOTH_SCAN + BLUETOOTH_CONNECT for scan, BLUETOOTH_CONNECT for connect, no location hint.
        for (api in listOf(Build.VERSION_CODES.S, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)) {
            assertEquals(
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
                DjiPermissions.scanPermissions(api),
            )
            assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), DjiPermissions.connectPermissions(api))
            assertFalse(DjiPermissions.requiresLocationForScan(api))
            assertFalse(DjiPermissions.hasPermissions(DjiPermissions.connectPermissions(api)) { false })
            assertTrue(
                DjiPermissions.hasPermissions(DjiPermissions.connectPermissions(api)) {
                    it == Manifest.permission.BLUETOOTH_CONNECT
                },
            )
            assertFalse(
                DjiPermissions.hasPermissions(DjiPermissions.scanPermissions(api)) {
                    it == Manifest.permission.BLUETOOTH_SCAN
                },
            )
            assertTrue(
                DjiPermissions.hasPermissions(DjiPermissions.scanPermissions(api)) {
                    it == Manifest.permission.BLUETOOTH_SCAN || it == Manifest.permission.BLUETOOTH_CONNECT
                },
            )
        }
    }
}
