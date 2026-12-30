// Port of Common/Various/Validate.swift `isValidUrl` and Common/Various/CommonUtils.swift `cleanUrl`
// @97e26d2, limited to the protocols the Android app supports.
package io.github.mesmerize08.nexusirl.settings

import java.net.InetAddress
import java.net.URI

object StreamUrls {
    /** Upstream protocols that are recognised but not supported on Android yet. */
    private val UPSTREAM_ONLY_SCHEMES = setOf("rist", "whip", "whips", "mobcam")
    private val IPV6_LITERAL = Regex("[0-9a-fA-F:.]+")
    private val HOST_LABEL = Regex("[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?")

    /** Upstream `cleanUrl`: removes spaces and lower-cases the scheme. */
    fun clean(url: String): String {
        val stripped = url.replace(" ", "")
        val schemeEnd = stripped.indexOf("://")
        return if (schemeEnd > 0) stripped.substring(0, schemeEnd).lowercase() + stripped.substring(schemeEnd) else stripped
    }

    /** Trims surrounding whitespace and lower-cases the scheme without stripping internal spaces. */
    fun cleanWebSocket(url: String): String {
        val trimmed = url.trim()
        val schemeEnd = trimmed.indexOf("://")
        return if (schemeEnd > 0) trimmed.substring(0, schemeEnd).lowercase() + trimmed.substring(schemeEnd) else trimmed
    }

    /**
     * Validates a `ws://` or `wss://` WebSocket URL strictly: valid scheme, host (DNS name, IPv4
     * or bracketed IPv6 literal), optional port in 1..65535, no user info, no fragment and no
     * whitespace, control characters or secret placeholders. Returns null when valid.
     */
    fun validateWebSocket(url: String): String? {
        if (url.isEmpty() || StreamUrlSecrets.containsPlaceholder(url)) {
            return "Malformed URL"
        }
        if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F || it == '#' || it == '\\' || it == '{' || it == '}' }) {
            return "Malformed URL"
        }
        if (!hasValidPercentEncoding(url)) {
            return "Malformed URL"
        }
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) {
            return "Scheme missing"
        }
        val scheme = url.substring(0, schemeEnd).lowercase()
        if (scheme != "ws" && scheme != "wss") {
            return "Unsupported scheme $scheme"
        }
        val authorityStart = schemeEnd + 3
        val authorityEnd = url.indexOfAny(charArrayOf('/', '?'), authorityStart).let { if (it < 0) url.length else it }
        val authority = url.substring(authorityStart, authorityEnd)
        if (authority.isEmpty()) {
            return "Host missing"
        }
        if ('@' in authority) {
            return "User info is not allowed"
        }
        return validateWebSocketAuthority(authority)
    }

    private fun validateWebSocketAuthority(authority: String): String? {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) {
                return "Malformed URL"
            }
            val literal = authority.substring(1, close)
            if (literal.isEmpty()) {
                return "Host missing"
            }
            if (!isValidIpv6Literal(literal)) {
                return "Malformed URL"
            }
            val rest = authority.substring(close + 1)
            if (rest.isEmpty()) {
                return null
            }
            if (!rest.startsWith(":")) {
                return "Malformed URL"
            }
            return validatePort(rest.substring(1))
        }
        if ('[' in authority || ']' in authority) {
            return "Malformed URL"
        }
        val colon = authority.indexOf(':')
        val host = if (colon < 0) authority else authority.substring(0, colon)
        if (host.isEmpty()) {
            return "Host missing"
        }
        if (colon >= 0) {
            val portPart = authority.substring(colon + 1)
            if (':' in portPart) {
                return "Malformed URL"
            }
            validatePort(portPart)?.let { return it }
        }
        return if (isValidHost(host)) null else "Malformed URL"
    }

    private fun validatePort(port: String): String? {
        if (port.isEmpty() || !port.all { it in '0'..'9' }) {
            return "Bad port"
        }
        val number = port.toIntOrNull() ?: return "Bad port"
        return if (number in 1..65535) null else "Bad port"
    }

    private fun isValidIpv6Literal(literal: String): Boolean {
        if (':' !in literal || !IPV6_LITERAL.matches(literal)) {
            return false
        }
        return try {
            // Bracketed input is parsed strictly as an IPv6 literal (no DNS lookup); Java turns
            // IPv4-mapped IPv6 literals (such as ::ffff:192.0.2.1 or 0:0:0:0:0:ffff:192.0.2.1) into
            // Inet4Address, while all other valid IPv6 literals yield Inet6Address.
            InetAddress.getByName("[$literal]") != null
        } catch (_: Exception) {
            false
        }
    }

    private fun hasValidPercentEncoding(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            if (value[i] == '%') {
                if (i + 2 >= value.length || !isHexDigit(value[i + 1]) || !isHexDigit(value[i + 2])) {
                    return false
                }
                i += 3
            } else {
                i += 1
            }
        }
        return true
    }

    private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isValidHost(host: String): Boolean {
        val withoutTrailingDot = if (host.endsWith(".")) host.dropLast(1) else host
        if (withoutTrailingDot.isEmpty() || withoutTrailingDot.length > 253) {
            return false
        }
        val labels = withoutTrailingDot.split('.')
        if (labels.any { it.isEmpty() || !HOST_LABEL.matches(it) }) {
            return false
        }
        // All-numeric dotted labels must be a valid IPv4 address (reject e.g. 999.999.999.999).
        if (labels.all { label -> label.all { it in '0'..'9' } }) {
            if (labels.size != 4) {
                return false
            }
            return labels.all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }
        }
        return true
    }

    /** Upstream `isValidUrl` for stream URLs: null when valid, otherwise a message for the user. */
    fun validate(url: String): String? {
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return "Malformed URL"
        }
        val scheme = uri.scheme ?: return "Scheme missing"
        if (uri.host.isNullOrEmpty()) {
            return "Host missing"
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return "Bad port"
        }
        return when (scheme) {
            "rtmp", "rtmps" -> validateRtmp(uri)
            "srt", "srtla" -> if (uri.port == -1) "SRT(LA) port number missing" else null
            in UPSTREAM_ONLY_SCHEMES -> "${scheme.uppercase()} is not supported on Android yet"
            else -> "Unsupported scheme $scheme"
        }
    }

    /**
     * Strict RTMP/RTMPS check: requires `rtmp://` or `rtmps://`, a non-empty host, optional valid
     * port, a non-empty stream key path component, and no whitespace, control characters or secret
     * placeholders. Returns null when valid, otherwise a message for the user.
     */
    fun validateRtmp(url: String): String? {
        if (url.isEmpty() || StreamUrlSecrets.containsPlaceholder(url)) {
            return "Malformed URL"
        }
        if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
            return "Malformed URL"
        }
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return "Malformed URL"
        }
        val scheme = uri.scheme?.lowercase() ?: return "Scheme missing"
        if (scheme != "rtmp" && scheme != "rtmps") {
            return "Unsupported scheme $scheme"
        }
        if (uri.host.isNullOrEmpty()) {
            return "Host missing"
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return "Bad port"
        }
        return validateRtmp(uri)
    }

    /** Upstream `isValidRtmpUrl`: the last path component is the stream key and must be present. */
    private fun validateRtmp(uri: URI): String? {
        val streamKey = uri.rawPath.orEmpty().split('/').lastOrNull { it.isNotEmpty() }
        return if (streamKey == null) "RTMP stream key missing" else null
    }
}
