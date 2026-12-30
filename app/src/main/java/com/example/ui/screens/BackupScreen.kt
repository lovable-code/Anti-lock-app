package com.example.ui.screens

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.DeviceEntity
import com.example.security.SecureCredentialStore
import com.example.ui.SentinelViewModel
import com.example.ui.theme.AlertOrange
import com.example.ui.theme.DangerRed
import com.example.ui.theme.EmeraldNeon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupScreen(
    viewModel: SentinelViewModel,
    devices: List<DeviceEntity>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE) }
    val auditLogs by viewModel.auditLogs.collectAsStateWithLifecycle()
    val geofenceEnabled by viewModel.geofenceEnabled.collectAsStateWithLifecycle()
    val safeLat by viewModel.safeZoneCenterLat.collectAsStateWithLifecycle()
    val safeLng by viewModel.safeZoneCenterLng.collectAsStateWithLifecycle()
    val safeRadius by viewModel.safeZoneRadiusMeters.collectAsStateWithLifecycle()

    var lastExportMs by remember { mutableLongStateOf(prefs.getLong("last_local_backup_ms", 0L)) }
    var statusBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val localDevice = devices.find { it.id == viewModel.localDeviceId } ?: devices.firstOrNull()
    val dateFormatter = remember { SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.US) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val now = System.currentTimeMillis()
                    val json = JSONObject().apply {
                        put("schema", "sentinelx_config_backup_v1")
                        put("exportedAtMs", now)
                        put("exportedAtIso", dateFormatter.format(Date(now)))
                        put("policies", JSONObject().apply {
                            put("simTamperLockdownEnabled", prefs.getBoolean("sim_tamper_lockdown_enabled", false))
                            put("screenPinningKioskEnabled", prefs.getBoolean("enable_screen_pinning_kiosk", false))
                            put("lockOnAdminDisable", prefs.getBoolean("lock_on_admin_disable", false))
                            put("turnScreenOffOnLock", prefs.getBoolean(com.example.util.DeviceAdminHelper.PREF_TURN_SCREEN_OFF_ON_LOCK, false))
                            put("geofenceEnabled", geofenceEnabled)
                            if (safeLat != null && safeLng != null) {
                                put("safeZoneLat", safeLat)
                                put("safeZoneLng", safeLng)
                            }
                            put("safeZoneRadiusMeters", safeRadius)
                        })
                        put("fleetSummary", JSONArray().apply {
                            devices.forEach { d ->
                                put(JSONObject().apply {
                                    put("id", d.id)
                                    put("name", d.name)
                                    put("model", d.model)
                                    put("enrollmentState", d.enrollmentState)
                                    put("provisioningLevel", d.provisioningLevel)
                                })
                            }
                        })
                        put("auditLogCount", auditLogs.size)
                    }
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toString(2).toByteArray(Charsets.UTF_8))
                    } ?: error("Could not open output stream")
                    prefs.edit().putLong("last_local_backup_ms", now).apply()
                    now to "Configuration exported (${devices.size} device record(s), ${auditLogs.size} audit entries noted)."
                } catch (e: Exception) {
                    null to "Export failed: ${e.message}"
                }
            }
            if (result.first != null) {
                lastExportMs = result.first!!
                statusBanner = true to result.second
                viewModel.triggerLocalBackup()
                Toast.makeText(context, "Backup JSON exported successfully.", Toast.LENGTH_SHORT).show()
            } else {
                statusBanner = false to result.second
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                        input.bufferedReader(Charsets.UTF_8).readText()
                    } ?: error("Could not open backup file")
                    val root = JSONObject(raw)
                    if (root.optString("schema") != "sentinelx_config_backup_v1") {
                        error("Unsupported file format (expected sentinelx_config_backup_v1)")
                    }
                    val policies = root.getJSONObject("policies")
                    prefs.edit()
                        .putBoolean("sim_tamper_lockdown_enabled", policies.optBoolean("simTamperLockdownEnabled", false))
                        .putBoolean("enable_screen_pinning_kiosk", policies.optBoolean("screenPinningKioskEnabled", false))
                        .putBoolean("lock_on_admin_disable", policies.optBoolean("lockOnAdminDisable", false))
                        .putBoolean(com.example.util.DeviceAdminHelper.PREF_TURN_SCREEN_OFF_ON_LOCK, policies.optBoolean("turnScreenOffOnLock", false))
                        .apply()

                    val gfEnabled = policies.optBoolean("geofenceEnabled", true)
                    val gfRadius = policies.optDouble("safeZoneRadiusMeters", 500.0)
                    val hasLatLng = policies.has("safeZoneLat") && policies.has("safeZoneLng")
                    val gfLat = if (hasLatLng) policies.optDouble("safeZoneLat") else null
                    val gfLng = if (hasLatLng) policies.optDouble("safeZoneLng") else null

                    Triple(gfEnabled, gfRadius, gfLat to gfLng)
                } catch (e: Exception) {
                    e.message ?: "Unknown import error"
                }
            }
            if (result is Triple<*, *, *>) {
                val gfEnabled = result.first as Boolean
                val gfRadius = result.second as Double
                @Suppress("UNCHECKED_CAST")
                val coords = result.third as Pair<Double?, Double?>
                viewModel.setGeofenceEnabled(gfEnabled)
                viewModel.setSafeZoneRadius(gfRadius)
                if (coords.first != null && coords.second != null) {
                    viewModel.setSafeZoneCenter(coords.first!!, coords.second!!)
                }
                statusBanner = true to "Policies & geofence settings restored from backup file."
                Toast.makeText(context, "Configuration restored!", Toast.LENGTH_SHORT).show()
            } else {
                statusBanner = false to "Import failed: $result"
            }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f), RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Configuration Backup & Restore",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Exports real SentinelX policy rules, geofence coordinates & fleet summary to a JSON file you control (secrets & PINs are never exported).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                            )
                        }
                        Icon(
                            imageVector = Icons.Filled.SaveAlt,
                            contentDescription = "Configuration Backup",
                            tint = EmeraldNeon,
                            modifier = Modifier.size(28.dp)
                        )
                    }

                    Text(
                        text = "LAST EXPORTED: ${if (lastExportMs > 0L) dateFormatter.format(Date(lastExportMs)) else "NEVER"}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (lastExportMs > 0L) EmeraldNeon else Color.Gray,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        item {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Text(
                        text = "What is this for? It saves your MDM admin settings (geofence safe zone, SIM lockdown toggle, screen pinning toggle, and device list) so you can restore them on a replacement Admin phone without reconfiguring everything. It does not upload personal photos or documents.",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                        exportLauncher.launch("sentinelx_backup_$stamp.json")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("export_config_backup_btn")
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Export JSON", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }

                OutlinedButton(
                    onClick = {
                        importLauncher.launch(arrayOf("application/json", "text/*"))
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("import_config_backup_btn")
                ) {
                    Icon(Icons.Filled.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Restore JSON", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        statusBanner?.let { (ok, msg) ->
            item {
                Surface(
                    color = if (ok) EmeraldNeon.copy(alpha = 0.14f) else DangerRed.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (ok) EmeraldNeon else DangerRed),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (ok) EmeraldNeon else DangerRed,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        item {
            Text(
                text = "Current Device & Vault Summary",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), RoundedCornerShape(12.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val usedText = if ((localDevice?.storageUsedGb ?: -1.0) >= 0.0) {
                        "${"%.1f".format(Locale.US, localDevice!!.storageUsedGb)} GB"
                    } else "UNAVAILABLE"
                    val totalText = if ((localDevice?.storageTotalGb ?: -1.0) >= 0.0) {
                        "${"%.1f".format(Locale.US, localDevice!!.storageTotalGb)} GB"
                    } else "UNAVAILABLE"
                    val vaultAvailable = SecureCredentialStore.isAvailable(context)

                    BackupDirMetric(
                        folder = "On-Device Storage Telemetry",
                        files = "Used: $usedText",
                        size = "Capacity: $totalText",
                        status = "Local Only"
                    )
                    BackupDirMetric(
                        folder = "Android Keystore Vault (Never Exported)",
                        files = if (vaultAvailable) "EncryptedSharedPreferences" else "Unavailable",
                        size = "AES-256-GCM",
                        status = if (vaultAvailable) "Protected" else "Unavailable"
                    )
                    BackupDirMetric(
                        folder = "Cloud Fleet Sync",
                        files = "${devices.size} device(s)",
                        size = "${auditLogs.size} local log(s)",
                        status = if (viewModel.sessionClaims.value.role.name != "UNAUTHENTICATED") "Synced" else "Local Only"
                    )
                }
            }
        }

        item {
            Surface(
                color = AlertOrange.copy(alpha = 0.1f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AlertOrange.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Security Note: Owner PIN hashes, SMS shared secrets, and ECDSA verification keys stay strictly inside Android Keystore and are intentionally excluded from exported JSON files.",
                    fontSize = 11.sp,
                    color = AlertOrange,
                    lineHeight = 15.sp,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }
}

@Composable
fun BackupDirMetric(folder: String, files: String, size: String, status: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(text = folder, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Text(text = "$files • $size", fontSize = 11.sp, color = Color.Gray)
        }
        Box(
            modifier = Modifier
                .background(
                    when (status) {
                        "Protected", "Synced" -> EmeraldNeon.copy(alpha = 0.15f)
                        else -> Color.Gray.copy(alpha = 0.15f)
                    },
                    RoundedCornerShape(4.dp)
                )
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                text = status.uppercase(),
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = when (status) {
                    "Protected", "Synced" -> EmeraldNeon
                    else -> Color.Gray
                }
            )
        }
    }
}
