package com.sanden.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.sanden.data.transfer.PairingQr
import com.sanden.data.transfer.PairingQrData

/**
 * Pairing key card (security fix A-C1): shows the key, copies it, accepts a pasted key,
 * and pairs by QR code (scan the PC's QR, or show this phone's QR to another phone).
 */
@Composable
fun PairingKeyCard(viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val pairingKey by viewModel.pairingKey.collectAsState()
    var input by remember { mutableStateOf("") }
    var confirmRegenerate by remember { mutableStateOf(false) }
    var showMyQr by remember { mutableStateOf<Bitmap?>(null) }
    val startScan = rememberPairingQrScanner(viewModel)

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Pairing key",
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
            )
            Text(
                text = "Only devices with this same key can connect. Easiest: on your PC open " +
                    "Devices → Pairing key → Show QR code, then tap \"Scan QR\" here.",
                style = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = startScan) { Text("Scan QR") }
                OutlinedButton(onClick = {
                    showMyQr = runCatching {
                        BarcodeEncoder().encodeBitmap(viewModel.myPairingQrPayload(), BarcodeFormat.QR_CODE, 720, 720)
                    }.getOrNull()
                }) { Text("Show my QR") }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = pairingKey,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    copySensitive(context, pairingKey)
                    Toast.makeText(context, "Pairing key copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy") }
                TextButton(onClick = { confirmRegenerate = true }) { Text("New key") }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = input,
                onValueChange = { input = it.take(64) },
                label = { Text("Or paste a key from another device") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            TextButton(onClick = {
                if (viewModel.setPairingKey(input)) {
                    input = ""
                    Toast.makeText(context, "Pairing key saved", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Key must have at least 12 letters/digits", Toast.LENGTH_SHORT).show()
                }
            }) { Text("Use this key") }
            Text(
                text = "Traffic is authenticated with this key, but files are not encrypted on the " +
                    "network. Use SanDen only on trusted Wi-Fi.",
                style = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
            )
        }
    }

    showMyQr?.let { bmp ->
        AlertDialog(
            onDismissRequest = { showMyQr = null },
            title = { Text("Scan with your other phone") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .background(Color.White, RoundedCornerShape(12.dp))
                            .padding(10.dp)
                    ) {
                        Image(bitmap = bmp.asImageBitmap(), contentDescription = "Pairing QR code", modifier = Modifier.size(240.dp))
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("On the other phone: Settings → Security → Scan QR. This code contains your secret key — don't show it to others.")
                }
            },
            confirmButton = { TextButton(onClick = { showMyQr = null }) { Text("Done") } }
        )
    }

    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text("Create a new pairing key?") },
            text = { Text("All other devices will be disconnected until you pair them again.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.regeneratePairingKey()
                    confirmRegenerate = false
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) { Text("Cancel") }
            }
        )
    }
}

/**
 * Camera QR scanner for pairing, with the confirmation dialog and result messages.
 * Returns the function that opens the scanner. Used by Settings and the Home "Scan QR" action.
 */
@Composable
fun rememberPairingQrScanner(viewModel: SettingsViewModel): () -> Unit {
    val context = LocalContext.current
    val pairingStatus by viewModel.pairingStatus.collectAsState()
    var scanned by remember { mutableStateOf<PairingQrData?>(null) }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@rememberLauncherForActivityResult
        val data = PairingQr.parse(contents)
        if (data == null) {
            Toast.makeText(context, "This is not a SanDen pairing QR code", Toast.LENGTH_LONG).show()
        } else {
            scanned = data
        }
    }

    LaunchedEffect(pairingStatus) {
        pairingStatus?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.clearPairingStatus()
        }
    }

    scanned?.let { data ->
        AlertDialog(
            onDismissRequest = { scanned = null },
            title = { Text("Pair with ${data.deviceName}?") },
            text = {
                Text(
                    "This phone will use the key from ${data.deviceName}" +
                        (if (data.host.isNotBlank()) " (${data.host})" else "") +
                        ". Devices using your current key will need the new key too.\n\n" +
                        "Only accept QR codes shown on your own devices."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.applyPairingQr(data)
                    scanned = null
                }) { Text("Pair") }
            },
            dismissButton = { TextButton(onClick = { scanned = null }) { Text("Cancel") } }
        )
    }


    return {
        scanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the SanDen pairing QR code")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }
}

/** Copies the key and marks the clip as sensitive so Android 13+ hides it in the clipboard preview. */
private fun copySensitive(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText("SanDen pairing key", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    cm.setPrimaryClip(clip)
}
