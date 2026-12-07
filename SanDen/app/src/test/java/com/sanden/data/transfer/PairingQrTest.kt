package com.sanden.data.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingQrTest {

    @Test
    fun `round trip keeps key host port and name`() {
        val payload = PairingQr.build("abcd-efgh-jklm-npqr", "192.168.7.4", 54321, "My Laptop")
        assertEquals("sanden-pair:1?k=ABCDEFGHJKLMNPQR&h=192.168.7.4&p=54321&n=My+Laptop", payload)
        val data = PairingQr.parse(payload)!!
        assertEquals("ABCDEFGHJKLMNPQR", data.key)
        assertEquals("192.168.7.4", data.host)
        assertEquals(54321, data.port)
        assertEquals("My Laptop", data.deviceName)
    }

    @Test
    fun `parses the Windows payload format`() {
        val data = PairingQr.parse("sanden-pair:1?k=ABCDEFGHJKLMNPQR&h=10.0.0.5&p=54322&n=DESKTOP-01")!!
        assertEquals("10.0.0.5", data.host)
        assertEquals("DESKTOP-01", data.deviceName)
    }

    @Test
    fun `rejects foreign or weak codes`() {
        assertNull(PairingQr.parse("https://example.com"))
        assertNull(PairingQr.parse("sanden-pair:1?k=SHORT"))
        assertNull(PairingQr.parse(null))
    }

    @Test
    fun `public or bogus endpoints are dropped but the key is kept`() {
        val data = PairingQr.parse("sanden-pair:1?k=ABCDEFGHJKLMNPQR&h=8.8.8.8&p=80")!!
        assertEquals("", data.host)
        assertEquals(0, data.port)
    }
}
