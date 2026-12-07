package com.sanden

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class SanDenApp : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .crossfade(true)
            .build()
    }

    companion object {
        const val CHANNEL_FILE_OPS = "sanden_file_ops"
        const val CHANNEL_FILE_OPS_NAME = "File Operations"
        const val CHANNEL_MESH_STATUS = "sanden_mesh_status"
        const val CHANNEL_MESH_STATUS_NAME = "Background Hub Status"
        const val CHANNEL_CHAT_MESSAGES = "sanden_chat_messages"
        const val CHANNEL_CHAT_MESSAGES_NAME = "Messages & Shared Files"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()

        // TODO: Initialize biometric / PIN lock manager here.
        //  When implemented, this should check if authentication is configured
        //  and prompt for biometric or PIN verification before granting access
        //  to vault contents. Consider using BiometricPrompt API for seamless
        //  integration with system-level biometrics (fingerprint, face, iris).
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val fileOpsChannel = NotificationChannel(
                CHANNEL_FILE_OPS,
                CHANNEL_FILE_OPS_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notifications for file import, export, move, and delete operations"
                setShowBadge(false)
                enableVibration(false)
            }

            val meshStatusChannel = NotificationChannel(
                CHANNEL_MESH_STATUS,
                CHANNEL_MESH_STATUS_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps SanDen Wi-Fi Continuity Hub active in background"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }

            val chatChannel = NotificationChannel(
                CHANNEL_CHAT_MESSAGES,
                CHANNEL_CHAT_MESSAGES_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Instant WhatsApp-style alerts for incoming messages & files"
                setShowBadge(true)
                enableVibration(true)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannels(
                listOf(fileOpsChannel, meshStatusChannel, chatChannel)
            )
        }
    }
}
