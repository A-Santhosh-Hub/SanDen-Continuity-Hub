package com.sanden.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sanden.R
import com.sanden.SanDenApp
import com.sanden.data.transfer.LanTransferHub
import com.sanden.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Persistent foreground service keeping SanDen's LAN Continuity Hub alive in the
 * background (like WhatsApp Desktop / Push service), automatically waking mesh
 * discovery & sync whenever the device connects to Wi-Fi.
 */
@AndroidEntryPoint
class MeshBackgroundService : Service() {

    companion object {
        private const val TAG = "MeshBackgroundService"
        const val ACTION_START = "com.sanden.mesh.ACTION_START"
        const val ACTION_STOP = "com.sanden.mesh.ACTION_STOP"
        const val ACTION_SYNC_NOW = "com.sanden.mesh.ACTION_SYNC_NOW"
        private const val NOTIFICATION_ID_HUB = 2101

        fun start(context: Context) {
            val intent = Intent(context, MeshBackgroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure {
                Log.w(TAG, "Unable to start MeshBackgroundService: ${it.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshBackgroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.startService(intent)
            }
        }
    }

    @Inject
    lateinit var lanTransferHub: LanTransferHub

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var statusObserverJob: Job? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    private val notificationManager: NotificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    override fun onCreate() {
        super.onCreate()
        registerWifiNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                lanTransferHub.setBackgroundModeEnabled(false)
                // BUG FIX: "Pause" used to leave the LAN server running with no notification.
                if (!lanTransferHub.isAppInForeground) lanTransferHub.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                if (!lanTransferHub.backgroundModeEnabled.value) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID_HUB, buildStatusNotification(lanTransferHub.discoveredPeers.value.size))
                if (!lanTransferHub.isRunning.value) lanTransferHub.start()
                lanTransferHub.onNetworkAvailable()
                return START_STICKY
            }
            else -> {
                if (!lanTransferHub.backgroundModeEnabled.value) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID_HUB, buildStatusNotification(lanTransferHub.discoveredPeers.value.size))
                if (!lanTransferHub.isRunning.value) {
                    lanTransferHub.start()
                }
                observeHubStatus()
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * FIX (A-B2): Android 15 limits dataSync foreground services to 6 h/day and calls this
     * when the limit is hit; not stopping here crashes the app.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service time limit reached; stopping background hub")
        if (!lanTransferHub.isAppInForeground) lanTransferHub.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        unregisterWifiNetworkCallback()
        statusObserverJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observeHubStatus() {
        if (statusObserverJob?.isActive == true) return
        statusObserverJob = serviceScope.launch {
            combine(
                lanTransferHub.isRunning,
                lanTransferHub.discoveredPeers,
                lanTransferHub.serverUrl
            ) { running, peers, url ->
                Triple(running, peers.size, url)
            }.collect { (running, peerCount, url) ->
                if (!lanTransferHub.backgroundModeEnabled.value) return@collect
                if (!running) {
                    lanTransferHub.start()
                }
                val text = if (peerCount > 0) {
                    "$peerCount device${if (peerCount == 1) "" else "s"} connected • ${url.removePrefix("http://")}"
                } else {
                    "Listening on Wi-Fi for SanDen devices…"
                }
                notificationManager.notify(NOTIFICATION_ID_HUB, buildStatusNotification(peerCount, text))
            }
        }
    }

    private fun buildStatusNotification(peerCount: Int, subtitle: String? = null): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_OPEN_CONNECT, true)
        }
        val openPending = PendingIntent.getActivity(
            this,
            301,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val syncIntent = Intent(this, MeshBackgroundService::class.java).apply {
            action = ACTION_SYNC_NOW
        }
        val syncPending = PendingIntent.getService(
            this,
            302,
            syncIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MeshBackgroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            303,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = subtitle ?: if (peerCount > 0) {
            "$peerCount connected peer${if (peerCount == 1) "" else "s"} • Auto-Sync ON"
        } else {
            "Wi-Fi Auto-Sync active in background"
        }

        return NotificationCompat.Builder(this, SanDenApp.CHANNEL_MESH_STATUS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("SanDen Hub Active")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, "Sync Now", syncPending)
            .addAction(0, "Pause", stopPending)
            .build()
    }

    private fun registerWifiNetworkCallback() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Wi-Fi connected — waking SanDen background mesh sync")
                    if (lanTransferHub.backgroundModeEnabled.value) {
                        if (!lanTransferHub.isRunning.value) lanTransferHub.start()
                        lanTransferHub.onNetworkAvailable()
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (lanTransferHub.backgroundModeEnabled.value && lanTransferHub.isRunning.value) {
                        lanTransferHub.onNetworkAvailable()
                    }
                }

                override fun onLost(network: Network) {
                    Log.i(TAG, "Wi-Fi disconnected")
                }
            }
            wifiCallback = cb
            cm.registerNetworkCallback(req, cb)
        }.onFailure {
            Log.w(TAG, "NetworkCallback registration failed: ${it.message}")
        }
    }

    private fun unregisterWifiNetworkCallback() {
        val cb = wifiCallback ?: return
        wifiCallback = null
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(cb)
        }
    }
}
