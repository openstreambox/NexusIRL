package io.github.mesmerize08.nexusirl.ingest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IngestStatsFormatterTest {
    @Test
    fun offReturnsNull() {
        val formatter = IngestStatsFormatter()
        assertNull(formatter.update(running = false, totalBytes = 0, clientCount = 0))
    }

    @Test
    fun zeroClientsReturnsZeroString() {
        val formatter = IngestStatsFormatter()
        assertEquals("0", formatter.update(running = true, totalBytes = 0, clientCount = 0))
    }

    @Test
    fun activeClientsFollowMoblinEwmaAndFormat() {
        val formatter = IngestStatsFormatter()
        // First second: 1,000,000 bytes -> smoothed = 300,000 B/s -> 2.4 Mbps, total 1.0 MB, 1 client.
        assertEquals("2.4 Mbps (1.0 MB) 1", formatter.update(running = true, totalBytes = 1_000_000, clientCount = 1))
        // Second second: another 1,000,000 bytes -> smoothed = 210,000 + 300,000 = 510,000 B/s -> 4.1 Mbps, total 2.0 MB.
        assertEquals("4.1 Mbps (2.0 MB) 2", formatter.update(running = true, totalBytes = 2_000_000, clientCount = 2))
        // Clients disconnect: returns "0" and resets speed.
        assertEquals("0", formatter.update(running = true, totalBytes = 2_000_000, clientCount = 0))
        // Server stops: returns null.
        assertNull(formatter.update(running = false, totalBytes = 2_000_000, clientCount = 0))
    }

    @Test
    fun wifiLanIpv4FiltersToRfc1918Only() {
        assertTrue(isWifiLanIpv4("192.168.1.42"))
        assertTrue(isWifiLanIpv4("10.0.2.15"))
        assertTrue(isWifiLanIpv4("172.16.0.1"))
        assertTrue(isWifiLanIpv4("172.31.255.254"))
        assertFalse(isWifiLanIpv4("100.64.0.1"))
        assertFalse(isWifiLanIpv4("127.0.0.1"))
        assertFalse(isWifiLanIpv4("169.254.10.20"))
        assertFalse(isWifiLanIpv4("172.32.0.1"))
        assertFalse(isWifiLanIpv4("8.8.8.8"))
        assertFalse(isWifiLanIpv4("fe80::1"))
    }
}
