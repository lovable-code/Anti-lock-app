package com.example.ui.screens

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.SentinelViewModel
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Computes the SHA-256 of the app's signing certificate in URL-safe Base64 without padding.
 * Standard requirement for android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM.
 */
fun computeSigningCertChecksum(context: Context): String {
    return try {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNATURES
            )
        }

        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        }

        val certBytes = signatures?.firstOrNull()?.toByteArray() ?: return ""
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(certBytes)
        Base64.encodeToString(digest, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING).trim()
    } catch (e: Exception) {
        Log.e("Provisioning", "Failed to compute signing cert checksum automatically", e)
        ""
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProvisionDeviceScreen(
    viewModel: SentinelViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("provisioning_qr_prefs", Context.MODE_PRIVATE) }

    val autoChecksum = remember { computeSigningCertChecksum(context) }

    var apkUrl by remember { mutableStateOf(prefs.getString("last_apk_url", "https://") ?: "https://") }
    var checksum by remember {
        mutableStateOf(prefs.getString("last_checksum", "")?.takeIf { it.isNotBlank() } ?: autoChecksum)
    }
    var wifiSsid by remember { mutableStateOf(prefs.getString("last_wifi_ssid", "") ?: "") }
    var wifiPassword by remember { mutableStateOf(prefs.getString("last_wifi_password", "") ?: "") }
    var wifiSecurityType by remember { mutableStateOf(prefs.getString("last_wifi_sec", "WPA") ?: "WPA") }
    var showQr by remember { mutableStateOf(false) }

    val scrollState = rememberScrollState()

    // Build standard Android Enterprise QR Provisioning JSON string
    val provisioningJson = remember(apkUrl, checksum, wifiSsid, wifiPassword, wifiSecurityType) {
        try {
            val json = JSONObject()
            json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME", "${context.packageName}/com.example.receiver.SentinelDeviceAdminReceiver")
            json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION", apkUrl.trim())
            json.put("android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM", checksum.trim())
            json.put("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED", true)

            if (wifiSsid.isNotBlank()) {
                json.put("android.app.extra.PROVISIONING_WIFI_SSID", wifiSsid.trim())
                if (wifiPassword.isNotBlank()) {
                    json.put("android.app.extra.PROVISIONING_WIFI_PASSWORD", wifiPassword.trim())
                }
                json.put("android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE", wifiSecurityType)
            }
            json.toString()
        } catch (e: Exception) {
            ""
        }
    }

    fun saveInputs() {
        prefs.edit()
            .putString("last_apk_url", apkUrl.trim())
            .putString("last_checksum", checksum.trim())
            .putString("last_wifi_ssid", wifiSsid.trim())
            .putString("last_wifi_password", wifiPassword.trim())
            .putString("last_wifi_sec", wifiSecurityType)
            .apply()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp)
            .testTag("provision_device_screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.QrCodeScanner,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(36.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Provision New Device",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        text = "Factory-Reset Setup Wizard Zero-Touch QR Generator",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                    )
                }
            }
        }

        // Instructions banner
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "DEPLOYMENT INSTRUCTIONS",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Factory reset the phone, tap the welcome screen 6 times, scan this QR.",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "The target device will automatically connect to Wi-Fi, download SentinelX from your public HTTPS URL, verify its certificate checksum, and set SentinelX as the Device Owner without ADB or PC.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Input Form
        OutlinedTextField(
            value = apkUrl,
            onValueChange = { apkUrl = it; showQr = false },
            label = { Text("Public APK Download URL (HTTPS)") },
            leadingIcon = { Icon(Icons.Filled.CloudDownload, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("apk_url_input"),
            supportingText = { Text("Must be a direct, publicly accessible HTTPS download link.") }
        )

        OutlinedTextField(
            value = checksum,
            onValueChange = { checksum = it; showQr = false },
            label = { Text("Signing Cert Checksum (URL-Safe Base64)") },
            leadingIcon = { Icon(Icons.Filled.VerifiedUser, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("cert_checksum_input"),
            supportingText = {
                Text(
                    if (autoChecksum.isNotBlank())
                        "Computed automatically from this app's installed signing cert. Edit only if deploying a different key."
                    else
                        "Could not compute automatically on this environment; enter SHA-256 URL-safe Base64 without padding."
                )
            }
        )

        // Optional Wi-Fi credentials
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "OPTIONAL SETUP WI-FI CREDENTIALS",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.outline
                )

                OutlinedTextField(
                    value = wifiSsid,
                    onValueChange = { wifiSsid = it; showQr = false },
                    label = { Text("Wi-Fi SSID (Optional)") },
                    leadingIcon = { Icon(Icons.Filled.Wifi, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("wifi_ssid_input")
                )

                OutlinedTextField(
                    value = wifiPassword,
                    onValueChange = { wifiPassword = it; showQr = false },
                    label = { Text("Wi-Fi Password (Optional)") },
                    leadingIcon = { Icon(Icons.Filled.Password, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("wifi_password_input")
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Security:", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    listOf("WPA", "WEP", "NONE").forEach { type ->
                        FilterChip(
                            selected = wifiSecurityType == type,
                            onClick = { wifiSecurityType = type; showQr = false },
                            label = { Text(type) }
                        )
                    }
                }
            }
        }

        Button(
            onClick = {
                saveInputs()
                showQr = true
            },
            enabled = apkUrl.startsWith("https://") && checksum.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("generate_provisioning_qr_btn")
        ) {
            Icon(Icons.Filled.QrCode, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Generate Provisioning QR Code")
        }

        if (showQr && provisioningJson.isNotBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "POINT SETUP WIZARD SCANNER HERE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.Black
                    )
                    Spacer(modifier = Modifier.height(14.dp))

                    QRCodeDisplay(
                        contentString = provisioningJson,
                        modifier = Modifier.size(240.dp).testTag("provisioning_qr_display")
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "Step 2: When installation finishes, open SentinelX, sign into the SAME Firebase account, and scan the Admin Pairing QR.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.DarkGray,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}
