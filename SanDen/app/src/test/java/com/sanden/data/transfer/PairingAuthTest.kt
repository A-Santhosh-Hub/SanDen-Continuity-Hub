package com.sanden.data.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the "SanDen Auth v1" protocol. The fixed vectors below were computed independently
 * (Python hmac/hashlib) and must also match the Windows implementation (PairingAuth.cs);
 * if one of them fails, phones and PCs can no longer talk to each other.
 */
class PairingAuthTest {

    private val key = "ABCDEFGHJKLMNPQR"

    @Test
    fun `signature matches cross-platform vector`() {
        val sig = PairingAuth.signature(key, "GET", "/api/sync/pull", 1700000000000L, "00112233445566778899aabbccddeeff")
        assertEquals("c25291939081244984f772979aa3915d52ad766b0cc45912e1d927b2de410a4e", sig)
    }

    @Test
    fun `proof matches cross-platform vector`() {
        val proof = PairingAuth.computeProof(key, "0123456789abcdef0123456789abcdef", "android_1a2b3c4d")
        assertEquals("7732724d931e250a8a51a40b690619cfba3b7a1936e7e5342de1a84808df3700", proof)
    }

    @Test
    fun `key normalisation ignores dashes spaces and case`() {
        assertEquals(key, PairingAuth.normalizeKey("abcd-efgh jklm-npqr"))
        assertTrue(PairingAuth.keysMatch(key, "abcd-efgh-jklm-npqr"))
        assertFalse(PairingAuth.keysMatch(key, "ABCD-EFGH-JKLM-NPQS"))
        assertFalse(PairingAuth.keysMatch(key, ""))
    }

    @Test
    fun `generated keys are long enough and use the alphabet`() {
        val k = PairingAuth.generateKey()
        assertEquals(24, k.length)
        assertTrue(PairingAuth.isValidKey(k))
        assertTrue(k.all { it in "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" })
    }

    @Test
    fun `valid header is accepted once and replay is rejected`() {
        val now = 1_700_000_000_000L
        val nonces = PairingAuth.NonceCache()
        val header = PairingAuth.buildAuthHeader(key, "POST", "/api/upload", now, "aabbccddeeff00112233445566778899")
        assertTrue(PairingAuth.verifyAuthHeader(key, header, "POST", "/api/upload", nonces, now))
        assertFalse(PairingAuth.verifyAuthHeader(key, header, "POST", "/api/upload", nonces, now))
    }

    @Test
    fun `header is bound to key method path and time`() {
        val now = 1_700_000_000_000L
        val header = PairingAuth.buildAuthHeader(key, "GET", "/api/peers", now, "aabbccddeeff00112233445566778899")
        assertFalse(PairingAuth.verifyAuthHeader("ZZZZZZZZZZZZZZZZ", header, "GET", "/api/peers", PairingAuth.NonceCache(), now))
        assertFalse(PairingAuth.verifyAuthHeader(key, header, "POST", "/api/peers", PairingAuth.NonceCache(), now))
        assertFalse(PairingAuth.verifyAuthHeader(key, header, "GET", "/api/blob", PairingAuth.NonceCache(), now))
        assertFalse(PairingAuth.verifyAuthHeader(key, header, "GET", "/api/peers", PairingAuth.NonceCache(), now + 11 * 60 * 1000L))
        assertFalse(PairingAuth.verifyAuthHeader(key, "garbage", "GET", "/api/peers", PairingAuth.NonceCache(), now))
        assertFalse(PairingAuth.verifyAuthHeader(key, null, "GET", "/api/peers", PairingAuth.NonceCache(), now))
    }

    @Test
    fun `peer hosts are limited to private IPv4 literals`() {
        assertTrue(PairingAuth.isAllowedPeerHost("192.168.1.20"))
        assertTrue(PairingAuth.isAllowedPeerHost("10.0.0.5"))
        assertTrue(PairingAuth.isAllowedPeerHost("172.20.1.1"))
        assertTrue(PairingAuth.isAllowedPeerHost("127.0.0.1"))
        assertFalse(PairingAuth.isAllowedPeerHost("8.8.8.8"))
        assertFalse(PairingAuth.isAllowedPeerHost("172.32.0.1"))
        assertFalse(PairingAuth.isAllowedPeerHost("example.com"))
        assertFalse(PairingAuth.isAllowedPeerHost("192.168.1.300"))
        assertFalse(PairingAuth.isAllowedPeerHost(""))
    }

    @Test
    fun `host header guard blocks DNS rebinding names`() {
        assertTrue(PairingAuth.isAcceptableHostHeader("192.168.1.5:8080"))
        assertTrue(PairingAuth.isAcceptableHostHeader("localhost:8080"))
        assertFalse(PairingAuth.isAcceptableHostHeader("evil.example.com:8080"))
    }

    @Test
    fun `mime sanitizer removes header injection`() {
        assertEquals("image/png", PairingAuth.sanitizeMimeType("image/png"))
        assertEquals("", PairingAuth.sanitizeMimeType("text/html\r\nSet-Cookie: a=b"))
        assertEquals("", PairingAuth.sanitizeMimeType("not a mime"))
    }
}
