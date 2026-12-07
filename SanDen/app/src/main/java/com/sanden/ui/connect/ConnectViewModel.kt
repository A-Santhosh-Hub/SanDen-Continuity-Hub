package com.sanden.ui.connect

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sanden.data.db.SyncChannelEntity
import com.sanden.data.db.SyncMessageDao
import com.sanden.data.db.SyncMessageEntity
import com.sanden.data.transfer.LanTransferHub
import com.sanden.domain.model.VaultFile
import com.sanden.domain.repository.VaultRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ConnectViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hub: LanTransferHub,
    private val syncMessageDao: SyncMessageDao,
    private val vaultRepository: VaultRepository
) : ViewModel() {

    val isRunning: StateFlow<Boolean> = hub.isRunning
    val serverUrl: StateFlow<String> = hub.serverUrl
    val connectedClients: StateFlow<Int> = hub.connectedClients
    val activeTransfers: StateFlow<List<LanTransferHub.ActiveTransfer>> = hub.activeTransfers
    val discoveredPeers: StateFlow<List<LanTransferHub.PeerDevice>> = hub.discoveredPeers
    val selectedTargetId: StateFlow<String?> = hub.selectedTargetId
    val localDeviceName: String get() = hub.localDeviceName
    val localDeviceId: String get() = hub.localDeviceId

    val currentChannel: StateFlow<String> = hub.activeChannel

    data class ContactChatSummary(
        val id: String,
        val name: String,
        val deviceType: String,
        val ip: String,
        val isOnline: Boolean,
        val lastPreview: String,
        val lastTimestamp: Long,
        val unreadCount: Int
    )

    private val readPrefs = context.getSharedPreferences("sanden_chat_reads", Context.MODE_PRIVATE)
    private val readRevision = MutableStateFlow(0)
    private val installBaselineMs: Long = run {
        val existing = readPrefs.getLong("__baseline_ms", 0L)
        if (existing > 0L) existing else System.currentTimeMillis().also {
            readPrefs.edit().putLong("__baseline_ms", it).apply()
        }
    }

    val channels: StateFlow<List<String>> = syncMessageDao.observeChannels()
        .map { list ->
            val names = list.map { it.name }.toMutableList()
            if (!names.contains("General")) {
                names.add(0, "General")
            }
            names
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = listOf("General")
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<SyncMessageEntity>> = combine(currentChannel, selectedTargetId) { ch, target ->
        ch to (target ?: "")
    }.flatMapLatest { (channel, targetPeerId) ->
        syncMessageDao.observeByChannelAndTarget(channel, targetPeerId)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val contactSummaries: StateFlow<List<ContactChatSummary>> = combine(
        discoveredPeers,
        syncMessageDao.observeAll(),
        currentChannel,
        selectedTargetId,
        readRevision
    ) { peers, allMsgs, activeCh, activeTarget, _ ->
        buildContactSummaries(peers, allMsgs, activeCh, activeTarget.orEmpty())
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    init {
        viewModelScope.launch {
            syncMessageDao.insertChannel(SyncChannelEntity(name = "General", createdAt = 0L))
        }
        viewModelScope.launch {
            combine(messages, currentChannel, selectedTargetId) { msgs, ch, target ->
                Triple(msgs, ch, target.orEmpty())
            }.collect { (msgs, ch, targetKey) ->
                if (hub.isConnectScreenActive) {
                    val latest = msgs.maxOfOrNull { it.timestamp } ?: System.currentTimeMillis()
                    markThreadRead(ch, targetKey, latest)
                }
            }
        }
        if (!hub.isRunning.value) {
            hub.start()
        }
    }

    fun setChatScreenVisible(visible: Boolean) {
        hub.isConnectScreenActive = visible
        if (visible) {
            val latest = messages.value.maxOfOrNull { it.timestamp } ?: System.currentTimeMillis()
            markThreadRead(currentChannel.value, selectedTargetId.value.orEmpty(), latest)
        }
    }

    fun selectTargetPeer(peerId: String?) {
        openContactChat(peerId)
    }

    fun openContactChat(peerId: String?) {
        val cleanTarget = peerId?.takeIf { it.isNotBlank() }
        hub.selectTargetPeer(cleanTarget)
        markThreadRead(currentChannel.value, cleanTarget.orEmpty(), System.currentTimeMillis())
    }

    private fun readKey(channel: String, contactId: String): String = "read_${channel.lowercase()}_$contactId"

    private fun markThreadRead(channel: String, contactId: String, timestampMs: Long) {
        val k = readKey(channel, contactId)
        val prev = readPrefs.getLong(k, installBaselineMs)
        val next = maxOf(prev, timestampMs)
        if (next > prev || !readPrefs.contains(k)) {
            readPrefs.edit().putLong(k, next).apply()
            readRevision.value += 1
        }
    }

    private fun isIncomingForUnread(m: SyncMessageEntity): Boolean {
        return !m.sender.equals("PHONE", ignoreCase = true) &&
            !m.sender.equals("SELF", ignoreCase = true) &&
            !m.sender.equals(localDeviceName, ignoreCase = true)
    }

    private fun formatContactPreview(msg: SyncMessageEntity?, fallback: String): String {
        if (msg == null) return fallback
        return when {
            msg.type.equals("FILE", ignoreCase = true) -> "📎 ${msg.fileName.ifBlank { "File" }}"
            msg.type.equals("CLIPBOARD", ignoreCase = true) -> "📋 ${msg.textContent}"
            else -> msg.textContent.ifBlank { fallback }
        }
    }

    private fun buildContactSummaries(
        peers: List<LanTransferHub.PeerDevice>,
        allMsgs: List<SyncMessageEntity>,
        activeChannel: String,
        activeTarget: String
    ): List<ContactChatSummary> {
        val channelMsgs = allMsgs.filter { it.channel.equals(activeChannel, ignoreCase = true) }
        val result = mutableListOf<ContactChatSummary>()

        // 1) All Group Broadcast
        val groupMsgs = channelMsgs.filter { it.targetPeerId.isBlank() }
        val groupLast = groupMsgs.lastOrNull()
        val groupReadSince = readPrefs.getLong(readKey(activeChannel, ""), installBaselineMs)
        val groupUnread = if (hub.isConnectScreenActive && activeTarget.isBlank()) 0
        else groupMsgs.count { it.timestamp > groupReadSince && isIncomingForUnread(it) }

        result.add(
            ContactChatSummary(
                id = "",
                name = "All Group",
                deviceType = "GROUP",
                ip = if (peers.isEmpty()) "Scanning..." else "${peers.size} online",
                isOnline = peers.isNotEmpty(),
                lastPreview = formatContactPreview(groupLast, if (peers.isEmpty()) "Waiting for LAN peers" else "Group broadcast to ${peers.size} device(s)"),
                lastTimestamp = groupLast?.timestamp ?: 0L,
                unreadCount = groupUnread
            )
        )

        // 2) Online peers + any offline peers that have private chat history
        val peerMap = peers.filter { it.id.isNotBlank() && it.id != localDeviceId }.associateBy { it.id }
        val knownIds = LinkedHashSet<String>()
        peerMap.keys.forEach { knownIds.add(it) }
        allMsgs.asReversed().forEach { m ->
            if (m.targetPeerId.isNotBlank() && m.targetPeerId != localDeviceId) {
                knownIds.add(m.targetPeerId)
            }
        }
        if (activeTarget.isNotBlank() && activeTarget != localDeviceId) {
            knownIds.add(activeTarget)
        }

        val contactItems = knownIds.map { id ->
            val peer = peerMap[id]
            val peerMsgs = channelMsgs.filter { it.targetPeerId == id }
            val anyChannelLast = peerMsgs.lastOrNull() ?: allMsgs.lastOrNull { it.targetPeerId == id }
            val lastIncoming = allMsgs.lastOrNull { it.targetPeerId == id && isIncomingForUnread(it) }
            val displayName = peer?.name ?: lastIncoming?.sender ?: id
            val devType = peer?.deviceType ?: if (id.startsWith("pc_", ignoreCase = true)) "PC" else "ANDROID"
            val readSince = readPrefs.getLong(readKey(activeChannel, id), installBaselineMs)
            val unread = if (hub.isConnectScreenActive && activeTarget == id) 0
            else peerMsgs.count { it.timestamp > readSince && isIncomingForUnread(it) }

            ContactChatSummary(
                id = id,
                name = displayName,
                deviceType = devType,
                ip = peer?.ip ?: "Offline",
                isOnline = peer != null,
                lastPreview = formatContactPreview(
                    anyChannelLast,
                    if (peer != null) "Private 1-on-1 • ${peer.ip}" else "Offline • queued sync"
                ),
                lastTimestamp = anyChannelLast?.timestamp ?: 0L,
                unreadCount = unread
            )
        }.sortedWith(
            compareByDescending<ContactChatSummary> { it.isOnline }
                .thenByDescending { it.unreadCount > 0 }
                .thenByDescending { it.lastTimestamp }
                .thenBy { it.name.lowercase() }
        )

        result.addAll(contactItems)
        return result
    }

    fun addManualPeer(ipOrUrl: String, onResult: (Result<LanTransferHub.PeerDevice>) -> Unit) {
        if (ipOrUrl.isBlank()) return
        viewModelScope.launch {
            val res = hub.addManualPeer(ipOrUrl)
            onResult(res)
        }
    }

    fun selectChannel(name: String) {
        hub.selectChannel(name)
        markThreadRead(name, selectedTargetId.value.orEmpty(), System.currentTimeMillis())
    }

    fun createChannel(name: String) {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) return
        viewModelScope.launch {
            syncMessageDao.insertChannel(SyncChannelEntity(name = clean))
            hub.selectChannel(clean)
        }
    }

    fun toggleHub() {
        if (hub.isRunning.value) {
            hub.stop()
        } else {
            hub.start()
        }
    }

    fun syncMeshNow() {
        viewModelScope.launch {
            hub.syncAllPeersNow()
            vaultRepository.scanVault()
        }
    }

    fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val ch = currentChannel.value
        viewModelScope.launch {
            hub.sendPhoneMessage(trimmed, type = "TEXT", channel = ch)
        }
    }

    fun sendClipboard(): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return false

        // Support copied images / files from clipboard first
        val uris = mutableListOf<Uri>()
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        if (uris.isNotEmpty()) {
            sendFiles(uris)
            return true
        }

        val clipText = clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
        if (clipText.isNullOrEmpty()) return false
        val ch = currentChannel.value
        viewModelScope.launch {
            hub.sendPhoneMessage(clipText, type = "CLIPBOARD", channel = ch)
        }
        return true
    }

    data class AttachmentInfo(val name: String, val size: Long, val mime: String) {
        val isImage: Boolean get() = mime.startsWith("image/")
        val isVideo: Boolean get() = mime.startsWith("video/")
        val badge: String
            get() = when {
                isVideo -> "VIDEO"
                isImage -> "IMAGE"
                else -> name.substringAfterLast('.', "FILE").uppercase().take(5)
            }
    }

    /** Name / size / MIME of a staged attachment for the WhatsApp-style preview tray. */
    fun describeUri(uri: Uri): AttachmentInfo {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "File"
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        }
        if (size < 0 && uri.scheme == "file") size = runCatching { File(uri.path.orEmpty()).length() }.getOrDefault(-1L)
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = context.contentResolver.getType(uri)
            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
        return AttachmentInfo(name, size, mime)
    }

    /**
     * Copies files/images currently on the system clipboard into the app cache so they stay readable
     * after the clipboard grant expires, and returns them for the preview tray (nothing is sent yet).
     */
    suspend fun stageClipboardUris(): List<Uri> = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return@withContext emptyList()
        val root = File(context.cacheDir, "staged_paste").apply { mkdirs() }
        val now = System.currentTimeMillis()
        root.listFiles()?.filter { now - it.lastModified() > 86_400_000L }?.forEach { it.deleteRecursively() }
        val batchDir = File(root, now.toString()).apply { mkdirs() }
        val out = mutableListOf<Uri>()
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i).uri ?: continue
            val info = describeUri(uri)
            val safe = info.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "pasted_$i" }
            val dest = File(batchDir, safe)
            val ok = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                } != null
            }.getOrDefault(false)
            if (ok && dest.exists() && dest.length() > 0L) out.add(Uri.fromFile(dest))
        }
        out
    }

    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("SanDen", text))
    }

    fun sendFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val ch = currentChannel.value
        viewModelScope.launch {
            for (uri in uris) {
                val txId = "tx_${System.currentTimeMillis()}_${uri.hashCode()}"
                val displayName = resolveDisplayName(uri)
                hub.updateTransferProgress(
                    LanTransferHub.ActiveTransfer(
                        id = txId,
                        channel = ch,
                        fileName = displayName,
                        direction = "SENDING",
                        bytesTransferred = 0L,
                        totalBytes = -1L
                    )
                )
                try {
                    val res = vaultRepository.importFile(uri, "")
                    res.onSuccess { vaultFile ->
                        hub.updateTransferProgress(
                            LanTransferHub.ActiveTransfer(
                                id = txId,
                                channel = ch,
                                fileName = vaultFile.name,
                                direction = "SENDING",
                                bytesTransferred = vaultFile.size,
                                totalBytes = vaultFile.size
                            )
                        )
                        hub.sendPhoneFile(
                            filePath = vaultFile.path,
                            fileName = vaultFile.name,
                            fileSize = vaultFile.size,
                            mimeType = vaultFile.mimeType ?: "application/octet-stream",
                            channel = ch
                        )
                    }.onFailure { err ->
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(
                                context,
                                "Failed to import $displayName: ${err.message ?: "storage error"}",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } finally {
                    hub.finishTransfer(txId)
                }
            }
            vaultRepository.scanVault()
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        return try {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            } ?: uri.lastPathSegment ?: "File"
        } catch (_: Exception) {
            uri.lastPathSegment ?: "File"
        }
    }

    fun clearHistory() {
        val ch = currentChannel.value
        val target = selectedTargetId.value ?: ""
        viewModelScope.launch {
            syncMessageDao.clearChannelAndTarget(ch, target)
        }
    }

    fun openFileInVault(path: String, onFound: (VaultFile) -> Unit, onNotFound: () -> Unit) {
        viewModelScope.launch {
            val file = vaultRepository.getFileByPath(path)
            if (file != null) {
                onFound(file)
            } else {
                onNotFound()
            }
        }
    }
}
