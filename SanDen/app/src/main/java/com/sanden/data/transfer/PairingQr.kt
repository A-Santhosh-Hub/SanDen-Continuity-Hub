package com.sanden.data.transfer

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * QR-code pairing payload, shared with the Windows app (PairingQr.cs):
 *
 *   sanden-pair:1?k=<KEY>&h=<ipv4>&p=<port>&n=<url-encoded device name>
 *
 * The QR contains the secret pairing key, so it is only shown on demand and must only be
 * scanned from a screen you trust (your own PC / phone).
 */
data class PairingQrData(
    val key: String,
    val host: String,
    val port: Int,
    val deviceName: String
)

object PairingQr {
    private const val PREFIX = "sanden-pair:1?"

    fun build(key: String, host: String, port: Int, deviceName: String): String {
        val params = buildList {
            add("k=" + PairingAuth.normalizeKey(key))
            if (PairingAuth.isAllowedPeerHost(host) && port in 1..65535) {
                add("h=$host")
                add("p=$port")
            }
            if (deviceName.isNotBlank()) add("n=" + URLEncoder.encode(deviceName.take(40), "UTF-8"))
        }
        return PREFIX + params.joinToString("&")
    }

    /** Returns null for anything that is not a valid SanDen pairing QR. */
    fun parse(raw: String?): PairingQrData? {
        val text = raw?.trim().orEmpty()
        if (!text.startsWith(PREFIX, ignoreCase = true) || text.length > 512) return null
        val params = text.substring(PREFIX.length).split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()
        val key = PairingAuth.normalizeKey(params["k"])
        if (key.length < PairingAuth.MIN_KEY_LENGTH || key.length > 64) return null
        val host = params["h"].orEmpty()
        val port = params["p"]?.toIntOrNull() ?: 0
        val validEndpoint = PairingAuth.isAllowedPeerHost(host) && port in 1..65535
        val name = runCatching { URLDecoder.decode(params["n"].orEmpty(), "UTF-8") }.getOrDefault("")
            .filter { it.code >= 32 }
            .take(40)
        return PairingQrData(
            key = key,
            host = if (validEndpoint) host else "",
            port = if (validEndpoint) port else 0,
            deviceName = name.ifBlank { "SanDen device" }
        )
    }
}
