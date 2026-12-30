// Port of updateIngestsSpeed / updateRtmpIngestsSpeed in Moblin/Various/Model/Model.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.remote.StatusFormat

/**
 * Formats the RTMP server status for `topRight.rtmpServer` in Moblin's format:
 * - `null` when the server is not running
 * - `"0"` when running with no connected publishers
 * - `"<speed> (<total>) <clients>"` when one or more publishers are active (EWMA 0.7/0.3).
 */
class IngestStatsFormatter {
    private var previousBytes = 0L
    private var smoothedBytesPerSec = 0L

    fun reset() {
        previousBytes = 0L
        smoothedBytesPerSec = 0L
    }

    /** Called once per second with the server's cumulative media bytes received and client count. */
    fun update(running: Boolean, totalBytes: Long, clientCount: Int): String? {
        if (!running) {
            reset()
            return null
        }
        if (clientCount <= 0) {
            previousBytes = totalBytes
            smoothedBytesPerSec = 0L
            return "0"
        }
        val delta = (totalBytes - previousBytes).coerceAtLeast(0L)
        previousBytes = totalBytes
        smoothedBytesPerSec = (smoothedBytesPerSec * 0.7 + delta * 0.3).toLong()
        return "${StatusFormat.bitsPerSecond(smoothedBytesPerSec * 8)} (${StatusFormat.bytes(totalBytes)}) $clientCount"
    }
}

/** RFC 1918 IPv4 address (Wi-Fi, hotspot or local LAN); excludes loopback, cellular and Tailscale. */
internal fun isWifiLanIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    val (a, b) = octets
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}
