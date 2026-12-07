package com.sanden.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.sanden.data.transfer.LanTransferHub
import com.sanden.domain.repository.VaultRepository
import com.sanden.domain.usecase.ScanVaultUseCase
import com.sanden.service.MeshBackgroundService
import com.sanden.ui.navigation.SanDenNavGraph
import com.sanden.ui.navigation.Screen
import com.sanden.ui.theme.SanDenTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_CONNECT = "extra_open_connect"
        const val EXTRA_CHANNEL = "extra_channel"
        const val EXTRA_TARGET_PEER_ID = "extra_target_peer_id"
    }

    @Inject
    lateinit var scanVaultUseCase: ScanVaultUseCase

    @Inject
    lateinit var vaultRepository: VaultRepository

    @Inject
    lateinit var lanTransferHub: LanTransferHub

    private var activeNavController: NavHostController? = null

    private val requestNotificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val isPermissionGranted = checkStoragePermission()
        val isShareIntent = intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE
        val isNotificationTap = intent?.getBooleanExtra(EXTRA_OPEN_CONNECT, false) == true
        applyConnectExtras(intent)
        val startDestination = when {
            !isPermissionGranted -> Screen.Onboarding.route
            isShareIntent || isNotificationTap -> Screen.Connect.route
            else -> Screen.Home.route
        }

        // BUG FIX (A-B6): only on first creation — rotation / process restore used to re-import
        // and re-send the same shared files.
        if (isPermissionGranted && isShareIntent && savedInstanceState == null) {
            handleIncomingShare(intent)
        }
        requestNotificationsIfNeeded()

        setContent {
            SanDenTheme {
                val navController = rememberNavController()
                activeNavController = navController
                SanDenNavGraph(
                    navController = navController,
                    startDestination = startDestination
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyConnectExtras(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_CONNECT, false)) {
            activeNavController?.navigate(Screen.Connect.route) {
                launchSingleTop = true
            }
        }
        if (checkStoragePermission()) {
            handleIncomingShare(intent)
        }
    }

    private fun applyConnectExtras(intent: Intent?) {
        val ch = intent?.getStringExtra(EXTRA_CHANNEL)
        if (!ch.isNullOrBlank()) {
            lanTransferHub.selectChannel(ch)
        }
        if (intent?.hasExtra(EXTRA_TARGET_PEER_ID) == true) {
            val tid = intent.getStringExtra(EXTRA_TARGET_PEER_ID)?.takeIf { it.isNotBlank() }
            lanTransferHub.selectTargetPeer(tid)
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            lanTransferHub.notificationsEnabled.value &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * SECURITY FIX (A-C2): only content:// URIs from other apps are accepted. file:// URIs and
     * SanDen's own FileProvider are refused (otherwise any app could make SanDen copy and
     * broadcast its private files, e.g. the database or shared preferences).
     */
    private fun isAcceptableSharedUri(uri: Uri): Boolean {
        if (!uri.scheme.equals("content", ignoreCase = true)) return false
        val authority = uri.authority.orEmpty()
        if (authority.equals("$packageName.fileprovider", ignoreCase = true)) return false
        if (authority.startsWith(packageName)) return false
        return true
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingShare(shareIntent: Intent?) {
        val action = shareIntent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        // Consume the share so it is not processed again (A-B6).
        shareIntent.action = Intent.ACTION_MAIN

        lifecycleScope.launch {
            if (!lanTransferHub.isRunning.value) {
                lanTransferHub.start()
            }
            val sharedText = shareIntent.getStringExtra(Intent.EXTRA_TEXT)
            val uris = mutableListOf<Uri>()
            if (action == Intent.ACTION_SEND) {
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    shareIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    shareIntent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (u != null) uris.add(u)
            } else {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    shareIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    shareIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) uris.addAll(list)
            }

            val rejected = uris.count { !isAcceptableSharedUri(it) }
            uris.removeAll { !isAcceptableSharedUri(it) }
            if (rejected > 0) {
                android.widget.Toast.makeText(
                    this@MainActivity,
                    "$rejected item(s) were refused for security reasons",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            if (uris.isNotEmpty()) {
                for (uri in uris) {
                    vaultRepository.importFile(uri, "").onSuccess { vf ->
                        lanTransferHub.sendPhoneFile(
                            filePath = vf.path,
                            fileName = vf.name,
                            fileSize = vf.size,
                            mimeType = vf.mimeType ?: "application/octet-stream",
                            channel = "General"
                        )
                    }
                }
                vaultRepository.scanVault()
            } else if (!sharedText.isNullOrBlank()) {
                lanTransferHub.sendPhoneMessage(sharedText, type = "TEXT", channel = "General")
            }
        }
    }

    private var lastFullScanMs = 0L

    override fun onResume() {
        super.onResume()
        lanTransferHub.isAppInForeground = true
        if (checkStoragePermission()) {
            vaultRepository.startWatching()
            if (lanTransferHub.backgroundModeEnabled.value) {
                MeshBackgroundService.start(this)
            } else if (!lanTransferHub.isRunning.value) {
                // Foreground-only mode: the hub runs while the app is visible and is stopped in onStop.
                lanTransferHub.start()
            }
            // PERF FIX (A-P5): full rescan at most every 2 minutes (the file watcher covers the rest).
            val now = System.currentTimeMillis()
            if (now - lastFullScanMs > 2 * 60 * 1000L) {
                lastFullScanMs = now
                lifecycleScope.launch {
                    try {
                        scanVaultUseCase()
                    } catch (e: Exception) {
                        android.util.Log.e("MainActivity", "Scan failed", e)
                    }
                }
            }
        }
    }

    override fun onPause() {
        lanTransferHub.isAppInForeground = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // SECURITY FIX (A-C4): with background mode off, the LAN server no longer keeps
        // running after the user leaves the app.
        if (!lanTransferHub.backgroundModeEnabled.value && !isChangingConfigurations) {
            lanTransferHub.stop()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        vaultRepository.stopWatching()
    }

    private fun checkStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val read = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val write = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            read && write
        }
    }
}
