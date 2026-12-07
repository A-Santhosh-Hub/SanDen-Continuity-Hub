package com.sanden.data.transfer

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sanden.R
import com.sanden.SanDenApp
import com.sanden.data.db.SyncChannelEntity
import com.sanden.data.db.SyncMessageDao
import com.sanden.data.db.SyncMessageEntity
import com.sanden.data.db.VaultFileDao
import com.sanden.data.scanner.CategoryDetector
import com.sanden.data.storage.SafeFileOperations
import com.sanden.domain.repository.VaultRepository
import com.sanden.ui.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Embedded LAN HTTP + WebSocket Continuity Hub inspired by LocalSend and KDE Connect.
 *
 * Serves the Liquid Glass Web Companion UI on port 53317, streams multi-GB uploads
 * directly into the active SanDen Vault, streams vault downloads to the laptop,
 * and pushes real-time chat & clipboard updates over WebSocket.
 */
@Singleton
class LanTransferHub @Inject constructor(
    @ApplicationContext private val context: Context,
    private val syncMessageDao: SyncMessageDao,
    private val vaultFileDao: VaultFileDao,
    private val vaultRepository: VaultRepository,
    private val pairingKeyStore: PairingKeyStore
) {

    companion object {
        private const val TAG = "LanTransferHub"
        const val DEFAULT_PORT = 54321
        const val DISCOVERY_UDP_PORT = 54322
        private const val SERVICE_TYPE = "_sanden._tcp."
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val BUFFER_SIZE = 65536
        private const val PEER_STALE_MS = 35_000L
        private const val MAX_HEADER_LINE = 8 * 1024
        private const val MAX_HEADER_TOTAL = 32 * 1024
        private const val MAX_CONCURRENT_CLIENTS = 48
        private const val MAX_WS_CLIENTS = 8
        private const val SOCKET_TIMEOUT_MS = 15_000
        /** Hard cap for one incoming upload (A-H5). Large videos still fit. */
        private const val MAX_UPLOAD_BYTES = 64L * 1024 * 1024 * 1024
        private const val SESSION_TTL_MS = 12 * 60 * 60 * 1000L
        private const val THUMB_CACHE_MAX_BYTES = 64L * 1024 * 1024
    }

    data class ActiveTransfer(
        val id: String,
        val channel: String,
        val fileName: String,
        val direction: String, // "SENDING" or "RECEIVING"
        val bytesTransferred: Long,
        val totalBytes: Long
    ) {
        val progress: Float
            get() = if (totalBytes > 0L) (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    data class PeerDevice(
        val id: String,
        val name: String,
        val ip: String,
        val port: Int,
        val url: String,
        val deviceType: String = "ANDROID", // "ANDROID" or "PC"
        val pinned: Boolean = false,
        val lastSeenMs: Long = System.currentTimeMillis()
    )

    val localDeviceName: String by lazy {
        val mfg = Build.MANUFACTURER.trim()
        val mdl = Build.MODEL.trim()
        if (mdl.startsWith(mfg, ignoreCase = true)) mdl else "$mfg $mdl".trim()
    }

    val localDeviceId: String by lazy {
        val prefs = context.getSharedPreferences("sanden_prefs", Context.MODE_PRIVATE)
        var stored = prefs.getString("install_device_id", null)
        if (stored.isNullOrBlank()) {
            val shortHex = UUID.randomUUID().toString().replace("-", "").take(8)
            stored = "android_$shortHex"
            prefs.edit().putString("install_device_id", stored).apply()
        }
        stored
    }

    // ── Authentication (SECURITY FIX A-C1 / A-H1 / A-H2 / A-H3 / A-M1 / A-L5) ──────────

    private fun pairingKey(): String = pairingKeyStore.getKey()

    private val nonceCache = PairingAuth.NonceCache()

    /** host:port of peers that proved they hold the pairing key — only these get signed requests. */
    private val verifiedAuthorities = ConcurrentHashMap.newKeySet<String>()

    /** Short-lived browser sessions for the web companion (token -> expiry). */
    private val browserSessions = ConcurrentHashMap<String, Long>()

    private fun authorityOf(url: URL): String = "${url.host}:${if (url.port > 0) url.port else url.defaultPort}"

    /** Adds the HMAC signature to a connection, but ONLY for verified peers. Never follows redirects. */
    private fun signIfVerified(conn: HttpURLConnection) {
        conn.instanceFollowRedirects = false
        if (verifiedAuthorities.contains(authorityOf(conn.url))) {
            conn.setRequestProperty(
                PairingAuth.AUTH_HEADER,
                PairingAuth.buildAuthHeader(pairingKey(), conn.requestMethod, conn.url.path.ifEmpty { "/" })
            )
        }
    }

    private fun isAllowedBrowserOrigin(origin: String?, hostHeader: String?): Boolean {
        if (origin.isNullOrBlank()) return true
        val parsedHost = runCatching { URL(origin.trim()).host.lowercase() }.getOrNull() ?: return false
        val expectedHost = hostHeader?.trim()?.lowercase()?.substringBefore(':').orEmpty()
        return parsedHost == "localhost" ||
            parsedHost == "127.0.0.1" ||
            (expectedHost.isNotEmpty() && parsedHost == expectedHost)
    }

    private enum class AuthLevel { NONE, BROWSER, PEER }

    private fun queryParam(query: String, name: String): String =
        query.split("&").firstOrNull { it.startsWith("$name=") }
            ?.substringAfter("$name=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            .orEmpty()

    /**
     * Mandatory authentication. Accepted credentials:
     *  * device-to-device: HMAC-signed `X-SanDen-Auth` (raw key never sent);
     *  * browser companion / legacy client: raw key in the `X-SanDen-Key` header (never in the URL);
     *  * browser session token from `/api/auth/session` (`X-SanDen-Token` header or `token=` for
     *    links, images and the WebSocket, because browsers cannot set headers there).
     */
    private fun authenticate(method: String, path: String, headers: Map<String, String>, query: String): AuthLevel {
        val key = pairingKey()
        if (PairingAuth.verifyAuthHeader(key, headers["x-sanden-auth"], method, path, nonceCache)) return AuthLevel.PEER
        if (PairingAuth.keysMatch(key, headers["x-sanden-key"])) return AuthLevel.BROWSER
        val token = headers["x-sanden-token"]?.trim().orEmpty().ifEmpty { queryParam(query, "token") }
        if (token.isNotEmpty()) {
            val exp = browserSessions[token]
            if (exp != null && exp > System.currentTimeMillis()) return AuthLevel.BROWSER
            if (exp != null) browserSessions.remove(token)
        }
        return AuthLevel.NONE
    }

    private fun sanitizeFilenameHeader(name: String): String =
        name.map { if (it.code < 32 || it.code == 127 || it == '"' || it == '\\' || it == '/') '_' else it }
            .joinToString("").ifBlank { "download.bin" }

    private fun safeContentType(raw: String?): String =
        PairingAuth.sanitizeMimeType(raw).ifEmpty { "application/octet-stream" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * PERF/DoS FIX (A-M2): HTTP clients run on a bounded slice of the IO pool so a flood of
     * idle sockets can no longer starve Room and the UI's IO work.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val clientDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_CLIENTS)
    private val activeClients = java.util.concurrent.atomic.AtomicInteger(0)

    /** Single ordered lane for WebSocket pushes so a slow browser never blocks the sender (A-P8). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val wsDispatcher = Dispatchers.IO.limitedParallelism(1)

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var udpBeaconJob: Job? = null
    private var udpListenerJob: Job? = null
    private var peerPruneJob: Job? = null
    private var meshMaintenanceJob: Job? = null
    private var udpSocket: DatagramSocket? = null
    private var udpListenSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val wsClients = CopyOnWriteArrayList<OutputStream>()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    private val startingOrRunning = AtomicBoolean(false)

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _connectedClients = MutableStateFlow(0)
    val connectedClients: StateFlow<Int> = _connectedClients.asStateFlow()

    private val transferMap = ConcurrentHashMap<String, ActiveTransfer>()
    private val _activeTransfers = MutableStateFlow<List<ActiveTransfer>>(emptyList())
    val activeTransfers: StateFlow<List<ActiveTransfer>> = _activeTransfers.asStateFlow()

    private val peersMap = ConcurrentHashMap<String, PeerDevice>()
    private val _discoveredPeers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val discoveredPeers: StateFlow<List<PeerDevice>> = _discoveredPeers.asStateFlow()

    // null means "All Devices (Group Mesh)"
    private val _selectedTargetId = MutableStateFlow<String?>(null)
    val selectedTargetId: StateFlow<String?> = _selectedTargetId.asStateFlow()

    private val _backgroundModeEnabled = MutableStateFlow(
        context.getSharedPreferences("sanden_prefs", Context.MODE_PRIVATE)
            .getBoolean("background_hub_enabled", false)
    )
    val backgroundModeEnabled: StateFlow<Boolean> = _backgroundModeEnabled.asStateFlow()

    private val _notificationsEnabled = MutableStateFlow(
        context.getSharedPreferences("sanden_prefs", Context.MODE_PRIVATE)
            .getBoolean("message_notifications_enabled", true)
    )
    val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled.asStateFlow()

    @Volatile
    var isAppInForeground: Boolean = false

    @Volatile
    var isConnectScreenActive: Boolean = false

    fun setBackgroundModeEnabled(enabled: Boolean) {
        _backgroundModeEnabled.value = enabled
        context.getSharedPreferences("sanden_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("background_hub_enabled", enabled).apply()
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        _notificationsEnabled.value = enabled
        context.getSharedPreferences("sanden_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("message_notifications_enabled", enabled).apply()
    }

    init {
        // When the pairing key changes, previously verified peers must prove the new key again.
        scope.launch {
            pairingKeyStore.keyVersion.collect {
                verifiedAuthorities.clear()
                browserSessions.clear()
                nonceCache.clear()
                // Every peer must prove the new key again (pinned ones are re-added on announce/probe).
                peersMap.clear()
                _discoveredPeers.value = peersMap.values.toList()
            }
        }
    }

    private var lastNetworkWakeMs = 0L

    fun onNetworkAvailable() {
        val now = System.currentTimeMillis()
        if (now - lastNetworkWakeMs < 2500L) return
        lastNetworkWakeMs = now
        val port = serverSocket?.localPort ?: DEFAULT_PORT
        scope.launch {
            if (!_isRunning.value) return@launch
            val ip = getLocalIpAddress()
            if (!ip.isNullOrBlank()) {
                _serverUrl.value = "http://$ip:$port"
            }
            runCatching { scanArpNeighborsAndLocalPorts(port, includeSubnetSweep = true) }
            runCatching { gossipPeersAndAnnounce(port) }
            runCatching { syncAllPeersNow() }
        }
    }

    private val _activeChannel = MutableStateFlow("General")
    val activeChannel: StateFlow<String> = _activeChannel.asStateFlow()

    fun selectChannel(name: String) {
        _activeChannel.value = name.ifBlank { "General" }
    }

    private val inFlightMsgUids = ConcurrentHashMap.newKeySet<String>()

    private val seenMsgUids = Collections.synchronizedSet(object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            if (size >= 500) {
                val it = iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            return super.add(element)
        }
    })

    fun selectTargetPeer(peerId: String?) {
        _selectedTargetId.value = peerId
    }

    fun updateTransferProgress(transfer: ActiveTransfer) {
        transferMap[transfer.id] = transfer
        _activeTransfers.value = transferMap.values.toList()
    }

    fun finishTransfer(id: String) {
        transferMap.remove(id)
        _activeTransfers.value = transferMap.values.toList()
    }

    fun start(port: Int = DEFAULT_PORT) {
        if (!startingOrRunning.compareAndSet(false, true)) return
        val generation = serverGeneration.incrementAndGet()

        acceptJob = scope.launch {
            try {
                val ss = try {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Port $port busy, picking free OS port", e)
                    ServerSocket(0)
                }
                serverSocket = ss
                val actualPort = ss.localPort
                val ip = getLocalIpAddress() ?: "127.0.0.1"
                _serverUrl.value = "http://$ip:$actualPort"
                _isRunning.value = true
                acquireMulticastLock()
                registerNsdService(actualPort)
                startNsdDiscovery()
                startUdpBeacon(actualPort)
                startUdpListener(actualPort)
                startPeerPruner()
                startMeshGossipAndMaintenanceLoop(actualPort)
                Log.i(TAG, "SanDen Continuity Hub started at ${_serverUrl.value} ($localDeviceName / $localDeviceId)")

                startBackgroundHashing()
                while (!ss.isClosed) {
                    val client = ss.accept()
                    // SECURITY FIX (A-M2): bounded concurrency + socket timeouts.
                    if (activeClients.incrementAndGet() > MAX_CONCURRENT_CLIENTS) {
                        activeClients.decrementAndGet()
                        runCatching { client.close() }
                        continue
                    }
                    launch(clientDispatcher) {
                        try {
                            client.soTimeout = SOCKET_TIMEOUT_MS
                            handleClient(client)
                        } finally {
                            activeClients.decrementAndGet()
                        }
                    }
                }
            } catch (e: Exception) {
                if (_isRunning.value) {
                    Log.e(TAG, "Server error", e)
                }
            } finally {
                // BUG FIX: a quick stop()+start() must not let the old loop's clean-up mark the
                // new server as stopped.
                if (serverGeneration.get() == generation) {
                    _isRunning.value = false
                    startingOrRunning.set(false)
                    _connectedClients.value = 0
                    releaseMulticastLock()
                }
            }
        }
    }

    private val serverGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    fun stop() {
        serverGeneration.incrementAndGet()
        hashingJob?.cancel()
        hashingJob = null
        _isRunning.value = false
        startingOrRunning.set(false)
        unregisterNsdService()
        stopNsdDiscovery()
        udpBeaconJob?.cancel()
        udpBeaconJob = null
        udpListenerJob?.cancel()
        udpListenerJob = null
        peerPruneJob?.cancel()
        peerPruneJob = null
        meshMaintenanceJob?.cancel()
        meshMaintenanceJob = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { udpListenSocket?.close() }
        udpListenSocket = null
        releaseMulticastLock()
        wsClients.forEach { runCatching { it.close() } }
        wsClients.clear()
        _connectedClients.value = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        _serverUrl.value = ""
        Log.i(TAG, "SanDen Continuity Hub stopped")
    }

    private fun targetMeshPeers(): List<PeerDevice> {
        val selected = _selectedTargetId.value
        val peersWithUrl = _discoveredPeers.value.filter { it.url.startsWith("http") }
        return if (selected == null) {
            peersWithUrl
        } else {
            val picked = _discoveredPeers.value.firstOrNull { it.id == selected }
            if (picked != null && picked.url.startsWith("http")) listOf(picked) else emptyList()
        }
    }

    private fun computeSha256(file: File): String {
        if (!file.exists() || !file.isFile) return ""
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            BufferedInputStream(FileInputStream(file), 65536).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    private suspend fun findExistingFileByHash(sha256: String, excludePath: String = ""): File? {
        if (sha256.isBlank()) return null
        val vaultMatch = vaultFileDao.getBySha256(sha256)
        if (vaultMatch != null && vaultMatch.path != excludePath) {
            val f = File(vaultMatch.path)
            if (f.exists() && f.isFile) return f
        }
        val msgMatch = syncMessageDao.findByFileHash(sha256)
        if (msgMatch != null && msgMatch.filePath != excludePath) {
            val f = File(msgMatch.filePath)
            if (f.exists() && f.isFile) return f
        }
        // PERF FIX (A-M3): no more hashing the whole vault inside a request handler —
        // unhashed files are hashed by [startBackgroundHashing] in small batches.
        return null
    }

    private var hashingJob: Job? = null

    /** Hashes vault files that have no sha256 yet, a few at a time, off the request path. */
    private fun startBackgroundHashing() {
        if (hashingJob?.isActive == true) return
        hashingJob = scope.launch {
            delay(5_000)
            while (_isRunning.value) {
                val batch = runCatching { vaultFileDao.getUnhashedFiles(16) }.getOrDefault(emptyList())
                var progressed = false
                for (vf in batch) {
                    val f = File(vf.path)
                    val h = if (f.isFile) computeSha256(f) else ""
                    // Mark unreadable/missing files with a placeholder so they are not retried forever.
                    vaultFileDao.updateSha256(vf.id, h.ifBlank { "-" })
                    progressed = true
                }
                delay(if (progressed) 200 else 60_000)
            }
        }
    }

    private fun peerHasFileByHash(peerUrl: String, sha256: String): Boolean {
        if (sha256.isBlank()) return false
        return runCatching {
            val conn = (URL("$peerUrl/api/files/has?sha256=${URLEncoder.encode(sha256, "UTF-8")}").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2500
                requestMethod = "GET"
                signIfVerified(this)
            }
            if (conn.responseCode in 200..299) {
                val txt = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                JSONObject(txt).optBoolean("exists", false)
            } else {
                conn.disconnect()
                false
            }
        }.getOrDefault(false)
    }

    private fun pushFileLinkToPeer(
        peer: PeerDevice,
        channel: String,
        fileName: String,
        fileSize: Long,
        fileHash: String,
        mimeType: String,
        msgUid: String,
        targetPeerId: String
    ): Boolean {
        return runCatching {
            val payload = JSONObject().apply {
                put("channel", channel)
                put("sender", localDeviceName)
                put("originId", localDeviceId)
                put("targetPeerId", targetPeerId)
                put("msgUid", msgUid)
                put("fileName", fileName)
                put("fileSize", fileSize)
                put("fileHash", fileHash)
                put("mimeType", mimeType)
            }.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("${peer.url}/api/messages/link").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 5000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                signIfVerified(this)
            }
            conn.outputStream.use { it.write(payload) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        }.getOrDefault(false)
    }

    suspend fun syncAllPeersNow() = withContext(Dispatchers.IO) {
        val peers = _discoveredPeers.value.filter { it.url.startsWith("http") }
        if (peers.isEmpty()) return@withContext
        val sem = Semaphore(5)
        coroutineScope {
            peers.map { p ->
                async {
                    sem.withPermit {
                        syncFromPeer(p)
                    }
                }
            }.awaitAll()
        }
    }

    private val syncCursors = ConcurrentHashMap<String, Long>()
    private val syncRounds = ConcurrentHashMap<String, Int>()

    /**
     * PERF/BUG FIX (A-P1): pulls incrementally with a per-peer timestamp cursor and pages through
     * results. Before, every round pulled `since=0` with `LIMIT 500 ORDER BY timestamp ASC`, so it
     * re-downloaded the same oldest 500 messages forever and never saw anything newer.
     * Every 20th round is a full pull to catch messages relayed with older timestamps.
     */
    suspend fun syncFromPeer(peer: PeerDevice) = withContext(Dispatchers.IO) {
        if (!peer.url.startsWith("http")) return@withContext
        val round = syncRounds.merge(peer.id, 1, Int::plus) ?: 1
        var since = if (round % 20 == 1) 0L else (syncCursors[peer.id] ?: 0L)
        repeat(50) {
            val (count, maxTs) = syncPageFromPeer(peer, since) ?: return@withContext
            if (maxTs > 0) syncCursors[peer.id] = maxOf(0L, maxTs - 120_000L)
            if (count < 500 || maxTs <= since) return@withContext
            since = maxTs
        }
    }

    /** Returns (messages in page, newest timestamp in page) or null on failure. */
    private suspend fun syncPageFromPeer(peer: PeerDevice, since: Long): Pair<Int, Long>? {
        return runCatching {
            val conn = (URL("${peer.url}/api/sync/pull?since=$since&requesterId=${URLEncoder.encode(localDeviceId, "UTF-8")}")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 6000
                requestMethod = "GET"
                signIfVerified(this)
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return@runCatching null
            }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val root = JSONObject(body)
            val chArr = root.optJSONArray("channels")
            if (chArr != null) {
                for (i in 0 until chArr.length()) {
                    val ch = chArr.optString(i).trim()
                    if (ch.isNotEmpty()) syncMessageDao.insertChannel(SyncChannelEntity(name = ch))
                }
            }
            val msgArr = root.optJSONArray("messages") ?: return@runCatching Pair(0, 0L)
            val newlySynced = mutableListOf<SyncMessageEntity>()
            var maxTs = 0L
            for (i in 0 until msgArr.length()) {
                val obj = msgArr.optJSONObject(i) ?: continue
                maxTs = maxOf(maxTs, obj.optLong("timestamp", 0L))
                val msgUid = obj.optString("msgUid", "").trim()
                if (msgUid.isBlank()) continue
                if (seenMsgUids.contains(msgUid) || syncMessageDao.getByMsgUid(msgUid) != null) continue
                if (!inFlightMsgUids.add(msgUid)) continue
                try {
                    val ch = obj.optString("channel", "General").ifBlank { "General" }
                    val sender = obj.optString("sender", peer.name).ifBlank { peer.name }
                    val targetPeer = obj.optString("targetPeerId", "")
                    val storedScope = when {
                        targetPeer.equals(localDeviceId, ignoreCase = true) -> peer.id
                        targetPeer.isBlank() -> ""
                        else -> continue
                    }
                    val type = obj.optString("type", "TEXT")
                    val text = obj.optString("textContent", "")
                    val fileName = obj.optString("fileName", "")
                    val fileSize = obj.optLong("fileSize", 0L)
                    val fileHash = obj.optString("fileHash", "").lowercase()
                    val mime = PairingAuth.sanitizeMimeType(obj.optString("mimeType", ""))
                    val ts = obj.optLong("timestamp", System.currentTimeMillis())

                    var localPath = ""
                    if (type.equals("FILE", ignoreCase = true) && fileName.isNotBlank()) {
                        val existing = findExistingFileByHash(fileHash)
                        if (existing != null) {
                            localPath = existing.absolutePath
                        } else if (fileHash.isNotBlank()) {
                            localPath = downloadBlobFromPeer(peer.url, fileHash, fileName).orEmpty()
                        }
                        if (localPath.isBlank()) continue
                    }

                    if (syncMessageDao.getByMsgUid(msgUid) != null) continue
                    syncMessageDao.insertChannel(SyncChannelEntity(name = ch))
                    val entity = SyncMessageEntity(
                        msgUid = msgUid,
                        channel = ch,
                        sender = sender,
                        targetPeerId = storedScope,
                        type = type,
                        textContent = text,
                        fileName = if (localPath.isNotBlank()) File(localPath).name else fileName,
                        filePath = localPath,
                        fileSize = if (localPath.isNotBlank()) File(localPath).length() else fileSize,
                        fileHash = fileHash,
                        mimeType = mime,
                        timestamp = ts
                    )
                    val insertedId = syncMessageDao.insert(entity)
                    seenMsgUids.add(msgUid)
                    newlySynced.add(entity.copy(id = insertedId))
                } finally {
                    inFlightMsgUids.remove(msgUid)
                }
            }
            if (newlySynced.isNotEmpty()) {
                notifyIncomingMessages(newlySynced)
            }
            Pair(msgArr.length(), maxTs)
        }.getOrElse {
            Log.d(TAG, "Mesh sync with ${peer.name} skipped: ${it.message}")
            null
        }
    }

    private suspend fun downloadBlobFromPeer(peerUrl: String, sha256: String, fileName: String): String? {
        if (sha256.isBlank()) return null
        findExistingFileByHash(sha256)?.let { return it.absolutePath }
        return runCatching {
            val conn = (URL("$peerUrl/api/blob?sha256=${URLEncoder.encode(sha256, "UTF-8")}")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 300_000
                requestMethod = "GET"
                signIfVerified(this)
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            vaultRepository.ensureVaultReady()
            val vaultDir = File(vaultRepository.getActiveVaultPath()).also { it.mkdirs() }
            // SECURITY FIX (A-C3 / A-H5): sanitised name, .part file, hash verified before use.
            val safeName = SafeFileOperations.sanitizeFileName(fileName, "sync_${System.currentTimeMillis()}")
            val expectedLen = conn.contentLengthLong
            if (expectedLen > 0) {
                SafeFileOperations.ensureSufficientSpace(vaultDir, expectedLen + 16L * 1024 * 1024).getOrThrow()
            }
            val partFile = File(vaultDir, ".$safeName.${System.nanoTime()}.part")
            val md = MessageDigest.getInstance("SHA-256")
            var written = 0L
            try {
                conn.inputStream.use { inp ->
                    partFile.outputStream().buffered(BUFFER_SIZE).use { out ->
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val n = inp.read(buf)
                            if (n == -1) break
                            md.update(buf, 0, n)
                            out.write(buf, 0, n)
                            written += n
                            if (written > MAX_UPLOAD_BYTES) throw IllegalStateException("Blob too large")
                        }
                        out.flush()
                    }
                }
            } catch (e: Exception) {
                partFile.delete()
                throw e
            } finally {
                conn.disconnect()
            }
            val actualHash = md.digest().joinToString("") { "%02x".format(it) }
            if ((expectedLen >= 0 && written != expectedLen) || !actualHash.equals(sha256, ignoreCase = true)) {
                partFile.delete()
                Log.w(TAG, "Blob from peer failed verification; discarded")
                return null
            }
            val existing = findExistingFileByHash(actualHash)
            if (existing != null) {
                partFile.delete()
                return existing.absolutePath
            }
            val destFile = SafeFileOperations.resolveNameCollision(File(vaultDir, safeName))
            if (!partFile.renameTo(destFile)) {
                partFile.delete()
                return null
            }
            val dup = findExistingFileByHash(actualHash, excludePath = destFile.absolutePath)
            if (dup != null) {
                destFile.delete()
                return dup.absolutePath
            }
            vaultRepository.scanVault()
            vaultFileDao.getByPath(destFile.absolutePath)?.let { vaultFileDao.updateSha256(it.id, actualHash) }
            destFile.absolutePath
        }.getOrNull()
    }

    suspend fun addManualPeer(rawHostOrUrl: String): Result<PeerDevice> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = rawHostOrUrl.trim().removeSuffix("/")
            val rawUrl = when {
                clean.startsWith("http://") -> clean
                clean.startsWith("https://") -> throw IllegalArgumentException("Use the http:// LAN address shown on the device")
                clean.contains(":") -> "http://$clean"
                else -> "http://$clean:$DEFAULT_PORT"
            }
            // SECURITY FIX (A-H1): only private-LAN IPv4 literals; no host names, no paths.
            val parsed = URL(rawUrl)
            if (!PairingAuth.isAllowedPeerHost(parsed.host)) {
                throw IllegalArgumentException("Only local network IP addresses are allowed")
            }
            val targetUrl = "http://${parsed.host}:${if (parsed.port > 0) parsed.port else DEFAULT_PORT}"
            val challenge = PairingAuth.newChallenge()
            val conn = (URL("$targetUrl/api/info?challenge=$challenge").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                requestMethod = "GET"
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val info = JSONObject(body)
            val peerId = info.optString("deviceId").ifBlank { throw IllegalStateException("Not a SanDen device") }
            if (peerId == localDeviceId) throw IllegalStateException("Cannot add this same device")
            if (!PairingAuth.verifyProof(pairingKey(), challenge, peerId, info.optString("proof"))) {
                throw IllegalStateException("Pairing key mismatch — enter the same pairing key on both devices")
            }
            verifiedAuthorities.add(authorityOf(URL(targetUrl)))
            val peerName = info.optString("deviceName", targetUrl)
            val peerUri = URL(targetUrl)
            val devType = info.optString("deviceType", "ANDROID").ifBlank { "ANDROID" }
            val peer = PeerDevice(
                id = peerId,
                name = peerName,
                ip = peerUri.host,
                port = if (peerUri.port > 0) peerUri.port else DEFAULT_PORT,
                url = targetUrl,
                deviceType = devType,
                pinned = true,
                lastSeenMs = System.currentTimeMillis()
            )
            upsertPeer(peer)
            // Reverse announce so the other phone sees us immediately too
            val selfUrl = _serverUrl.value
            if (selfUrl.isNotEmpty()) {
                runCatching {
                    val selfUri = URL(selfUrl)
                    val announcePayload = JSONObject().apply {
                        put("deviceId", localDeviceId)
                        put("deviceName", localDeviceName)
                        put("ip", selfUri.host)
                        put("port", if (selfUri.port > 0) selfUri.port else DEFAULT_PORT)
                        put("url", selfUrl)
                        put("deviceType", "ANDROID")
                        put("pinned", true)
                    }.toString().toByteArray(Charsets.UTF_8)
                    val c2 = (URL("$targetUrl/api/peers/announce").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 2500
                        readTimeout = 2500
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        signIfVerified(this)
                    }
                    c2.outputStream.use { it.write(announcePayload) }
                    c2.responseCode
                    c2.disconnect()
                }
            }
            peer
        }
    }

    suspend fun sendPhoneMessage(text: String, type: String = "TEXT", channel: String = "General") =
        withContext(Dispatchers.IO) {
            val ch = channel.ifBlank { "General" }
            val msgUid = "${localDeviceId}_${UUID.randomUUID()}"
            seenMsgUids.add(msgUid)
            syncMessageDao.insertChannel(SyncChannelEntity(name = ch))

            val selectedTarget = _selectedTargetId.value
            val selectedPeer = selectedTarget?.let { tid -> _discoveredPeers.value.firstOrNull { it.id == tid } }
            val scopePeerId = selectedTarget.orEmpty()

            val entity = SyncMessageEntity(
                msgUid = msgUid,
                channel = ch,
                sender = "PHONE",
                targetPeerId = scopePeerId,
                type = type,
                textContent = text,
                timestamp = System.currentTimeMillis()
            )
            val id = syncMessageDao.insert(entity)
            val saved = entity.copy(id = id)

            // Only push over WebSocket to PC if broadcasting to All Group OR explicitly targeting a PC peer
            if (selectedPeer == null || selectedPeer.deviceType == "PC") {
                broadcastWebSocket(saved.toJson().toString())
            }
            // Push to target mesh peer(s)
            val peers = targetMeshPeers()
            for (peer in peers) {
                launch {
                    pushMessageToPeer(peer, ch, type, text, msgUid, scopePeerId)
                }
            }
        }

    suspend fun sendPhoneFile(
        filePath: String,
        fileName: String,
        fileSize: Long,
        mimeType: String,
        channel: String = "General"
    ) = withContext(Dispatchers.IO) {
        val ch = channel.ifBlank { "General" }
        val msgUid = "${localDeviceId}_${UUID.randomUUID()}"
        seenMsgUids.add(msgUid)
        syncMessageDao.insertChannel(SyncChannelEntity(name = ch))

        val file = File(filePath)
        var fileHash = if (fileSize <= 12L * 1024 * 1024) computeSha256(file) else ""
        if (fileHash.isNotBlank()) {
            vaultFileDao.getByPath(filePath)?.let { vaultFileDao.updateSha256(it.id, fileHash) }
        }

        val selectedTarget = _selectedTargetId.value
        val selectedPeer = selectedTarget?.let { tid -> _discoveredPeers.value.firstOrNull { it.id == tid } }
        val scopePeerId = selectedTarget.orEmpty()

        // Insert message bubble IMMEDIATELY so sender sees it in real time even before multi-GB hashing!
        val entity = SyncMessageEntity(
            msgUid = msgUid,
            channel = ch,
            sender = "PHONE",
            targetPeerId = scopePeerId,
            type = "FILE",
            fileName = fileName,
            filePath = filePath,
            fileSize = fileSize,
            fileHash = fileHash,
            mimeType = mimeType,
            timestamp = System.currentTimeMillis()
        )
        val id = syncMessageDao.insert(entity)

        if (fileHash.isBlank() && file.exists()) {
            fileHash = computeSha256(file)
            if (fileHash.isNotBlank()) {
                syncMessageDao.updateFileHash(id, fileHash)
                vaultFileDao.getByPath(filePath)?.let { vaultFileDao.updateSha256(it.id, fileHash) }
            }
        }

        val saved = entity.copy(id = id, fileHash = fileHash)
        if (selectedPeer == null || selectedPeer.deviceType == "PC") {
            broadcastWebSocket(saved.toJson().toString())
        }
        // Stream (or zero-byte link if peer already has SHA-256!) to target mesh peers
        val peers = targetMeshPeers()
        if (peers.isNotEmpty() && file.exists()) {
            for (peer in peers) {
                launch {
                    streamFileToPeer(peer, file, fileName, ch, msgUid, scopePeerId, fileHash, mimeType)
                }
            }
        }
    }

    private fun pushMessageToPeer(
        peer: PeerDevice,
        channel: String,
        type: String,
        text: String,
        msgUid: String,
        targetPeerId: String
    ) {
        runCatching {
            val payload = JSONObject().apply {
                put("channel", channel)
                put("sender", localDeviceName)
                put("originId", localDeviceId)
                put("targetPeerId", targetPeerId)
                put("msgUid", msgUid)
                put("type", type)
                put("textContent", text)
            }.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("${peer.url}/api/messages").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 6000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                signIfVerified(this)
            }
            conn.outputStream.use { it.write(payload) }
            val respCode = conn.responseCode
            conn.disconnect()
            Log.i(TAG, "Push message to ${peer.name} (${peer.url}) -> HTTP $respCode")
        }.onFailure {
            Log.w(TAG, "Push message to ${peer.name} (${peer.url}) failed: ${it.message}")
        }
    }

    private suspend fun streamFileToPeer(
        peer: PeerDevice,
        file: File,
        fileName: String,
        channel: String,
        msgUid: String,
        targetPeerId: String,
        fileHash: String = "",
        mimeType: String = "application/octet-stream"
    ) {
        val actualHash = fileHash.ifBlank { computeSha256(file) }
        if (actualHash.isNotBlank() && peerHasFileByHash(peer.url, actualHash)) {
            if (pushFileLinkToPeer(peer, channel, fileName, file.length(), actualHash, mimeType, msgUid, targetPeerId)) {
                Log.i(TAG, "Deduplicated file link to ${peer.name} ($fileName)")
                return
            }
        }
        val totalBytes = file.length()
        val txId = "p2p_tx_${peer.id}_${System.currentTimeMillis()}"
        updateTransferProgress(
            ActiveTransfer(
                id = txId,
                channel = channel,
                fileName = "${peer.name}: $fileName",
                direction = "SENDING",
                bytesTransferred = 0L,
                totalBytes = totalBytes
            )
        )
        try {
            val conn = (URL("${peer.url}/api/upload").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 300_000
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(totalBytes)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-File-Name", URLEncoder.encode(fileName, "UTF-8").replace("+", "%20"))
                setRequestProperty("X-Channel", URLEncoder.encode(channel, "UTF-8").replace("+", "%20"))
                setRequestProperty("X-Sender-Name", URLEncoder.encode(localDeviceName, "UTF-8").replace("+", "%20"))
                setRequestProperty("X-Origin-Id", localDeviceId)
                setRequestProperty("X-Target-Peer-Id", targetPeerId)
                setRequestProperty("X-Msg-Uid", msgUid)
                if (actualHash.isNotBlank()) setRequestProperty("X-File-Hash", actualHash)
                signIfVerified(this)
            }
            val buf = ByteArray(BUFFER_SIZE)
            var sent = 0L
            var lastEmit = 0L
            BufferedInputStream(FileInputStream(file), BUFFER_SIZE).use { fis ->
                conn.outputStream.use { out ->
                    while (true) {
                        val n = fis.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        sent += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 200L) {
                            lastEmit = now
                            updateTransferProgress(
                                ActiveTransfer(
                                    id = txId,
                                    channel = channel,
                                    fileName = "${peer.name}: $fileName",
                                    direction = "SENDING",
                                    bytesTransferred = sent,
                                    totalBytes = totalBytes
                                )
                            )
                        }
                    }
                    out.flush()
                }
            }
            conn.responseCode
            conn.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "Stream file to ${peer.name} failed: ${e.message}")
        } finally {
            finishTransfer(txId)
        }
    }

    // ── HTTP / WebSocket Request Handling ────────────────────────────────

    private suspend fun handleClient(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream(), BUFFER_SIZE)
            val output = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore("?")
            val query = rawTarget.substringAfter("?", "")

            val headers = mutableMapOf<String, String>()
            var headerBytes = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                headerBytes += line.length
                if (headerBytes > MAX_HEADER_TOTAL || headers.size > 100) {
                    sendJson(output, 431, "Request Header Fields Too Large", """{"error":"Headers too large"}""")
                    return
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            if (!isAllowedBrowserOrigin(headers["origin"], headers["host"])) {
                sendJson(output, 403, "Forbidden", """{"error":"Untrusted browser origin"}""")
                return
            }
            // SECURITY FIX (A-M1): DNS rebinding — Host must be an IP literal or localhost.
            if (!PairingAuth.isAcceptableHostHeader(headers["host"])) {
                sendJson(output, 403, "Forbidden", """{"error":"Invalid Host header"}""")
                return
            }

            // SECURITY FIX (A-C1): authentication is mandatory. Only the companion page shell,
            // the minimal /api/info (pairing proof) and the browser login are open.
            val auth = authenticate(method, path, headers, query)
            val isPublic = (method == "GET" && (path == "/" || path == "/api/info")) ||
                (method == "POST" && path == "/api/auth/session")
            if (auth == AuthLevel.NONE && !isPublic) {
                sendJson(output, 401, "Unauthorized", """{"error":"Pairing key required"}""")
                return
            }

            if (path == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                handleWebSocket(socket, input, output, headers)
                return
            }

            when {
                method == "GET" && path == "/" -> serveCompanionHtml(output)
                method == "GET" && path == "/api/info" -> serveInfo(output, auth != AuthLevel.NONE, queryParam(query, "challenge"))
                method == "POST" && path == "/api/auth/session" -> handleBrowserLogin(output, headers)
                method == "GET" && path == "/api/peers" -> servePeers(output)
                method == "POST" && path == "/api/peers/announce" -> handlePeerAnnounce(input, output, headers, socket.inetAddress)
                method == "GET" && path == "/api/channels" -> serveChannels(output)
                method == "POST" && path == "/api/channels" -> handleCreateChannel(input, output, headers)
                method == "GET" && path == "/api/messages" -> serveMessages(output, query)
                method == "POST" && path == "/api/messages" -> handlePostMessage(input, output, headers)
                method == "POST" && path == "/api/upload" -> handleUpload(input, output, headers, socket.inetAddress)
                method == "GET" && path == "/api/vault/files" -> serveVaultFiles(output)
                method == "GET" && path == "/api/vault/download" -> serveVaultDownload(output, query)
                method == "GET" && path == "/api/vault/thumbnail" -> serveVaultThumbnail(output, query)
                method == "GET" && path == "/api/messages/download" -> serveMessageDownload(output, query)
                method == "GET" && path == "/api/messages/thumbnail" -> serveMessageThumbnail(output, query)
                method == "GET" && path == "/api/files/has" -> serveHasFileByHash(output, query)
                method == "GET" && path == "/api/blob" -> serveBlobByHash(output, query)
                method == "GET" && path == "/api/sync/pull" -> serveSyncPull(output, query)
                method == "POST" && path == "/api/messages/link" -> handleMessageLink(input, output, headers)
                else -> sendJson(output, 404, "Not Found", """{"error":"Not found"}""")
            }
        } catch (e: Exception) {
            Log.d(TAG, "Client disconnected: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveCompanionHtml(output: OutputStream) {
        val bytes = context.assets.open("companion.html").use { it.readBytes() }
        writeResponse(output, 200, "OK", "text/html; charset=utf-8", bytes)
    }

    private fun readBatteryPercent(): Int {
        return runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
        }.getOrDefault(-1)
    }

    /**
     * FIX (A-L3 / A-P3): unauthenticated callers only get what pairing needs (id, name,
     * type and the HMAC proof). Stats use one aggregate query instead of loading the table.
     */
    private suspend fun serveInfo(output: OutputStream, authed: Boolean, challenge: String) {
        val json = JSONObject().apply {
            put("deviceId", localDeviceId)
            put("deviceName", localDeviceName)
            put("deviceType", "ANDROID")
            put("authRequired", true)
            put("authProtocol", 1)
            if (PairingAuth.isValidChallenge(challenge)) {
                put("proof", PairingAuth.computeProof(pairingKey(), challenge, localDeviceId))
            }
            if (authed) {
                val stats = runCatching { vaultFileDao.getVaultStats() }.getOrNull()
                val stat = runCatching { StatFs(Environment.getExternalStorageDirectory().absolutePath) }.getOrNull()
                put("url", _serverUrl.value)
                put("vaultMode", vaultRepository.getStorageMode().name)
                put("batteryPct", readBatteryPercent())
                put("vaultUsedBytes", stats?.totalSize ?: 0L)
                put("vaultFileCount", stats?.count ?: 0)
                put("storageTotalBytes", stat?.totalBytes ?: 0L)
                put("storageFreeBytes", stat?.availableBytes ?: 0L)
            }
        }.toString()
        sendJson(output, 200, "OK", json)
    }

    /** Browser companion login: raw key in a header → short-lived session token (A-B5 / A-L5). */
    private fun handleBrowserLogin(output: OutputStream, headers: Map<String, String>) {
        if (!PairingAuth.keysMatch(pairingKey(), headers["x-sanden-key"])) {
            Thread.sleep(400) // slow down guessing
            sendJson(output, 401, "Unauthorized", """{"error":"Wrong pairing key"}""")
            return
        }
        val now = System.currentTimeMillis()
        browserSessions.entries.removeIf { it.value < now }
        if (browserSessions.size > 32) browserSessions.clear()
        val token = PairingAuth.newNonce() + PairingAuth.newNonce()
        browserSessions[token] = now + SESSION_TTL_MS
        sendJson(output, 200, "OK", JSONObject().put("token", token).put("expiresMs", now + SESSION_TTL_MS).toString())
    }

    private fun servePeers(output: OutputStream) {
        val arr = JSONArray()
        for (p in _discoveredPeers.value) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("ip", p.ip)
                put("port", p.port)
                put("url", p.url)
                put("deviceType", p.deviceType)
                put("lastSeenMs", p.lastSeenMs)
            })
        }
        sendJson(output, 200, "OK", arr.toString())
    }

    private suspend fun handlePeerAnnounce(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        remoteAddr: java.net.InetAddress?
    ) {
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0 || length > 32_000) {
            sendJson(output, 400, "Bad Request", """{"error":"Invalid body"}""")
            return
        }
        val bodyBytes = readExactBytes(input, length)
        val obj = JSONObject(String(bodyBytes, Charsets.UTF_8))
        val id = obj.optString("deviceId").ifBlank { obj.optString("id") }
        val name = obj.optString("deviceName").ifBlank {
            obj.optString("name").ifBlank { peersMap[obj.optString("deviceId")]?.name ?: "SanDen Peer" }
        }
        val ip = obj.optString("ip", "")
        val rawPort = obj.optInt("port", DEFAULT_PORT)
        val port = if (rawPort in 1..65535) rawPort else DEFAULT_PORT
        val rawUrl = obj.optString("url", "")
        val parsedPort = runCatching { URL(rawUrl).port }.getOrDefault(-1)
        val url = if (rawUrl.startsWith("http") && parsedPort > 0) {
            rawUrl.removeSuffix("/")
        } else if (ip.isNotBlank()) {
            "http://$ip:$port"
        } else {
            ""
        }
        val deviceType = obj.optString("deviceType", "ANDROID")
        val pinned = obj.optBoolean("pinned", false)
        // SECURITY FIX (A-H1 / A-H2): an announce may only register the sender itself — the URL
        // host must be the socket's remote IP (or loopback for ADB reverse), on a private range.
        val remoteIp = remoteAddr?.hostAddress.orEmpty()
        val urlHost = runCatching { URL(url).host }.getOrDefault("")
        val hostOk = url.isNotBlank() &&
            PairingAuth.isAllowedPeerHost(urlHost) &&
            (urlHost == remoteIp || remoteAddr?.isLoopbackAddress == true)
        if (!hostOk) {
            sendJson(output, 400, "Bad Request", """{"error":"Announced URL must point to the sender"}""")
            return
        }
        if (id.isNotBlank() && id != localDeviceId && url.isNotBlank()) {
            // The caller is already authenticated; remember the authority as verified.
            verifiedAuthorities.add(authorityOf(URL(url)))
            upsertPeer(
                PeerDevice(
                    id = id,
                    name = name,
                    ip = ip,
                    port = port,
                    url = url,
                    deviceType = deviceType,
                    pinned = pinned,
                    lastSeenMs = System.currentTimeMillis()
                )
            )
        }
        sendJson(output, 200, "OK", JSONObject().put("status", "ok").put("deviceId", localDeviceId).toString())
    }

    private suspend fun serveChannels(output: OutputStream) {
        syncMessageDao.insertChannel(SyncChannelEntity(name = "General", createdAt = 0L))
        val channels = syncMessageDao.getChannels()
        val arr = JSONArray()
        for (c in channels) arr.put(c.name)
        sendJson(output, 200, "OK", arr.toString())
    }

    private suspend fun handleCreateChannel(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0 || length > 10_000) {
            sendJson(output, 400, "Bad Request", """{"error":"Invalid body"}""")
            return
        }
        val bodyBytes = readExactBytes(input, length)
        val obj = JSONObject(String(bodyBytes, Charsets.UTF_8))
        val name = obj.optString("name", "").trim().take(40)
        if (name.isEmpty()) {
            sendJson(output, 400, "Bad Request", """{"error":"Empty channel name"}""")
            return
        }
        syncMessageDao.insertChannel(SyncChannelEntity(name = name))
        sendJson(output, 200, "OK", JSONObject().put("name", name).toString())
    }

    private suspend fun serveMessages(output: OutputStream, query: String) {
        val params = query.split("&")
        val rawChannel = params
            .firstOrNull { it.startsWith("channel=") }
            ?.substringAfter("channel=")
        val channel = rawChannel?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }?.ifBlank { "General" } ?: "General"

        val rawRequester = params
            .firstOrNull { it.startsWith("requesterId=") }
            ?.substringAfter("requesterId=")
        val requesterId = rawRequester?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }.orEmpty()

        val list = syncMessageDao.getRecentByChannelForRequester(channel, requesterId, 100).reversed()
        val arr = JSONArray()
        for (m in list) arr.put(m.toJson())
        sendJson(output, 200, "OK", arr.toString())
    }

    private suspend fun handlePostMessage(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0 || length > 2_000_000) {
            sendJson(output, 400, "Bad Request", """{"error":"Invalid body"}""")
            return
        }
        val bodyBytes = readExactBytes(input, length)
        val obj = JSONObject(String(bodyBytes, Charsets.UTF_8))
        val msgUid = obj.optString("msgUid", "").trim()
        if (msgUid.isNotBlank()) {
            syncMessageDao.getByMsgUid(msgUid)?.let { existing ->
                sendJson(output, 200, "OK", existing.toJson().toString())
                return
            }
            if (seenMsgUids.contains(msgUid) || !inFlightMsgUids.add(msgUid)) {
                sendJson(output, 200, "OK", """{"status":"duplicate_ignored"}""")
                return
            }
        }
        try {
            val channel = obj.optString("channel", "General").ifBlank { "General" }
            val sender = obj.optString("sender", "LAPTOP").ifBlank { "LAPTOP" }
            val originId = obj.optString("originId", "")
            val reqTarget = obj.optString("targetPeerId", "")
            if (reqTarget.isNotBlank() && !reqTarget.equals(localDeviceId, ignoreCase = true)) {
                sendJson(output, 200, "OK", """{"status":"ignored_other_target"}""")
                return
            }
            val type = obj.optString("type", "TEXT")
            val text = obj.optString("textContent", "")
            val effectiveUid = msgUid.ifBlank { "${localDeviceId}_${UUID.randomUUID()}" }

            val storedScope = resolveIncomingScope(reqTarget, originId, sender)

            syncMessageDao.insertChannel(SyncChannelEntity(name = channel))
            val entity = SyncMessageEntity(
                msgUid = effectiveUid,
                channel = channel,
                sender = sender,
                targetPeerId = storedScope,
                type = type,
                textContent = text,
                timestamp = System.currentTimeMillis()
            )
            val id = syncMessageDao.insert(entity)
            seenMsgUids.add(effectiveUid)
            val saved = entity.copy(id = id)

            if (sender != "PHONE" && sender != localDeviceName && type == "CLIPBOARD" && text.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SanDen Sync", text))
                    }
                }
            }

            if (shouldBroadcastWebSocket(storedScope, originId, reqTarget)) {
                broadcastWebSocket(saved.toJson().toString())
            }
            notifyIncomingMessage(saved)
            sendJson(output, 200, "OK", saved.toJson().toString())
        } finally {
            if (msgUid.isNotBlank()) inFlightMsgUids.remove(msgUid)
        }
    }

    private fun resolveIncomingScope(reqTarget: String, originId: String, sender: String): String {
        if (reqTarget.isBlank()) return ""
        if (originId.isNotBlank() && !originId.equals(localDeviceId, ignoreCase = true)) return originId
        if (sender.isNotBlank()) {
            peersMap.values.firstOrNull { it.name.equals(sender, ignoreCase = true) }?.id?.let { return it }
            return sender
        }
        return reqTarget
    }

    private fun shouldBroadcastWebSocket(storedScope: String, originId: String, reqTarget: String): Boolean {
        if (storedScope.isBlank()) return true
        return originId.startsWith("pc_", ignoreCase = true) || reqTarget.startsWith("pc_", ignoreCase = true)
    }

    private suspend fun handleUpload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        @Suppress("UNUSED_PARAMETER") remoteAddr: java.net.InetAddress?
    ) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        // SECURITY FIX (A-H5): Content-Length is mandatory and capped.
        if (contentLength < 0) {
            sendJson(output, 411, "Length Required", """{"error":"Content-Length required"}""")
            return
        }
        if (contentLength > MAX_UPLOAD_BYTES) {
            sendJson(output, 413, "Payload Too Large", """{"error":"File too large"}""")
            return
        }
        val rawName = headers["x-file-name"] ?: "laptop_${System.currentTimeMillis()}"
        // SECURITY FIX (A-C3): sanitised single path segment.
        val fileName = SafeFileOperations.sanitizeFileName(
            runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName),
            "laptop_${System.currentTimeMillis()}"
        )

        val rawSender = headers["x-sender-name"] ?: "LAPTOP"
        val senderName = runCatching { URLDecoder.decode(rawSender, "UTF-8") }.getOrDefault(rawSender)
            .ifBlank { "LAPTOP" }
        val originId = headers["x-origin-id"] ?: ""
        val reqTarget = headers["x-target-peer-id"] ?: ""
        val msgUid = (headers["x-msg-uid"] ?: "").trim()
        val headerHash = (headers["x-file-hash"] ?: "").trim().lowercase()
        val effectiveUid = msgUid.ifBlank { "${localDeviceId}_${UUID.randomUUID()}" }

        if (reqTarget.isNotBlank() && !reqTarget.equals(localDeviceId, ignoreCase = true)) {
            drainInput(input, contentLength)
            sendJson(output, 200, "OK", """{"status":"ignored_other_target"}""")
            return
        }

        if (msgUid.isNotBlank()) {
            val existingMsg = syncMessageDao.getByMsgUid(msgUid)
            if (existingMsg != null) {
                drainInput(input, contentLength)
                sendJson(output, 200, "OK", existingMsg.toJson().toString())
                return
            }
            if (!inFlightMsgUids.add(msgUid)) {
                drainInput(input, contentLength)
                sendJson(output, 200, "OK", """{"status":"in_flight_duplicate"}""")
                return
            }
        }

        try {
            // Fast zero-duplicate short-circuit if peer sent matching SHA-256 already present on disk
            val preExisting = if (headerHash.isNotBlank()) findExistingFileByHash(headerHash) else null
            if (preExisting != null) {
                drainInput(input, contentLength)
                val rawChannelFast = headers["x-channel"] ?: "General"
                val chFast = runCatching { URLDecoder.decode(rawChannelFast, "UTF-8") }.getOrDefault(rawChannelFast).ifBlank { "General" }
                val scopeFast = resolveIncomingScope(reqTarget, originId, senderName)
                val mimeFast = CategoryDetector.detectMimeType(preExisting.name) ?: "application/octet-stream"
                syncMessageDao.insertChannel(SyncChannelEntity(name = chFast))
                val entFast = SyncMessageEntity(
                    msgUid = effectiveUid,
                    channel = chFast,
                    sender = senderName,
                    targetPeerId = scopeFast,
                    type = "FILE",
                    fileName = preExisting.name,
                    filePath = preExisting.absolutePath,
                    fileSize = preExisting.length(),
                    fileHash = headerHash,
                    mimeType = mimeFast,
                    timestamp = System.currentTimeMillis()
                )
                val idFast = syncMessageDao.insert(entFast)
                seenMsgUids.add(effectiveUid)
                val savedFast = entFast.copy(id = idFast)
                if (shouldBroadcastWebSocket(scopeFast, originId, reqTarget)) broadcastWebSocket(savedFast.toJson().toString())
                notifyIncomingMessage(savedFast)
                sendJson(output, 200, "OK", savedFast.toJson().toString())
                return
            }

        vaultRepository.ensureVaultReady()
        val vaultDir = File(vaultRepository.getActiveVaultPath()).also { it.mkdirs() }
        // SECURITY FIX (A-H5): stream into a hidden .part file; only rename after full verify.
        val partFile = File(vaultDir, ".$fileName.${System.nanoTime()}.part")
        var destFile = SafeFileOperations.resolveNameCollision(File(vaultDir, fileName))

        if (contentLength > 0) {
            SafeFileOperations.ensureSufficientSpace(vaultDir, contentLength + 16L * 1024 * 1024)
                .onFailure {
                    sendJson(output, 507, "Insufficient Storage", """{"error":"Low storage"}""")
                    return
                }
        }

        val rawChannel = headers["x-channel"] ?: "General"
        val channel = runCatching { URLDecoder.decode(rawChannel, "UTF-8") }.getOrDefault(rawChannel)
            .ifBlank { "General" }
        syncMessageDao.insertChannel(SyncChannelEntity(name = channel))

        val transferId = "rx_${System.currentTimeMillis()}_${fileName.hashCode()}"
        updateTransferProgress(
            ActiveTransfer(
                id = transferId,
                channel = channel,
                fileName = "${if (senderName == "LAPTOP") "PC" else senderName}: ${destFile.name}",
                direction = "RECEIVING",
                bytesTransferred = 0L,
                totalBytes = contentLength
            )
        )

        var copied = 0L
        var lastEmitMs = 0L
        val md = MessageDigest.getInstance("SHA-256")
        try {
            partFile.outputStream().buffered(BUFFER_SIZE).use { fileOut ->
                val buf = ByteArray(BUFFER_SIZE)
                if (contentLength >= 0) {
                    var remaining = contentLength
                    while (remaining > 0) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = input.read(buf, 0, toRead)
                        if (n == -1) break
                        md.update(buf, 0, n)
                        fileOut.write(buf, 0, n)
                        copied += n
                        remaining -= n
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 200L) {
                            lastEmitMs = now
                            updateTransferProgress(
                                ActiveTransfer(
                                    transferId,
                                    channel,
                                    "${if (senderName == "LAPTOP") "PC" else senderName}: ${destFile.name}",
                                    "RECEIVING",
                                    copied,
                                    contentLength
                                )
                            )
                        }
                    }
                } else {
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        md.update(buf, 0, n)
                        fileOut.write(buf, 0, n)
                        copied += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 200L) {
                            lastEmitMs = now
                            updateTransferProgress(
                                ActiveTransfer(
                                    transferId,
                                    channel,
                                    "${if (senderName == "LAPTOP") "PC" else senderName}: ${destFile.name}",
                                    "RECEIVING",
                                    copied,
                                    -1L
                                )
                            )
                        }
                    }
                }
                fileOut.flush()
            }
        } catch (e: Exception) {
            partFile.delete()
            throw e
        } finally {
            finishTransfer(transferId)
        }

        val actualHash = md.digest().joinToString("") { "%02x".format(it) }
        if (copied != contentLength) {
            partFile.delete()
            sendJson(output, 400, "Bad Request", """{"error":"Upload truncated"}""")
            return
        }
        if (headerHash.isNotBlank() && !headerHash.equals(actualHash, ignoreCase = true)) {
            partFile.delete()
            sendJson(output, 422, "Unprocessable Entity", """{"error":"SHA-256 mismatch"}""")
            return
        }
        val existingDup = findExistingFileByHash(actualHash)
        val finalFile = if (existingDup != null) {
            partFile.delete()
            existingDup
        } else {
            destFile = SafeFileOperations.resolveNameCollision(destFile)
            if (!partFile.renameTo(destFile)) {
                partFile.delete()
                sendJson(output, 500, "Internal Server Error", """{"error":"Could not store file"}""")
                return
            }
            destFile
        }

        val mime = CategoryDetector.detectMimeType(finalFile.name) ?: "application/octet-stream"
        val storedScope = resolveIncomingScope(reqTarget, originId, senderName)
        val entity = SyncMessageEntity(
            msgUid = effectiveUid,
            channel = channel,
            sender = senderName,
            targetPeerId = storedScope,
            type = "FILE",
            fileName = finalFile.name,
            filePath = finalFile.absolutePath,
            fileSize = finalFile.length(),
            fileHash = actualHash,
            mimeType = mime,
            timestamp = System.currentTimeMillis()
        )
        val id = syncMessageDao.insert(entity)
        seenMsgUids.add(effectiveUid)
        val saved = entity.copy(id = id)
        if (shouldBroadcastWebSocket(storedScope, originId, reqTarget)) {
            broadcastWebSocket(saved.toJson().toString())
        }
        notifyIncomingMessage(saved)
        sendJson(output, 200, "OK", saved.toJson().toString())

        // Index Vault asynchronously so chat message & HTTP 200 return in <5ms even on 200+ file vaults
        scope.launch {
            runCatching {
                vaultRepository.scanVault()
                if (existingDup == null) {
                    vaultFileDao.getByPath(finalFile.absolutePath)?.let { vaultFileDao.updateSha256(it.id, actualHash) }
                }
            }
        }
        } finally {
            if (msgUid.isNotBlank()) inFlightMsgUids.remove(msgUid)
        }
    }

    private fun drainInput(input: InputStream, contentLength: Long) {
        if (contentLength <= 0L) return
        val buf = ByteArray(BUFFER_SIZE)
        var rem = contentLength
        while (rem > 0L) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (r == -1) break
            rem -= r
        }
    }

    private suspend fun serveHasFileByHash(output: OutputStream, query: String) {
        val sha = query.split("&").firstOrNull { it.startsWith("sha256=") }
            ?.substringAfter("sha256=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.trim()?.lowercase().orEmpty()
        val f = findExistingFileByHash(sha)
        val obj = JSONObject().apply {
            put("exists", f != null)
            if (f != null) {
                put("fileName", f.name)
                put("fileSize", f.length())
                put("sha256", sha)
            }
        }
        sendJson(output, 200, "OK", obj.toString())
    }

    private suspend fun serveBlobByHash(output: OutputStream, query: String) {
        val sha = query.split("&").firstOrNull { it.startsWith("sha256=") }
            ?.substringAfter("sha256=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.trim()?.lowercase().orEmpty()
        val file = findExistingFileByHash(sha)
        if (file == null || !file.exists() || !file.isFile) {
            sendJson(output, 404, "Not Found", """{"error":"Blob not found"}""")
            return
        }
        val mime = CategoryDetector.detectMimeType(file.name) ?: "application/octet-stream"
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${safeContentType(mime)}\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"${sanitizeFilenameHeader(file.name)}\"\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        file.inputStream().buffered(BUFFER_SIZE).use { inp ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = inp.read(buf)
                if (n == -1) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    private suspend fun serveSyncPull(output: OutputStream, query: String) {
        val params = query.split("&")
        val since = params.firstOrNull { it.startsWith("since=") }
            ?.substringAfter("since=")?.toLongOrNull() ?: 0L
        val requesterId = params.firstOrNull { it.startsWith("requesterId=") }
            ?.substringAfter("requesterId=")
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            .orEmpty()

        syncMessageDao.insertChannel(SyncChannelEntity(name = "General", createdAt = 0L))
        val chArr = JSONArray().apply {
            for (c in syncMessageDao.getChannels()) put(c.name)
        }
        val msgArr = JSONArray().apply {
            for (m in syncMessageDao.getMessagesSinceForRequester(since, requesterId, 500)) put(m.toJson())
        }
        val resp = JSONObject().apply {
            put("deviceId", localDeviceId)
            put("deviceName", localDeviceName)
            put("serverTimeMs", System.currentTimeMillis())
            put("channels", chArr)
            put("messages", msgArr)
        }
        sendJson(output, 200, "OK", resp.toString())
    }

    private suspend fun handleMessageLink(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0 || length > 64_000) {
            sendJson(output, 400, "Bad Request", """{"error":"Invalid body"}""")
            return
        }
        val obj = JSONObject(String(readExactBytes(input, length), Charsets.UTF_8))
        val msgUid = obj.optString("msgUid", "").trim()
        if (msgUid.isNotBlank()) {
            syncMessageDao.getByMsgUid(msgUid)?.let { existing ->
                sendJson(output, 200, "OK", existing.toJson().toString())
                return
            }
            if (!inFlightMsgUids.add(msgUid)) {
                sendJson(output, 200, "OK", """{"status":"in_flight_duplicate"}""")
                return
            }
        }
        try {
            val sha = obj.optString("fileHash", "").trim().lowercase()
            val existingFile = findExistingFileByHash(sha)
            if (existingFile == null) {
                sendJson(output, 404, "Not Found", """{"error":"Blob missing"}""")
                return
            }
            val ch = obj.optString("channel", "General").ifBlank { "General" }
            val sender = obj.optString("sender", "LAPTOP").ifBlank { "LAPTOP" }
            val originId = obj.optString("originId", "")
            val reqTarget = obj.optString("targetPeerId", "")
            if (reqTarget.isNotBlank() && !reqTarget.equals(localDeviceId, ignoreCase = true)) {
                sendJson(output, 200, "OK", """{"status":"ignored_other_target"}""")
                return
            }
            val mime = PairingAuth.sanitizeMimeType(obj.optString("mimeType", "")).ifBlank {
                CategoryDetector.detectMimeType(existingFile.name) ?: "application/octet-stream"
            }
            val storedScope = resolveIncomingScope(reqTarget, originId, sender)
            val effectiveLinkUid = msgUid.ifBlank { "${localDeviceId}_${UUID.randomUUID()}" }
            syncMessageDao.insertChannel(SyncChannelEntity(name = ch))
            val entity = SyncMessageEntity(
                msgUid = effectiveLinkUid,
                channel = ch,
                sender = sender,
                targetPeerId = storedScope,
                type = "FILE",
                fileName = existingFile.name,
                filePath = existingFile.absolutePath,
                fileSize = existingFile.length(),
                fileHash = sha,
                mimeType = mime,
                timestamp = System.currentTimeMillis()
            )
            val id = syncMessageDao.insert(entity)
            seenMsgUids.add(effectiveLinkUid)
            val saved = entity.copy(id = id)
            if (shouldBroadcastWebSocket(storedScope, originId, reqTarget)) broadcastWebSocket(saved.toJson().toString())
            notifyIncomingMessage(saved)
            sendJson(output, 200, "OK", saved.toJson().toString())
        } finally {
            if (msgUid.isNotBlank()) inFlightMsgUids.remove(msgUid)
        }
    }

    private suspend fun serveVaultFiles(output: OutputStream) {
        val files = vaultFileDao.getAll()
        val arr = JSONArray()
        for (f in files) {
            arr.put(JSONObject().apply {
                put("id", f.id)
                put("name", f.name)
                put("size", f.size)
                put("category", f.category.name)
                put("isDirectory", f.isDirectory)
                put("lastModified", f.lastModified)
            })
        }
        sendJson(output, 200, "OK", arr.toString())
    }

    private suspend fun serveVaultDownload(output: OutputStream, query: String) {
        val idParam = query.split("&")
            .firstOrNull { it.startsWith("id=") }
            ?.substringAfter("id=")
            ?.toLongOrNull()
        val entity = idParam?.let { vaultFileDao.getById(it) }
        val file = entity?.let { File(it.path) }

        if (entity == null || file == null || !file.exists() || file.isDirectory) {
            sendJson(output, 404, "Not Found", """{"error":"File not found"}""")
            return
        }

        val mime = entity.mimeType ?: "application/octet-stream"
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${safeContentType(mime)}\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"${sanitizeFilenameHeader(file.name)}\"\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    private suspend fun serveVaultThumbnail(output: OutputStream, query: String) {
        val idParam = query.split("&")
            .firstOrNull { it.startsWith("id=") }
            ?.substringAfter("id=")
            ?.toLongOrNull()
        val entity = idParam?.let { vaultFileDao.getById(it) }
        val file = entity?.let { File(it.path) }
        if (entity == null || file == null || !file.exists() || file.isDirectory) {
            sendJson(output, 404, "Not Found", """{"error":"File not found"}""")
            return
        }
        serveMediaThumbnailFile(output, file, entity.mimeType ?: "", "vault_${entity.id}_${file.lastModified()}")
    }

    private suspend fun serveMessageThumbnail(output: OutputStream, query: String) {
        val idParam = query.split("&")
            .firstOrNull { it.startsWith("id=") }
            ?.substringAfter("id=")
            ?.toLongOrNull()
        val msg = idParam?.let { syncMessageDao.getById(it) }
        val file = msg?.filePath?.takeIf { it.isNotBlank() }?.let { File(it) }
        if (msg == null || file == null || !file.exists() || file.isDirectory) {
            sendJson(output, 404, "Not Found", """{"error":"File not found"}""")
            return
        }
        serveMediaThumbnailFile(output, file, msg.mimeType, "msg_${msg.id}_${file.lastModified()}")
    }

    private val thumbTrimCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** FIX (A-B9): the thumbnail cache was unbounded; keep it under [THUMB_CACHE_MAX_BYTES] (LRU by mtime). */
    private fun trimThumbCache(dir: File) {
        if (thumbTrimCounter.incrementAndGet() % 25 != 0) return
        runCatching {
            val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
            var total = files.sumOf { it.length() }
            for (f in files) {
                if (total <= THUMB_CACHE_MAX_BYTES) break
                total -= f.length()
                f.delete()
            }
        }
    }

    private fun serveMediaThumbnailFile(output: OutputStream, file: File, mimeType: String, cacheKey: String) {
        val ext = file.extension.lowercase()
        val lowerMime = mimeType.lowercase()
        val isVideo = lowerMime.startsWith("video/") || ext in setOf("mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v")
        val isImage = lowerMime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
        if (!isVideo && !isImage) {
            sendJson(output, 404, "Not Found", """{"error":"Not media"}""")
            return
        }

        val thumbDir = File(context.cacheDir, "hub_thumbs").apply { mkdirs() }
        val cachedJpg = File(thumbDir, "${cacheKey}.jpg")
        val cachedMeta = File(thumbDir, "${cacheKey}.dur")

        var durationMs = cachedMeta.takeIf { it.exists() }?.readText()?.toLongOrNull() ?: -1L
        var jpgBytes: ByteArray? = cachedJpg.takeIf { it.exists() && it.length() > 0 }?.readBytes()

        if (jpgBytes == null) {
            if (isVideo) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: -1L
                    val rawBmp = retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(0L)
                    if (rawBmp != null) {
                        val scaled = scaleBitmapToMaxWidth(rawBmp, 540)
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        jpgBytes = baos.toByteArray()
                        if (scaled != rawBmp) scaled.recycle()
                        rawBmp.recycle()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Video thumb extract failed for ${file.name}: ${e.message}")
                } finally {
                    runCatching { retriever.release() }
                }
            } else {
                try {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                    var sample = 1
                    while (maxOf(opts.outWidth, opts.outHeight) / sample > 1280) sample *= 2
                    val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = BitmapFactory.decodeFile(file.absolutePath, decOpts)
                    if (bmp != null) {
                        val scaled = scaleBitmapToMaxWidth(bmp, 540)
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        jpgBytes = baos.toByteArray()
                        if (scaled != bmp) scaled.recycle()
                        bmp.recycle()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Image thumb extract failed for ${file.name}: ${e.message}")
                }
            }

            if (jpgBytes != null && jpgBytes.isNotEmpty()) {
                runCatching {
                    cachedJpg.writeBytes(jpgBytes)
                    if (durationMs >= 0) cachedMeta.writeText(durationMs.toString())
                }
                trimThumbCache(thumbDir)
            }
        }

        if (jpgBytes == null || jpgBytes.isEmpty()) {
            sendJson(output, 404, "Not Found", """{"error":"Thumbnail unavailable"}""")
            return
        }

        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: ${jpgBytes.size}\r\n")
            if (durationMs >= 0) append("X-Video-Duration-Ms: $durationMs\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(jpgBytes)
        output.flush()
    }

    private fun scaleBitmapToMaxWidth(src: Bitmap, maxW: Int): Bitmap {
        if (src.width <= maxW || src.width <= 0) return src
        val ratio = maxW.toFloat() / src.width.toFloat()
        val targetH = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, maxW, targetH, true)
    }

    private suspend fun serveMessageDownload(output: OutputStream, query: String) {
        val idParam = query.split("&")
            .firstOrNull { it.startsWith("id=") }
            ?.substringAfter("id=")
            ?.toLongOrNull()
        val msg = idParam?.let { syncMessageDao.getById(it) }
        val file = msg?.filePath?.takeIf { it.isNotBlank() }?.let { File(it) }

        if (msg == null || file == null || !file.exists() || file.isDirectory) {
            sendJson(output, 404, "Not Found", """{"error":"File not found"}""")
            return
        }

        val mime = msg.mimeType.ifBlank { "application/octet-stream" }
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${safeContentType(mime)}\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"${sanitizeFilenameHeader(file.name)}\"\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    // ── RFC 6455 WebSocket Support ───────────────────────────────────────

    private fun handleWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        val key = headers["sec-websocket-key"] ?: return
        if (wsClients.size >= MAX_WS_CLIENTS) {
            sendJson(output, 503, "Service Unavailable", """{"error":"Too many live connections"}""")
            return
        }
        val accept = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP
        )
        val handshake = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: $accept\r\n\r\n")
        }
        output.write(handshake.toByteArray(Charsets.UTF_8))
        output.flush()

        wsClients.add(output)
        _connectedClients.value = wsClients.size
        // An idle socket for 10 minutes is dropped instead of living forever.
        socket.soTimeout = 10 * 60 * 1000

        try {
            // Keep reading frames until client disconnects
            while (!socket.isClosed && _isRunning.value) {
                val b0 = input.read()
                if (b0 == -1) break
                val opcode = b0 and 0x0F
                if (opcode == 0x8) break // Close frame

                val b1 = input.read()
                if (b1 == -1) break
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val hi = input.read()
                    val lo = input.read()
                    if (hi == -1 || lo == -1) break
                    len = ((hi shl 8) or lo).toLong()
                } else if (len == 127L) {
                    var l = 0L
                    for (i in 0 until 8) {
                        val v = input.read()
                        if (v == -1) return
                        l = (l shl 8) or v.toLong()
                    }
                    len = l
                }
                if (len < 0 || len > 1_048_576L) break
                if (masked) {
                    val mask = ByteArray(4)
                    if (readFully(input, mask) < 4) break
                }
                // Drain payload (control / ping)
                var skip = len
                val tmp = ByteArray(1024)
                while (skip > 0) {
                    val r = input.read(tmp, 0, minOf(tmp.size.toLong(), skip).toInt())
                    if (r == -1) return
                    skip -= r
                }
            }
        } finally {
            wsClients.remove(output)
            _connectedClients.value = wsClients.size
        }
    }

    private fun broadcastWebSocket(text: String) {
        if (wsClients.isEmpty()) return
        // PERF FIX (A-P8): never write to browsers on the caller's thread (upload/sync handlers);
        // a single-lane dispatcher keeps message order.
        scope.launch(wsDispatcher) { broadcastWebSocketNow(text) }
    }

    private fun broadcastWebSocketNow(text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val frame = buildWsTextFrame(payload)
        for (clientOut in wsClients) {
            try {
                synchronized(clientOut) {
                    clientOut.write(frame)
                    clientOut.flush()
                }
            } catch (e: Exception) {
                wsClients.remove(clientOut)
                _connectedClients.value = wsClients.size
            }
        }
    }

    private fun buildWsTextFrame(payload: ByteArray): ByteArray {
        val len = payload.size
        val header = when {
            len <= 125 -> byteArrayOf(0x81.toByte(), len.toByte())
            len <= 65535 -> byteArrayOf(
                0x81.toByte(),
                126,
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> byteArrayOf(
                0x81.toByte(), 127,
                0, 0, 0, 0,
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
        }
        return header + payload
    }

    // ── UDP Zero-Config Discovery Beacon & Listener (KDE Connect / LocalSend mesh) ──

    private fun acquireMulticastLock() {
        runCatching {
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiMgr?.createMulticastLock("SanDenLanLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }.onFailure {
            Log.w(TAG, "MulticastLock unavailable: ${it.message}")
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
        multicastLock = null
    }

    private fun upsertPeer(peer: PeerDevice) {
        if (peer.id.isBlank() || peer.id == localDeviceId) return
        val existing = peersMap[peer.id]
        val merged = if (existing != null && existing.pinned && !peer.pinned) {
            peer.copy(pinned = true)
        } else {
            peer
        }
        peersMap[peer.id] = merged
        _discoveredPeers.value = peersMap.values.sortedWith(
            compareBy<PeerDevice> { it.deviceType != "ANDROID" }.thenBy { it.name.lowercase() }
        )
        val shouldSync = existing == null || (existing.url != merged.url && merged.url.startsWith("http"))
        if (shouldSync && merged.url.startsWith("http")) {
            scope.launch { syncFromPeer(merged) }
        }
    }

    private fun startPeerPruner() {
        peerPruneJob?.cancel()
        peerPruneJob = scope.launch {
            while (_isRunning.value) {
                delay(5000)
                val now = System.currentTimeMillis()
                val staleCandidates = peersMap.entries
                    .filter { (_, p) -> !p.pinned && (now - p.lastSeenMs) > PEER_STALE_MS }
                    .map { it.key to it.value }
                if (staleCandidates.isEmpty()) continue

                val changed = java.util.concurrent.atomic.AtomicBoolean(false)
                coroutineScope {
                    val sem = Semaphore(6)
                    staleCandidates.map { (k, p) ->
                        async {
                            sem.withPermit {
                                val refreshed = if (p.url.startsWith("http")) probePeerInfo(p.url) else null
                                if (refreshed != null) {
                                    peersMap[refreshed.id] = refreshed
                                } else {
                                    peersMap.remove(k)
                                }
                                changed.set(true)
                            }
                        }
                    }.awaitAll()
                }
                if (changed.get()) {
                    _discoveredPeers.value = peersMap.values.sortedWith(
                        compareBy<PeerDevice> { it.deviceType != "ANDROID" }.thenBy { it.name.lowercase() }
                    )
                }
            }
        }
    }

    private fun startMeshGossipAndMaintenanceLoop(localPort: Int) {
        meshMaintenanceJob?.cancel()
        meshMaintenanceJob = scope.launch {
            delay(1200)
            if (_isRunning.value) {
                runCatching { scanArpNeighborsAndLocalPorts(localPort, includeSubnetSweep = true) }
            }
            var cycle = 0
            while (_isRunning.value) {
                delay(if (isAppInForeground) 3500L else 8000L)
                if (!_isRunning.value) break
                cycle++
                runCatching { gossipPeersAndAnnounce(localPort) }
                if (isAppInForeground || cycle % 2 == 0) {
                    runCatching { syncAllPeersNow() }
                }
                if (cycle % 6 == 0) {
                    // PERF FIX (A-P2): ARP neighbours every ~20 s, the 254-host sweep only every ~10 min.
                    runCatching { scanArpNeighborsAndLocalPorts(localPort, includeSubnetSweep = cycle % 180 == 0) }
                }
            }
        }
    }

    private suspend fun gossipPeersAndAnnounce(localPort: Int) = withContext(Dispatchers.IO) {
        val snapshot = _discoveredPeers.value.filter { it.url.startsWith("http") }
        if (snapshot.isEmpty()) return@withContext

        val selfIp = getLocalIpAddress() ?: ""
        val selfUrl = if (selfIp.isNotEmpty()) "http://$selfIp:$localPort" else _serverUrl.value
        val candidateUrls = mutableSetOf<String>()
        val sem = Semaphore(5)

        coroutineScope {
            snapshot.map { peer ->
                async {
                    sem.withPermit {
                        // Reverse HTTP announce so peers always stay connected even when UDP drops
                        if (selfUrl.isNotEmpty()) {
                            runCatching {
                                val payload = JSONObject().apply {
                                    put("app", "SanDen")
                                    put("deviceId", localDeviceId)
                                    put("deviceName", localDeviceName)
                                    put("deviceType", "ANDROID")
                                    put("ip", selfIp)
                                    put("port", localPort)
                                    put("url", selfUrl)
                                }.toString().toByteArray(Charsets.UTF_8)
                                val c = (URL("${peer.url}/api/peers/announce").openConnection() as HttpURLConnection).apply {
                                    connectTimeout = 1800
                                    readTimeout = 2000
                                    requestMethod = "POST"
                                    doOutput = true
                                    setRequestProperty("Content-Type", "application/json")
                                    signIfVerified(this)
                                }
                                c.outputStream.use { it.write(payload) }
                                if (c.responseCode in 200..299) {
                                    peersMap[peer.id]?.let { cur ->
                                        peersMap[peer.id] = cur.copy(lastSeenMs = System.currentTimeMillis())
                                    }
                                }
                                c.disconnect()
                            }
                        }

                        // Pull transitive peers from this peer
                        runCatching {
                            val c = (URL("${peer.url}/api/peers").openConnection() as HttpURLConnection).apply {
                                connectTimeout = 1800
                                readTimeout = 2200
                                requestMethod = "GET"
                                signIfVerified(this)
                            }
                            if (c.responseCode in 200..299) {
                                val arr = JSONArray(c.inputStream.bufferedReader().readText())
                                for (i in 0 until arr.length()) {
                                    val obj = arr.optJSONObject(i) ?: continue
                                    val pid = obj.optString("id")
                                    if (pid.isBlank() || pid == localDeviceId) continue
                                    var purl = obj.optString("url").trim().removeSuffix("/")
                                    if (purl.isBlank()) {
                                        val pip = obj.optString("ip")
                                        val pport = obj.optInt("port", DEFAULT_PORT)
                                        if (pip.isNotBlank() && pip != "127.0.0.1") purl = "http://$pip:$pport"
                                    }
                                    val phost = runCatching { URL(purl).host }.getOrDefault("")
                                    if (purl.startsWith("http://") && PairingAuth.isAllowedPeerHost(phost) && !phost.startsWith("127.")) {
                                        synchronized(candidateUrls) { candidateUrls.add(purl) }
                                    }
                                }
                            }
                            c.disconnect()
                        }
                    }
                }
            }.awaitAll()
        }

        val knownUrls = peersMap.values.map { it.url.removeSuffix("/") }.toSet()
        val toProbe = candidateUrls.filter { !knownUrls.contains(it) && it != selfUrl.removeSuffix("/") }
        if (toProbe.isEmpty()) return@withContext

        coroutineScope {
            toProbe.map { url ->
                async {
                    sem.withPermit {
                        probePeerInfo(url)?.let { upsertPeer(it) }
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun scanArpNeighborsAndLocalPorts(localPort: Int, includeSubnetSweep: Boolean = false) = withContext(Dispatchers.IO) {
        val selfIp = getLocalIpAddress() ?: return@withContext
        val selfUrl = "http://$selfIp:$localPort"
        val ips = mutableSetOf<String>()
        runCatching {
            File("/proc/net/arp").readLines().drop(1).forEach { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.isNotEmpty()) {
                    val ip = parts[0]
                    if (ip.contains(".") && !ip.endsWith(".0") && !ip.endsWith(".255") && ip != selfIp) {
                        ips.add(ip)
                    }
                }
            }
        }
        if (includeSubnetSweep) {
            val parts = selfIp.split('.')
            if (parts.size == 4) {
                val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
                for (host in 1..254) {
                    val ip = prefix + host
                    if (ip != selfIp) ips.add(ip)
                }
            }
        }
        val knownUrls = peersMap.values.map { it.url.removeSuffix("/") }.toSet()
        val sem = Semaphore(48)
        coroutineScope {
            ips.map { ip ->
                async {
                    sem.withPermit {
                        val candidate = "http://$ip:$DEFAULT_PORT"
                        if (!knownUrls.contains(candidate) && candidate != selfUrl) {
                            val open = runCatching {
                                Socket().use { s ->
                                    s.connect(InetSocketAddress(ip, DEFAULT_PORT), 280)
                                    true
                                }
                            }.getOrDefault(false)
                            if (open) {
                                probePeerInfo(candidate)?.let { upsertPeer(it) }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * SECURITY FIX (A-H1 / A-H2 / A-H3): a peer is only accepted (and only then receives signed
     * requests and our data) after proving it holds the same pairing key.
     */
    private fun probePeerInfo(targetUrl: String): PeerDevice? {
        return runCatching {
            val probeUri = URL(targetUrl)
            if (!PairingAuth.isAllowedPeerHost(probeUri.host)) return null
            val challenge = PairingAuth.newChallenge()
            val conn = (URL("$targetUrl/api/info?challenge=$challenge").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 2000
                requestMethod = "GET"
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return null
            }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val info = JSONObject(body)
            val peerId = info.optString("deviceId").ifBlank { return null }
            if (peerId == localDeviceId) return null
            if (!PairingAuth.verifyProof(pairingKey(), challenge, peerId, info.optString("proof"))) {
                Log.d(TAG, "Peer at $targetUrl does not share our pairing key; ignored")
                verifiedAuthorities.remove(authorityOf(probeUri))
                return null
            }
            verifiedAuthorities.add(authorityOf(probeUri))
            val uri = probeUri
            PeerDevice(
                id = peerId,
                name = info.optString("deviceName", "SanDen Peer"),
                ip = uri.host,
                port = if (uri.port > 0) uri.port else DEFAULT_PORT,
                url = targetUrl.removeSuffix("/"),
                deviceType = info.optString("deviceType", "ANDROID").ifBlank { "ANDROID" },
                lastSeenMs = System.currentTimeMillis()
            )
        }.getOrNull()
    }

    private val udpProbesInFlight = ConcurrentHashMap.newKeySet<String>()

    private fun startUdpListener(localPort: Int) {
        udpListenerJob?.cancel()
        udpListenerJob = scope.launch {
            while (_isRunning.value) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(DISCOVERY_UDP_PORT))
                    }
                    udpListenSocket = sock
                    val buf = ByteArray(8192)
                    while (_isRunning.value && !sock.isClosed) {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val jsonStr = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                        runCatching {
                            val obj = JSONObject(jsonStr)
                            if (obj.optString("app") != "SanDen") return@runCatching
                            val peerId = obj.optString("deviceId").ifBlank {
                                "${obj.optString("ip")}:${obj.optInt("port", DEFAULT_PORT)}"
                            }
                            if (peerId == localDeviceId) return@runCatching
                            val rawPort = obj.optInt("port", DEFAULT_PORT)
                            val peerPort = if (rawPort in 1..65535) rawPort else DEFAULT_PORT
                            val senderIp = pkt.address?.hostAddress?.takeIf { it.isNotBlank() && it != "127.0.0.1" }.orEmpty()
                            val jsonIp = obj.optString("ip", "")
                            val selfIp = getLocalIpAddress()
                            val sameSubnetAsSelf = !selfIp.isNullOrBlank() && senderIp.isNotEmpty() &&
                                senderIp.substringBeforeLast('.') == selfIp.substringBeforeLast('.')
                            val peerIp = when {
                                senderIp.isNotEmpty() && (jsonIp.isBlank() || rawPort <= 0 || (sameSubnetAsSelf && jsonIp != senderIp)) -> senderIp
                                jsonIp.isNotBlank() -> jsonIp
                                else -> senderIp
                            }
                            if (peerIp == selfIp && peerPort == localPort) return@runCatching
                            // SECURITY FIX: the URL/ip inside a UDP beacon are attacker-controlled.
                            // Only the packet's real source address is probed, and the peer is added
                            // only after it proves the pairing key.
                            if (senderIp.isEmpty() || !PairingAuth.isAllowedPeerHost(senderIp)) return@runCatching
                            val probeUrl = "http://$senderIp:$peerPort"
                            val known = peersMap[peerId]
                            if (known != null && known.url == probeUrl &&
                                System.currentTimeMillis() - known.lastSeenMs < PEER_STALE_MS / 2
                            ) {
                                peersMap[peerId] = known.copy(lastSeenMs = System.currentTimeMillis())
                                return@runCatching
                            }
                            if (!udpProbesInFlight.add(probeUrl)) return@runCatching
                            scope.launch {
                                try {
                                    probePeerInfo(probeUrl)?.let { upsertPeer(it) }
                                } finally {
                                    udpProbesInFlight.remove(probeUrl)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "UDP listener restarting: ${e.message}")
                } finally {
                    runCatching { sock?.close() }
                }
                if (_isRunning.value) delay(2000)
            }
        }
    }

    private fun startUdpBeacon(httpPort: Int) {
        udpBeaconJob?.cancel()
        udpBeaconJob = scope.launch {
            while (_isRunning.value) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket().apply { broadcast = true }
                    udpSocket = sock
                    while (_isRunning.value && !sock.isClosed) {
                        val ip = getLocalIpAddress()
                        if (ip != null) {
                            val newUrl = "http://$ip:$httpPort"
                            if (_serverUrl.value != newUrl) _serverUrl.value = newUrl
                            val payload = JSONObject().apply {
                                put("app", "SanDen")
                                put("deviceId", localDeviceId)
                                put("deviceType", "ANDROID")
                                put("ip", ip)
                                put("port", httpPort)
                                put("url", newUrl)
                            }.toString().toByteArray(Charsets.UTF_8)

                            // Send to global broadcast and all interface broadcast addresses
                            val targets = mutableSetOf("255.255.255.255")
                            runCatching {
                                val intfs = NetworkInterface.getNetworkInterfaces()
                                while (intfs != null && intfs.hasMoreElements()) {
                                    val ni = intfs.nextElement()
                                    if (!ni.isUp || ni.isLoopback) continue
                                    for (ia in ni.interfaceAddresses) {
                                        ia.broadcast?.hostAddress?.let { targets.add(it) }
                                    }
                                }
                            }
                            for (t in targets) {
                                runCatching {
                                    val addr = InetAddress.getByName(t)
                                    sock.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_UDP_PORT))
                                }
                            }
                        }
                        delay(1500)
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "UDP beacon restarting: ${e.message}")
                } finally {
                    runCatching { sock?.close() }
                }
                if (_isRunning.value) delay(2000)
            }
        }
    }

    // ── NSD / mDNS Discovery (KDE Connect MdnsDiscovery fallback) ──────────

    /** PRIVACY FIX (A-L6): the phone model is no longer broadcast over mDNS. */
    private val nsdServiceName = "SanDen-" + UUID.randomUUID().toString().take(8)

    private fun registerNsdService(port: Int) {
        try {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val info = NsdServiceInfo().apply {
                serviceName = nsdServiceName
                serviceType = SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    Log.i(TAG, "mDNS registered: ${serviceInfo.serviceName}")
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            registrationListener = listener
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS registration skipped: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun startNsdDiscovery() {
        try {
            val mgr = nsdManager ?: (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return
            nsdManager = mgr
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!serviceInfo.serviceType.contains("_sanden")) return
                    if (serviceInfo.serviceName == nsdServiceName) return
                    runCatching {
                        mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                val host = si.host?.hostAddress ?: return
                                val port = si.port
                                val selfIp = getLocalIpAddress()
                                if (host == selfIp || host == "127.0.0.1") return
                                scope.launch {
                                    addManualPeer("http://$host:$port")
                                }
                            }
                        })
                    }
                }
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            discoveryListener = listener
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "mDNS discovery skipped: ${e.message}")
        }
    }

    private fun stopNsdDiscovery() {
        try {
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (_: Exception) {
        } finally {
            discoveryListener = null
        }
    }

    private fun unregisterNsdService() {
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (_: Exception) {
        } finally {
            registrationListener = null
        }
    }

    // ── Incoming Chat & File Notifications (WhatsApp-style) ────────────────

    private fun shouldNotifyForMessage(msg: SyncMessageEntity): Boolean {
        if (!_notificationsEnabled.value) return false
        if (msg.sender.equals("PHONE", ignoreCase = true) ||
            msg.sender.equals("SELF", ignoreCase = true) ||
            msg.sender.equals(localDeviceName, ignoreCase = true)) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val viewingSameChat = isAppInForeground &&
            isConnectScreenActive &&
            msg.channel.equals(_activeChannel.value, ignoreCase = true) &&
            msg.targetPeerId == (_selectedTargetId.value ?: "")
        return !viewingSameChat
    }

    private fun formatMessagePreview(msg: SyncMessageEntity): String {
        if (msg.type.equals("FILE", ignoreCase = true)) {
            val lower = msg.fileName.lowercase()
            return when {
                msg.mimeType.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".mov") ->
                    "🎬 Video: ${msg.fileName}"
                msg.mimeType.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") ->
                    "🖼️ Photo: ${msg.fileName}"
                msg.mimeType.startsWith("audio/") || lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".wav") ->
                    "🎵 Audio: ${msg.fileName}"
                else -> "📎 File: ${msg.fileName}"
            }
        }
        if (msg.type.equals("CLIPBOARD", ignoreCase = true)) {
            // PRIVACY FIX (A-M6): clipboard content (passwords, OTPs) never goes into notifications.
            return "📋 Clipboard received"
        }
        return msg.textContent.ifBlank { "New message" }
    }

    private fun notifyIncomingMessage(msg: SyncMessageEntity) {
        notifyIncomingMessages(listOf(msg))
    }

    private fun notifyIncomingMessages(messages: List<SyncMessageEntity>) {
        val toNotify = messages.filter { shouldNotifyForMessage(it) }
        if (toNotify.isEmpty()) return

        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val latest = toNotify.last()
            val scopeLabel = if (latest.targetPeerId.isNotBlank()) "🔒 Private" else "#${latest.channel}"
            val title = if (toNotify.size == 1) {
                "${latest.sender} • $scopeLabel"
            } else {
                "${toNotify.size} new SanDen messages • $scopeLabel"
            }
            val body = if (toNotify.size == 1) {
                formatMessagePreview(latest)
            } else {
                "${latest.sender}: ${formatMessagePreview(latest)}"
            }

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_OPEN_CONNECT, true)
                putExtra(MainActivity.EXTRA_CHANNEL, latest.channel)
                putExtra(MainActivity.EXTRA_TARGET_PEER_ID, latest.targetPeerId)
            }
            val notifKey = (latest.channel + "|" + latest.targetPeerId).hashCode()
            val pending = PendingIntent.getActivity(
                context,
                notifKey,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(context, SanDenApp.CHANNEL_CHAT_MESSAGES)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(pending)
                // PRIVACY FIX (A-M6): lock screen shows only a generic text.
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    NotificationCompat.Builder(context, SanDenApp.CHANNEL_CHAT_MESSAGES)
                        .setSmallIcon(R.drawable.ic_launcher_foreground)
                        .setContentTitle("SanDen")
                        .setContentText("New message")
                        .build()
                )

            if (toNotify.size > 1) {
                val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
                toNotify.takeLast(5).forEach { m ->
                    inbox.addLine("${m.sender}: ${formatMessagePreview(m)}")
                }
                builder.setStyle(inbox)
            } else {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
            }

            nm.notify(4000 + (notifKey and 0x0FFF), builder.build())
        }
    }

    // ── Utilities ────────────────────────────────────────────────────────

    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var bestScore = -1
            var bestIp: String? = null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val n = intf.name.lowercase()
                val isVirtualOrCell = n.startsWith("tun") || n.startsWith("ppp") ||
                    n.startsWith("rmnet") || n.startsWith("v4-") || n.startsWith("dummy")
                val score = when {
                    n.startsWith("wlan") -> 30
                    n.startsWith("eth") || n.startsWith("ap") || n.startsWith("swlan") -> 25
                    isVirtualOrCell -> 1
                    else -> 15
                }
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.") && score > bestScore) {
                            bestScore = score
                            bestIp = ip
                        }
                    }
                }
            }
            bestIp
        } catch (e: Exception) {
            null
        }
    }

    private fun sendJson(output: OutputStream, code: Int, status: String, json: String) {
        writeResponse(output, code, status, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(output: OutputStream, code: Int, status: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 $code $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            // SECURITY FIX (A-M2): bounded header lines (was unbounded -> memory exhaustion).
            if (sb.length > MAX_HEADER_LINE) throw java.io.IOException("Header line too long")
        }
        return sb.toString()
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        readFully(input, buf)
        return buf
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val r = input.read(buf, total, buf.size - total)
            if (r == -1) break
            total += r
        }
        return total
    }

    private fun SyncMessageEntity.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("msgUid", msgUid.ifBlank { "${localDeviceId}_row_$id" })
        put("channel", channel)
        put("sender", if (sender == "PHONE" || sender == "SELF") localDeviceName else sender)
        put("targetPeerId", targetPeerId)
        put("type", type)
        put("textContent", textContent)
        put("fileName", fileName)
        put("fileSize", fileSize)
        put("fileHash", fileHash)
        put("mimeType", mimeType)
        put("timestamp", timestamp)
    }
}
