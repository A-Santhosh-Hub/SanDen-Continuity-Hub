package com.sanden.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sanden.data.transfer.LanTransferHub
import com.sanden.data.transfer.PairingKeyStore
import com.sanden.data.transfer.PairingQr
import com.sanden.data.transfer.PairingQrData
import com.sanden.domain.model.StorageMode
import com.sanden.domain.repository.VaultRepository
import com.sanden.domain.usecase.ScanVaultUseCase
import com.sanden.service.MeshBackgroundService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val vaultRepository: VaultRepository,
    private val scanVaultUseCase: ScanVaultUseCase,
    private val lanTransferHub: LanTransferHub,
    private val pairingKeyStore: PairingKeyStore
) : ViewModel() {

    private val _pairingKey = MutableStateFlow(pairingKeyStore.displayKey())
    /** Pairing key formatted as XXXX-XXXX-… (A-C1). */
    val pairingKey: StateFlow<String> = _pairingKey.asStateFlow()

    fun setPairingKey(raw: String): Boolean {
        val ok = pairingKeyStore.setKey(raw)
        if (ok) _pairingKey.value = pairingKeyStore.displayKey()
        return ok
    }

    private val _pairingStatus = MutableStateFlow<String?>(null)
    /** Result of the last QR pairing (shown as a short message). */
    val pairingStatus: StateFlow<String?> = _pairingStatus.asStateFlow()

    fun clearPairingStatus() {
        _pairingStatus.value = null
    }

    /** QR payload with this phone's key + address, so another phone can scan it. */
    fun myPairingQrPayload(): String {
        val url = lanTransferHub.serverUrl.value
        val host = url.removePrefix("http://").substringBefore(':')
        val port = url.substringAfterLast(':', "").toIntOrNull() ?: 0
        return PairingQr.build(pairingKeyStore.getKey(), host, port, lanTransferHub.localDeviceName)
    }

    /** Applies a scanned pairing QR: saves the key, then connects directly to that device. */
    fun applyPairingQr(data: PairingQrData) {
        if (!pairingKeyStore.setKey(data.key)) {
            _pairingStatus.value = "This QR code does not contain a valid key"
            return
        }
        _pairingKey.value = pairingKeyStore.displayKey()
        if (data.host.isBlank()) {
            _pairingStatus.value = "Key saved. Devices with this key will connect automatically."
            return
        }
        _pairingStatus.value = "Key saved. Connecting to ${data.deviceName}…"
        viewModelScope.launch {
            if (!lanTransferHub.isRunning.value) lanTransferHub.start()
            // The hub may need a moment to (re)start after the key change.
            var result = lanTransferHub.addManualPeer("${data.host}:${data.port}")
            if (result.isFailure) {
                kotlinx.coroutines.delay(1500)
                result = lanTransferHub.addManualPeer("${data.host}:${data.port}")
            }
            _pairingStatus.value = result.fold(
                onSuccess = { "Connected to ${it.name}" },
                onFailure = { "Key saved, but ${data.deviceName} is not reachable yet (${it.message}). Make sure both are on the same Wi-Fi." }
            )
        }
    }

    fun regeneratePairingKey() {
        pairingKeyStore.regenerate()
        _pairingKey.value = pairingKeyStore.displayKey()
    }

    val backgroundModeEnabled: StateFlow<Boolean> = lanTransferHub.backgroundModeEnabled
    val notificationsEnabled: StateFlow<Boolean> = lanTransferHub.notificationsEnabled

    private val _storageMode = MutableStateFlow(vaultRepository.getStorageMode())
    val storageMode: StateFlow<StorageMode> = _storageMode.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _rescanMessage = MutableStateFlow<String?>(null)
    val rescanMessage: StateFlow<String?> = _rescanMessage.asStateFlow()

    val vaultPath: String = vaultRepository.getVaultRootPath()

    fun setBackgroundMode(context: Context, enabled: Boolean) {
        lanTransferHub.setBackgroundModeEnabled(enabled)
        if (enabled) {
            MeshBackgroundService.start(context)
        } else {
            MeshBackgroundService.stop(context)
        }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        lanTransferHub.setNotificationsEnabled(enabled)
    }

    fun setStorageMode(mode: StorageMode) {
        vaultRepository.setStorageMode(mode)
        _storageMode.value = mode
        rescan()
    }

    fun rescan() {
        viewModelScope.launch {
            _isScanning.value = true
            _rescanMessage.value = null
            try {
                val result = scanVaultUseCase()
                _rescanMessage.value = "Scan complete: ${result.totalFiles} files indexed (${result.added.size} added, ${result.removed.size} removed)"
            } catch (e: Exception) {
                _rescanMessage.value = "Scan failed: ${e.message}"
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun clearRescanMessage() {
        _rescanMessage.value = null
    }
}
