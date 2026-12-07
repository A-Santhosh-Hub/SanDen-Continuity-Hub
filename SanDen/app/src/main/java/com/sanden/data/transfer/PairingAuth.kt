package com.sanden.data.transfer

import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SECURITY FIX (A-C1 / A-H1 / A-H2 / A-H3 / A-L5): mandatory pairing key.
 *
 * Protocol "SanDen Auth v1" — must stay byte-identical with the Windows implementation
 * (SanDen.Desktop/Services/PairingAuth.cs):
 *  * Key normalisation: upper-case, keep only [A-Z0-9]; at least [MIN_KEY_LENGTH] chars.
 *  * Device-to-device requests carry
 *      `X-SanDen-Auth: v1:{unixMs}:{nonceHex}:{hex(HMAC-SHA256(key,
 *          "SANDEN-AUTH-1\n" + METHOD + "\n" + path + "\n" + unixMs + "\n" + nonce))}`
 *    (path = request path without query). The raw key never travels between devices.
 *  * Replay protection: ±10 minutes clock window + nonce cache (20 minutes).
 *  * Peer proof: `GET /api/info?challenge=hex` answers
 *      `"proof": hex(HMAC(key, "SANDEN-PROOF-1\n" + challenge + "\n" + deviceId))`.
 *    Peers are only trusted after a valid proof.
 *
 * This object is pure JVM code so it is covered by local unit tests.
 */
object PairingAuth {
    const val AUTH_HEADER = "X-SanDen-Auth"
    const val MIN_KEY_LENGTH = 12
    private const val KEY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val MAX_CLOCK_SKEW_MS = 10 * 60 * 1000L
    private const val NONCE_TTL_MS = 20 * 60 * 1000L
    private val random = SecureRandom()

    fun normalizeKey(raw: String?): String =
        raw.orEmpty().uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    fun isValidKey(raw: String?): Boolean = normalizeKey(raw).length >= MIN_KEY_LENGTH

    fun formatForDisplay(key: String): String = normalizeKey(key).chunked(4).joinToString("-")

    fun generateKey(): String {
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        return buildString { bytes.forEach { append(KEY_ALPHABET[it.toInt() and 31]) } }
    }

    fun newNonce(): String = ByteArray(16).also { random.nextBytes(it) }.toHex()

    fun newChallenge(): String = newNonce()

    fun hmacHex(key: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(normalizeKey(key).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).toHex()
    }

    fun signature(key: String, method: String, path: String, ts: Long, nonce: String): String =
        hmacHex(key, "SANDEN-AUTH-1\n${method.uppercase()}\n$path\n$ts\n$nonce")

    fun buildAuthHeader(
        key: String,
        method: String,
        path: String,
        ts: Long = System.currentTimeMillis(),
        nonce: String = newNonce()
    ): String = "v1:$ts:$nonce:${signature(key, method, path, ts, nonce)}"

    /** Verifies a signed request. Constant time compare; rejects replays via [nonces]. */
    fun verifyAuthHeader(
        key: String,
        header: String?,
        method: String,
        path: String,
        nonces: NonceCache,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        if (header.isNullOrBlank() || normalizeKey(key).length < MIN_KEY_LENGTH) return false
        val parts = header.trim().split(':')
        if (parts.size != 4 || parts[0] != "v1") return false
        val ts = parts[1].toLongOrNull() ?: return false
        val nonce = parts[2]
        if (nonce.length !in 16..64 || !nonce.isHex()) return false
        if (kotlin.math.abs(now - ts) > MAX_CLOCK_SKEW_MS) return false
        val expected = signature(key, method, path, ts, nonce)
        if (!constantTimeEquals(expected, parts[3].lowercase())) return false
        return nonces.markUsed(nonce, now)
    }

    fun computeProof(key: String, challenge: String, deviceId: String): String =
        hmacHex(key, "SANDEN-PROOF-1\n$challenge\n$deviceId")

    fun verifyProof(key: String, challenge: String, deviceId: String, proof: String?): Boolean {
        if (proof.isNullOrBlank()) return false
        return constantTimeEquals(computeProof(key, challenge, deviceId), proof.trim().lowercase())
    }

    fun isValidChallenge(c: String?): Boolean = c != null && c.length in 16..64 && c.isHex()

    /** Compares two keys typed/pasted by people (normalised) in constant time. */
    fun keysMatch(expected: String, provided: String?): Boolean {
        val a = normalizeKey(expected)
        val b = normalizeKey(provided)
        if (a.length < MIN_KEY_LENGTH || b.isEmpty()) return false
        val md = MessageDigest.getInstance("SHA-256")
        return MessageDigest.isEqual(md.digest(a.toByteArray()), md.digest(b.toByteArray()))
    }

    /**
     * SSRF guard (A-H1): peers may only be IPv4 literals on loopback (ADB), private,
     * link-local or CGNAT/hotspot ranges. Host names and public addresses are refused.
     */
    fun isAllowedPeerHost(host: String?): Boolean {
        val h = host?.trim().orEmpty()
        if (!h.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))) return false
        val b = h.split('.').map { it.toIntOrNull() ?: return false }
        if (b.any { it !in 0..255 }) return false
        return b[0] == 10 ||
            b[0] == 127 ||
            (b[0] == 172 && b[1] in 16..31) ||
            (b[0] == 192 && b[1] == 168) ||
            (b[0] == 169 && b[1] == 254) ||
            (b[0] == 100 && b[1] in 64..127)
    }

    /** DNS-rebinding guard (A-M1): the Host header must be an IP literal or localhost. */
    fun isAcceptableHostHeader(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return true
        var h = hostHeader.trim()
        if (h.startsWith("[")) {
            val end = h.indexOf(']')
            return end > 0 && h.substring(1, end).contains(':')
        }
        val colon = h.lastIndexOf(':')
        if (colon > 0) h = h.substring(0, colon)
        if (h.equals("localhost", ignoreCase = true)) return true
        return h.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
    }

    /** CRLF/header-injection guard (A-H6): only well-formed type/subtype MIME values survive. */
    fun sanitizeMimeType(raw: String?): String {
        val m = raw.orEmpty().trim().lowercase()
        if (m.isEmpty() || m.length > 100) return ""
        return if (m.matches(Regex("^[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+$"))) m else ""
    }

    fun isPrivateLanAddress(addr: InetAddress?): Boolean =
        addr is Inet4Address && isAllowedPeerHost(addr.hostAddress)

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))

    private fun String.isHex(): Boolean = all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** Remembers used nonces for 20 minutes (bounded clean-up). */
    class NonceCache {
        private val seen = ConcurrentHashMap<String, Long>()
        private val inserts = AtomicInteger(0)

        fun markUsed(nonce: String, now: Long): Boolean {
            if (seen.putIfAbsent(nonce, now) != null) return false
            if (inserts.incrementAndGet() % 256 == 0) {
                seen.entries.removeIf { now - it.value > NONCE_TTL_MS }
            }
            return true
        }

        fun clear() = seen.clear()
    }
}
