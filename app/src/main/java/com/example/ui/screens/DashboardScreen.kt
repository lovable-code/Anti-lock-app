package com.example.ui.screens
import androidx.compose.ui.graphics.asImageBitmap


import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.DeviceEntity
import com.example.ui.SentinelViewModel
import com.example.ui.theme.EmeraldNeon
import com.example.ui.theme.DangerRed
import com.example.ui.theme.AlertOrange
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.delay
import androidx.compose.ui.text.font.FontFamily
import com.example.util.DeviceDiagnosticHelper
import com.example.util.UsageStatsHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.Circle as MapCircle
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapType
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: SentinelViewModel,
    devices: List<DeviceEntity>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var selectedDevice by remember { mutableStateOf<DeviceEntity?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    
    val prefs = remember { context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE) }
    var userDismissedPermissions by remember {
        mutableStateOf(prefs.getBoolean("user_dismissed_permissions_dialog", false))
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var isCameraPermitted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var isLocationPermitted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
    }
    var isOverlayPermitted by remember {
        mutableStateOf(Build.VERSION.SDK_INT < Build.VERSION_CODES.M || android.provider.Settings.canDrawOverlays(context))
    }
    var isAdminPermitted by remember {
        mutableStateOf(
            try {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                dpm?.isAdminActive(android.content.ComponentName(context, com.example.receiver.SentinelDeviceAdminReceiver::class.java)) == true
            } catch (_: Throwable) {
                false
            }
        )
    }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                isCameraPermitted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                isLocationPermitted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                isOverlayPermitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || android.provider.Settings.canDrawOverlays(context)
                isAdminPermitted = try {
                    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                    dpm?.isAdminActive(android.content.ComponentName(context, com.example.receiver.SentinelDeviceAdminReceiver::class.java)) == true
                } catch (_: Throwable) {
                    false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val hasMissingPermissions = !isCameraPermitted || !isLocationPermitted || !isOverlayPermitted || !isAdminPermitted

    var showPermissionsDialog by remember { 
        mutableStateOf(hasMissingPermissions && !userDismissedPermissions) 
    }


    // Diagnostic Remote Management States
    val diagnosticReport by viewModel.diagnosticReport.collectAsStateWithLifecycle()
    var showDiagnosticDialog by remember { mutableStateOf(false) }

    // Device Enrollment Dialog States
    var showEnrollDialog by remember { mutableStateOf(false) }
    var newDeviceName by remember { mutableStateOf("") }
    var newDeviceModel by remember { mutableStateOf("") }
    var newDeviceManufacturer by remember { mutableStateOf("") }

    // Device Unenrollment Confirmation State
    var showUnenrollConfirmDialog by remember { mutableStateOf(false) }

    // If no device is selected, default to the local device
    LaunchedEffect(devices) {
        if (selectedDevice == null && devices.isNotEmpty()) {
            selectedDevice = devices.find { it.id == viewModel.localDeviceId } ?: devices.first()
        } else if (selectedDevice != null) {
            // keep it updated
            selectedDevice = devices.find { it.id == selectedDevice?.id }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Current Logged-in Profile & Sentinel Role Claims
        item {
            val sessionClaims by viewModel.sessionClaims.collectAsStateWithLifecycle()
            val isSparkModeActive by viewModel.isSparkModeActive.collectAsStateWithLifecycle()
            val sparkFreeModeEnabled by viewModel.sparkFreeModeEnabled.collectAsStateWithLifecycle()
            val cloudStatusMessage by viewModel.cloudStatusMessage.collectAsStateWithLifecycle()
            val isCloudBusy by viewModel.isCloudBusy.collectAsStateWithLifecycle()
            val currentUser = remember(sessionClaims) {
                try { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser } catch (_: Exception) { null }
            }
            if (currentUser != null) {
                val roleLabel = when {
                    sessionClaims.role != com.example.security.SentinelRole.UNAUTHENTICATED -> sessionClaims.role.name
                    isSparkModeActive || sparkFreeModeEnabled -> "FREE FIRESTORE (OWNER)"
                    else -> "NO ADMIN ROLE CLAIM"
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha=0.3f), RoundedCornerShape(12.dp))
                ) {
                    Column(modifier = Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text("Current Profile • $roleLabel", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                                Text(currentUser.email ?: currentUser.uid.take(16), fontWeight = FontWeight.Bold, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                            }
                            Button(
                                onClick = {
                                    try { com.google.firebase.auth.FirebaseAuth.getInstance().signOut() } catch (e: Exception) { Log.w("DashboardScreen", "Sign-out failed", e) }
                                    viewModel.refreshSessionClaims(false)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = DangerRed)
                            ) {
                                Text("LOG OUT", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        if (sessionClaims.role == com.example.security.SentinelRole.UNAUTHENTICATED) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(
                                        text = if (sparkFreeModeEnabled) "Free Spark Mode (Direct Firestore)" else "Enterprise Mode (Cloud Functions)",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = if (sparkFreeModeEnabled) {
                                            "No billing card needed. Sign in with the same email on both phones after publishing firestore.rules."
                                        } else {
                                            "Requires Blaze plan & deployed Cloud Functions v2 backend."
                                        },
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                    )
                                }
                                Switch(
                                    checked = sparkFreeModeEnabled,
                                    onCheckedChange = { viewModel.setSparkFreeModeEnabled(it) },
                                    modifier = Modifier.testTag("spark_free_mode_switch")
                                )
                            }

                            if (!sparkFreeModeEnabled) {
                                OutlinedButton(
                                    enabled = !isCloudBusy,
                                    onClick = {
                                        viewModel.bootstrapAdminRole { _, message ->
                                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().testTag("bootstrap_admin_role_btn")
                                ) {
                                    Text(
                                        text = if (isCloudBusy) "Provisioning Admin Claim..." else "Activate Admin Role Claim",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        if (!cloudStatusMessage.isNullOrBlank()) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth().clickable { viewModel.dismissCloudStatusMessage() }
                            ) {
                                Text(
                                    text = cloudStatusMessage ?: "",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Adaptive Security Banner when permissions are pending
        if (hasMissingPermissions) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, AlertOrange.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        .clickable { showPermissionsDialog = true }
                        .testTag("adaptive_security_mode_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .padding(14.dp)
                            .fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(AlertOrange.copy(alpha = 0.15f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = "Adaptive Security",
                                tint = AlertOrange,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "ADAPTIVE SECURITY MODE ACTIVE",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = AlertOrange,
                                fontFamily = FontFamily.Monospace
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Some security permissions are pending. SentinelX is operating safely in resilient mode without crashing. Tap to configure full hardware security.",
                                fontSize = 11.sp,
                                color = Color.LightGray,
                                lineHeight = 14.sp
                            )
                        }
                        TextButton(
                            onClick = { showPermissionsDialog = true },
                            colors = ButtonDefaults.textButtonColors(contentColor = AlertOrange)
                        ) {
                            Text("Configure", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Anti-Theft Protection Policy & Data Privacy Card
        item {
            Text(
                text = "Inspired by Branton",
                color = MaterialTheme.colorScheme.primary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = EmeraldNeon.copy(alpha = 0.06f)
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, EmeraldNeon.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(EmeraldNeon.copy(alpha = 0.15f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = "Security Shield",
                                tint = EmeraldNeon,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Anti-Theft Security Policy",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = EmeraldNeon
                            )
                            Text(
                                text = "Voluntary Safety Enrollment Active",
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "SentinelX is engineered strictly for safety and physical theft protection. In the event of device snatching or emergency loss, the system enables remote locking and real-time location tracking.",
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PrivacyTip,
                            contentDescription = "Privacy Verified",
                            tint = EmeraldNeon,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Absolute Data Privacy: This application does not collect, sell, or transmit user files, contacts, or personal data. Enrollment is completely voluntary.",
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Overall Security Shield Section
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "SentinelX Threat Shield",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "All devices monitored & cryptographically verified",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = "Shield Verified",
                            tint = EmeraldNeon,
                            modifier = Modifier.size(28.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(24.dp))

                    // Big Circular Health Score Ring
                    val score = selectedDevice?.healthScore ?: 94
                    val scoreColor = when {
                        score >= 90 -> EmeraldNeon
                        score >= 70 -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.error
                    }

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(140.dp)
                            .background(MaterialTheme.colorScheme.background, CircleShape)
                            .border(3.dp, scoreColor.copy(alpha = 0.2f), CircleShape)
                            .border(6.dp, scoreColor, CircleShape)
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "$score%",
                                style = MaterialTheme.typography.headlineLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = scoreColor,
                                fontSize = 36.sp
                            )
                            Text(
                                text = "HEALTH SCORE",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = when {
                            score >= 90 -> "Secure Environment"
                            score >= 70 -> "Warnings Detected"
                            else -> "Critical Threat Action Required"
                        },
                        fontWeight = FontWeight.Bold,
                        color = scoreColor,
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }

        // Persistent Foreground Service Active Banner
        item {
            val isServiceRunning by com.example.service.SentinelForegroundService.isServiceRunningFlow.collectAsStateWithLifecycle()
            val context = LocalContext.current

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (isServiceRunning) EmeraldNeon.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        if (isServiceRunning) EmeraldNeon.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f),
                        RoundedCornerShape(16.dp)
                    )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(
                                    if (isServiceRunning) EmeraldNeon.copy(alpha = 0.2f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                                    CircleShape
                                )
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = if (isServiceRunning) Icons.Filled.CloudDone else Icons.Filled.CloudOff,
                                contentDescription = "Foreground Service",
                                tint = if (isServiceRunning) EmeraldNeon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Persistent Security Service",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isServiceRunning) "Foreground channel active • Listening for background lock commands" else "Service paused • Remote lock commands suspended",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    Switch(
                        checked = isServiceRunning,
                        onCheckedChange = { checked ->
                            if (checked) {
                                com.example.service.SentinelForegroundService.startService(context)
                            } else {
                                if (com.example.util.PolicyEnforcementManager.isPolicyLocked(context) ||
                                    com.example.util.PolicyEnforcementManager.isDeviceOwner(context)
                                ) {
                                    Toast.makeText(
                                        context,
                                        "Security service cannot be stopped while locked or running as Device Owner.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    com.example.service.SentinelForegroundService.stopService(context)
                                }
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = EmeraldNeon
                        ),
                        modifier = Modifier.testTag("toggle_foreground_service_switch")
                    )
                }
            }
        }

        // -------------------------------------------------------------
        // SYSTEM SHIELD: SECURE KIOSK SYSTEM ENFORCER
        // -------------------------------------------------------------
        item {
            val isKioskEnabled by viewModel.isKioskModeEnabled.collectAsStateWithLifecycle()
            val context = LocalContext.current

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .border(
                        1.5.dp,
                        if (isKioskEnabled) EmeraldNeon.copy(alpha = 0.5f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        RoundedCornerShape(16.dp)
                    )
                    .testTag("kiosk_system_card")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(if (isKioskEnabled) EmeraldNeon.copy(alpha = 0.15f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = if (isKioskEnabled) Icons.Filled.VerifiedUser else Icons.Filled.AdminPanelSettings,
                                contentDescription = "Kiosk System Enforcer",
                                tint = if (isKioskEnabled) EmeraldNeon else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Persistent Kiosk Mode",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isKioskEnabled) "PERMANENT LOCKDOWN ACTIVE • All system gestures are blocked. This device is now a dedicated Sentinel station. Disable this to restore normal phone usage." else "Persistent Kiosk Mode • Convert this device into a dedicated security terminal. Standard navigation (Home, Back, Recents) will be completely blocked regardless of the lock state.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    Switch(
                        checked = isKioskEnabled,
                        onCheckedChange = { checked ->
                            viewModel.setKioskModeEnabled(checked)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = EmeraldNeon
                        ),
                        modifier = Modifier.testTag("toggle_kiosk_mode_switch")
                    )
                }
            }
        }

        // -------------------------------------------------------------
        // USAGE INTELLIGENCE: ENHANCED LOCK RELIABILITY
        // -------------------------------------------------------------
        item {
            val context = LocalContext.current
            var isUsageGranted by remember { mutableStateOf(UsageStatsHelper.isUsageAccessGranted(context)) }

            // Refresh state when returning from settings
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        isUsageGranted = UsageStatsHelper.isUsageAccessGranted(context)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isUsageGranted) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f) else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.1f)
                ),
                shape = RoundedCornerShape(16.dp),
                border = if (!isUsageGranted) androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)) else null
            ) {
                Row(
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .background(if (isUsageGranted) MaterialTheme.colorScheme.primary.copy(alpha = 0.1f) else MaterialTheme.colorScheme.error.copy(alpha = 0.1f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = if (isUsageGranted) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                contentDescription = "Usage Intelligence",
                                tint = if (isUsageGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(16.dp))
                        Column {
                            Text(
                                text = "Intelligent Lock Guard",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isUsageGranted) "SMART LOCKING ACTIVE • App uses Usage Stats to distinguish between bypass attempts and authorized system dialogs." else "Incomplete Security • Grant Usage Access to allow the app to recognize biometric prompts and system dialogs correctly.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    if (!isUsageGranted) {
                        Button(
                            onClick = {
                                val intent = android.content.Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                                Toast.makeText(context, "Grant 'SentinelX' usage access", Toast.LENGTH_LONG).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.testTag("grant_usage_access_button")
                        ) {
                            Text("Grant", color = Color.White)
                        }
                    } else {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Access Granted",
                            tint = EmeraldNeon,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }

        // -------------------------------------------------------------
        // UNRESTRICTED BACKGROUND EXECUTION (BATTERY OPTIMIZATION)
        // -------------------------------------------------------------
        item {
            val context = LocalContext.current
            val powerManager = remember { context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager }
            var isIgnoringBatteryOptimizations by remember {
                mutableStateOf(
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && powerManager != null) {
                        powerManager.isIgnoringBatteryOptimizations(context.packageName)
                    } else true
                )
            }

            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && powerManager != null) {
                            isIgnoringBatteryOptimizations = powerManager.isIgnoringBatteryOptimizations(context.packageName)
                        }
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isIgnoringBatteryOptimizations) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f) else AlertOrange.copy(alpha = 0.12f)
                ),
                shape = RoundedCornerShape(16.dp),
                border = if (!isIgnoringBatteryOptimizations) androidx.compose.foundation.BorderStroke(1.dp, AlertOrange.copy(alpha = 0.5f)) else null
            ) {
                Row(
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .background(if (isIgnoringBatteryOptimizations) EmeraldNeon.copy(alpha = 0.1f) else AlertOrange.copy(alpha = 0.1f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = if (isIgnoringBatteryOptimizations) Icons.Filled.BatteryChargingFull else Icons.Filled.BatteryAlert,
                                contentDescription = "Battery Optimization",
                                tint = if (isIgnoringBatteryOptimizations) EmeraldNeon else AlertOrange,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(16.dp))
                        Column {
                            Text(
                                text = "Background Persistence (Battery Whitelist)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isIgnoringBatteryOptimizations) "UNRESTRICTED BACKGROUND ACTIVE • System battery saver will not kill SentinelX daemon when the phone is locked." else "Recommended • Disable battery optimizations to prevent Android OEM task-killers from freezing the remote lock receiver.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    if (!isIgnoringBatteryOptimizations) {
                        Button(
                            onClick = {
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                                    try {
                                        val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                            data = Uri.parse("package:${context.packageName}")
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        val fallback = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                        }
                                        context.startActivity(fallback)
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AlertOrange, contentColor = Color.Black),
                            modifier = Modifier.testTag("request_battery_opt_button")
                        ) {
                            Text("Disable", fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Battery Whitelisted",
                            tint = EmeraldNeon,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }

        // -------------------------------------------------------------
        // MANAGED AGENT CONNECTION: LINK TO ADMIN CONSOLE
        // -------------------------------------------------------------
        item {
            val isDeviceManaged by viewModel.isDeviceManaged.collectAsStateWithLifecycle()
            val adminPairingCode by viewModel.adminPairingCode.collectAsStateWithLifecycle()
            val context = LocalContext.current
            var pairingInput by remember { mutableStateOf("") }

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .border(
                        1.5.dp,
                        if (isDeviceManaged) EmeraldNeon.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                        RoundedCornerShape(16.dp)
                    )
                    .testTag("managed_agent_card")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(if (isDeviceManaged) EmeraldNeon.copy(alpha = 0.15f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = if (isDeviceManaged) Icons.Filled.Link else Icons.Filled.LinkOff,
                                contentDescription = "Managed Agent Connection",
                                tint = if (isDeviceManaged) EmeraldNeon else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Managed Agent Peer Binding",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isDeviceManaged) "CONNECTED • Managed Agent of Admin Phone" else "STANDALONE MODE • Unlinked",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isDeviceManaged) EmeraldNeon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                            )
                        }
                    }

                    if (!isDeviceManaged) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Cloud Enrollment via One-Time Token / QR:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = EmeraldNeon)
                                Text("1. On the Admin Console, open Admin Dashboard -> 'Pair / Enroll Device' to mint a signed one-time Cloud Functions enrollment token.", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f))
                                Text("2. Scan the QR code or paste the enrollment token below to bind this device with an isolated DEVICE token & ECDSA P-256 verification key.", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f))
                            }
                        }

                        OutlinedTextField(
                            value = pairingInput,
                            onValueChange = { pairingInput = it.trim() },
                            label = { Text("Cloud Enrollment Token or sentinelx:// URI") },
                            placeholder = { Text("Paste one-time enrollment token") },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = EmeraldNeon,
                                focusedLabelColor = EmeraldNeon
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("pairing_token_request_input")
                        )

                        Button(
                            onClick = {
                                if (pairingInput.trim().length >= 4) {
                                    viewModel.linkDeviceToAdmin(pairingInput.trim()) { success, message ->
                                        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                                        if (success) {
                                            pairingInput = ""
                                        }
                                    }
                                } else {
                                    android.widget.Toast.makeText(context, "Please enter a valid pairing code.", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EmeraldNeon,
                                contentColor = Color.Black
                            ),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("request_enrollment_btn")
                        ) {
                            Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Request Connection & Bind Agent", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "This device is registered and cryptographically bound to Admin Pairing Token: '$adminPairingCode'. This device receives and processes remote locks, real-time tracking requests, and hardware commands.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                            )

                            Button(
                                onClick = {
                                    viewModel.unlinkDeviceFromAdmin()
                                    android.widget.Toast.makeText(context, "Device unlinked successfully. Standalone mode restored.", android.widget.Toast.LENGTH_SHORT).show()
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                ),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("unlink_agent_btn")
                            ) {
                                Icon(Icons.Filled.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Sever Remote Link & Revert to Standalone", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // -------------------------------------------------------------
        // INTERACTIVE KIOSK LOCK SCREEN TESTER & SYSTEM SHIELD CONSOLE
        // -------------------------------------------------------------
        item {
            var countdownSeconds by remember { mutableStateOf(-1) }
            val context = LocalContext.current

            LaunchedEffect(countdownSeconds) {
                if (countdownSeconds > 0) {
                    delay(1000)
                    countdownSeconds--
                } else if (countdownSeconds == 0) {
                    countdownSeconds = -1
                    // Trigger remote lock command locally on local device
                    viewModel.triggerRemoteCommand(viewModel.localDeviceId, "LOCK_DEVICE")
                }
            }

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.5.dp,
                        if (countdownSeconds >= 0) DangerRed else MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                        RoundedCornerShape(16.dp)
                    )
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .background(if (countdownSeconds >= 0) DangerRed.copy(alpha = 0.15f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), CircleShape)
                                    .padding(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (countdownSeconds >= 0) Icons.Filled.Timer else Icons.Filled.Lock,
                                    contentDescription = "Lock Tester",
                                    tint = if (countdownSeconds >= 0) DangerRed else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "Lock & Swipe Bypass Tester",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Verify persistent lockout, home-swipe blocker & secure heartbeat loop",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    if (countdownSeconds >= 0) {
                        Surface(
                            color = DangerRed.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    color = DangerRed,
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "ENFORCING LOCKOUT IN $countdownSeconds SECONDS...",
                                    color = DangerRed,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    } else {
                        Button(
                            onClick = { countdownSeconds = 5 },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (countdownSeconds >= 0) DangerRed else EmeraldNeon,
                                contentColor = Color.Black
                            ),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("dashboard_test_lock_btn")
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "EXECUTE EMERGENCY LOCK (5S COUNTDOWN)",
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        // Educational Permissions Rationale Card
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f), CircleShape)
                                .padding(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VerifiedUser,
                                contentDescription = "Camera & Location Access",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Camera & Location Permissions",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Educational dialog explaining why access is required",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }

                    Button(
                        onClick = { showPermissionsDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.testTag("dashboard_permissions_btn")
                    ) {
                        Text("Explain Access", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Enrolled Devices List Title & Enrollment Controls
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Enrolled Devices (${devices.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            viewModel.pruneStaleAndSimulatedDevices { count ->
                                Toast.makeText(context, if (count > 0) "Pruned $count stale/simulated device(s)" else "Fleet list clean. No stale devices found.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.testTag("prune_stale_devices_btn")
                    ) {
                        Icon(
                            Icons.Filled.DeleteSweep,
                            contentDescription = "Clean Stale Devices",
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    OutlinedButton(
                        onClick = { showEnrollDialog = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = EmeraldNeon),
                        modifier = Modifier.testTag("enroll_new_device_btn")
                    ) {
                        Icon(Icons.Filled.AddLink, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Enroll Device", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Horizontal Enrolled Devices Row
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                devices.forEach { device ->
                    val isSelected = selectedDevice?.id == device.id
                    val borderAlpha = if (isSelected) 1f else 0.1f
                    val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface

                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .width(160.dp)
                            .height(118.dp)
                            .border(if (isSelected) 2.dp else 1.dp, borderColor.copy(alpha = borderAlpha), RoundedCornerShape(12.dp))
                            .clickable { selectedDevice = device }
                            .testTag("device_card_${device.id}")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (device.model.contains("Tablet", ignoreCase = true)) Icons.Filled.TabletAndroid else Icons.Filled.PhoneAndroid,
                                    contentDescription = "Device Type",
                                    tint = if (device.isOnline) EmeraldNeon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                                    modifier = Modifier.size(20.dp)
                                )
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(if (device.isOnline) EmeraldNeon else Color.Gray, CircleShape)
                                )
                            }

                            Column {
                                Text(
                                    text = if (device.id == viewModel.localDeviceId) "This Device" else device.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1
                                )
                                Text(
                                    text = if (device.id.length > 14) "${device.id.take(6)}...${device.id.takeLast(4)}" else device.id,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                                    maxLines = 1
                                )
                                Text(
                                    text = if (device.isOnline) "Online" else "Offline",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (device.isOnline) EmeraldNeon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Fleet Real-Time GPS Tracking Dashboard Map (Google Maps SDK)
        item {
            var dashboardMapType by remember { mutableStateOf("Satellite") }
            val mapScope = rememberCoroutineScope()
            val initialDev = selectedDevice ?: devices.firstOrNull { it.latitude != null && it.longitude != null }
            val initLat = initialDev?.latitude
            val initLng = initialDev?.longitude
            val hasGpsFix = initLat != null && initLng != null
            val dashboardCameraPosition = rememberCameraPositionState {
                if (initLat != null && initLng != null) {
                    position = CameraPosition.fromLatLngZoom(
                        LatLng(initLat, initLng),
                        14f
                    )
                }
            }

            LaunchedEffect(selectedDevice?.id, selectedDevice?.latitude, selectedDevice?.longitude) {
                val lat = selectedDevice?.latitude
                val lng = selectedDevice?.longitude
                if (lat != null && lng != null) {
                    dashboardCameraPosition.animate(
                        CameraUpdateFactory.newLatLngZoom(
                            LatLng(lat, lng),
                            15f
                        )
                    )
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                    .testTag("dashboard_google_maps_card")
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Header Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f), CircleShape)
                                    .padding(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Map,
                                    contentDescription = "Google Maps SDK",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "Fleet Real-Time GPS Telemetry",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Google Maps SDK • ${devices.size} Device(s) Tracked",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = EmeraldNeon,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        // Map type toggle chips
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf("Satellite", "Normal", "Terrain").forEach { type ->
                                val isSel = dashboardMapType == type
                                Surface(
                                    color = if (isSel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clickable { dashboardMapType = type }
                                ) {
                                    Text(
                                        text = type.uppercase(),
                                        color = if (isSel) Color.White else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                        fontSize = 8.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Embedded GoogleMap container
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(12.dp))
                    ) {
                        if (!hasGpsFix) {
                            Box(
                                modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        imageVector = Icons.Filled.LocationOff,
                                        contentDescription = "Location unavailable",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "No location data available",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            val mapProperties = remember(dashboardMapType) {
                                MapProperties(
                                    mapType = when (dashboardMapType) {
                                        "Satellite" -> MapType.SATELLITE
                                        "Terrain" -> MapType.TERRAIN
                                        else -> MapType.NORMAL
                                    }
                                )
                            }
                            val mapUiSettings = remember {
                                MapUiSettings(
                                    zoomControlsEnabled = false,
                                    compassEnabled = true,
                                    myLocationButtonEnabled = false,
                                    mapToolbarEnabled = false
                                )
                            }
                            GoogleMap(
                                modifier = Modifier.fillMaxSize(),
                                cameraPositionState = dashboardCameraPosition,
                                properties = mapProperties,
                                uiSettings = mapUiSettings
                            ) {
                                // Accuracy radius circle for active device
                                selectedDevice?.let { dev ->
                                    val lat = dev.latitude
                                    val lng = dev.longitude
                                    if (lat != null && lng != null) {
                                        MapCircle(
                                            center = LatLng(lat, lng),
                                            radius = (dev.locationAccuracyMeters.toDouble()).coerceAtLeast(20.0),
                                            fillColor = Color(0xFF4285F4).copy(alpha = 0.2f),
                                            strokeColor = Color(0xFF4285F4),
                                            strokeWidth = 2f
                                        )
                                    }
                                }

                                // Marker for each device in fleet
                                devices.forEach { dev ->
                                    val devLat = dev.latitude
                                    val devLng = dev.longitude
                                    if (devLat != null && devLng != null) {
                                        key(dev.id) {
                                            Marker(
                                                state = rememberUpdatedMarkerState(position = LatLng(devLat, devLng)),
                                                title = "${dev.name} [${if (dev.isOnline) "Online" else "Offline"}]",
                                                snippet = "Lat: ${"%.5f".format(devLat)}, Lng: ${"%.5f".format(devLng)} • ${if (dev.batteryPercentage >= 0) "${dev.batteryPercentage}% Batt" else "Batt N/A"}",
                                                onClick = {
                                                    selectedDevice = dev
                                                    false
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // Floating map quick controls (Zoom in, Zoom out, Center selected)
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                FloatingActionButton(
                                    onClick = {
                                        selectedDevice?.let { dev ->
                                            val lat = dev.latitude
                                            val lng = dev.longitude
                                            if (lat != null && lng != null) {
                                                mapScope.launch {
                                                    dashboardCameraPosition.animate(
                                                        CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 15f)
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    containerColor = Color.Black.copy(alpha = 0.8f),
                                    contentColor = Color.White,
                                    modifier = Modifier.size(48.dp),
                                    shape = CircleShape
                                ) {
                                    Icon(Icons.Filled.MyLocation, contentDescription = "Center Selected", modifier = Modifier.size(18.dp))
                                }
                                FloatingActionButton(
                                    onClick = {
                                        mapScope.launch { dashboardCameraPosition.animate(CameraUpdateFactory.zoomIn()) }
                                    },
                                    containerColor = Color.Black.copy(alpha = 0.8f),
                                    contentColor = Color.White,
                                    modifier = Modifier.size(48.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = "Zoom In", modifier = Modifier.size(18.dp))
                                }
                                FloatingActionButton(
                                    onClick = {
                                        mapScope.launch { dashboardCameraPosition.animate(CameraUpdateFactory.zoomOut()) }
                                    },
                                    containerColor = Color.Black.copy(alpha = 0.8f),
                                    contentColor = Color.White,
                                    modifier = Modifier.size(48.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Filled.Remove, contentDescription = "Zoom Out", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Real-Time GPS Coordinates telemetry readouts
                    selectedDevice?.let { dev ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.background, RoundedCornerShape(8.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "TARGET: ${dev.name.uppercase()}",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    color = if (dev.isOnline) EmeraldNeon else Color.LightGray
                                )
                                Text(
                                    text = "LAT: ${dev.latitude?.let { "%.6f".format(it) } ?: "N/A"}  LNG: ${dev.longitude?.let { "%.6f".format(it) } ?: "N/A"}",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = if (dev.locationAccuracyMeters >= 0f) "ACCURACY: ±${dev.locationAccuracyMeters.toInt()}m" else "ACCURACY: UNAVAILABLE",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (dev.isOnline) "LIVE TELEMETRY" else "LAST KNOWN FIX",
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (dev.isOnline) EmeraldNeon else AlertOrange
                                )
                            }
                        }
                    }
                }
            }
        }

        // Selected Device Specification Details
        selectedDevice?.let { device ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), RoundedCornerShape(16.dp))
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Device Specifications",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            if (device.id != viewModel.localDeviceId) {
                                OutlinedButton(
                                    onClick = { showUnenrollConfirmDialog = true },
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.testTag("unenroll_selected_device_btn")
                                ) {
                                    Icon(Icons.Filled.LinkOff, contentDescription = null, modifier = Modifier.size(12.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Unenroll", fontSize = 10.sp)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))

                        // Grid of details
                        val lastContactFmt = remember { SimpleDateFormat("HH:mm:ss (MMM dd)", Locale.getDefault()) }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DetailRow(label = "Hardware Identity (ID)", value = device.id)
                            DetailRow(label = "Manufacturer", value = device.manufacturer)
                            DetailRow(label = "Model Code", value = device.model)
                            DetailRow(label = "OS Version", value = device.androidVersion)
                            DetailRow(label = "Security Patch", value = device.securityPatch, isWarn = device.securityPatch.startsWith("2024"))
                            DetailRow(label = "Network Status", value = device.networkStatus)
                            DetailRow(label = "Last Contact", value = lastContactFmt.format(Date(device.lastActiveTime)))
                        }

                        Spacer(modifier = Modifier.height(16.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                        Spacer(modifier = Modifier.height(16.dp))

                        // Hardware Resource Metrics Gauges
                        Text(
                            text = "Resource Utilization",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(12.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            // Storage gauge
                            HardwareGauge(
                                modifier = Modifier.weight(1f),
                                title = "Storage",
                                total = if (device.storageTotalGb > 0.0) "${device.storageTotalGb} GB" else "UNAVAILABLE",
                                used = if (device.storageUsedGb >= 0.0) "${device.storageUsedGb} GB" else "N/A",
                                pct = if (device.storageTotalGb > 0.0 && device.storageUsedGb >= 0.0) (device.storageUsedGb / device.storageTotalGb).toFloat().coerceIn(0f, 1f) else 0f
                            )

                            // RAM gauge
                            HardwareGauge(
                                modifier = Modifier.weight(1f),
                                title = "RAM",
                                total = if (device.ramTotalGb > 0.0) "${device.ramTotalGb} GB" else "UNAVAILABLE",
                                used = if (device.ramUsedGb >= 0.0) "${device.ramUsedGb} GB" else "N/A",
                                pct = if (device.ramTotalGb > 0.0 && device.ramUsedGb >= 0.0) (device.ramUsedGb / device.ramTotalGb).toFloat().coerceIn(0f, 1f) else 0f
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Battery gauge
                        val hasBattery = device.batteryPercentage >= 0
                        val batteryPct = if (hasBattery) (device.batteryPercentage / 100f).coerceIn(0f, 1f) else 0f
                        HardwareGauge(
                            modifier = Modifier.fillMaxWidth(),
                            title = "Battery Status",
                            total = if (!hasBattery) "UNAVAILABLE" else if (device.isCharging) "Charging" else "Discharging",
                            used = if (hasBattery) "${device.batteryPercentage}%" else "UNAVAILABLE",
                            pct = batteryPct,
                            barColor = if (hasBattery && device.batteryPercentage < 20) MaterialTheme.colorScheme.error else EmeraldNeon
                        )
                    }
                }
            }

        // Remote Management Diagnostic Information Helper Card
        item {
            LaunchedEffect(Unit) {
                if (diagnosticReport == null) {
                    viewModel.refreshDiagnostics()
                }
            }
            val report = diagnosticReport
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, EmeraldNeon.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                    .testTag("device_diagnostics_card")
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .background(EmeraldNeon.copy(alpha = 0.15f), CircleShape)
                                    .padding(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Analytics,
                                    contentDescription = "Diagnostics",
                                    tint = EmeraldNeon,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "Device Diagnostics (Remote Info)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Model, Battery & Android OS telemetry",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                        }

                        IconButton(
                            onClick = { viewModel.refreshDiagnostics() },
                            modifier = Modifier.testTag("refresh_diagnostics_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Refresh Telemetry",
                                tint = EmeraldNeon
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    if (report == null) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = EmeraldNeon)
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DetailRow(
                                label = "Hardware Node ID",
                                value = viewModel.localDeviceId
                            )
                            DetailRow(
                                label = "Device Model",
                                value = "${report.manufacturer} ${report.model} (${report.board})"
                            )
                            DetailRow(
                                label = "Battery Level",
                                value = "${report.batteryLevelPercentage}% • ${report.batteryStatus} (${report.powerSource})"
                            )
                            DetailRow(
                                label = "Android Version",
                                value = "Android ${report.androidVersion} (API ${report.sdkInt})"
                            )
                            DetailRow(
                                label = "Security Patch",
                                value = report.securityPatch,
                                isWarn = report.securityPatch.startsWith("2024")
                            )
                            DetailRow(
                                label = "RAM Utilization",
                                value = "${report.usedRamGb} GB / ${report.totalRamGb} GB"
                            )
                            DetailRow(
                                label = "Storage Utilization",
                                value = "${report.usedStorageGb} GB / ${report.totalStorageGb} GB"
                            )
                            DetailRow(
                                label = "Network Status",
                                value = report.networkStatus
                            )
                            DetailRow(
                                label = "System Uptime",
                                value = report.uptimeFormatted
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        OutlinedButton(
                            onClick = { showDiagnosticDialog = true },
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = EmeraldNeon),
                            modifier = Modifier.testTag("view_diagnostic_report_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Terminal,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Diagnostics & Trace Console", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

            // Installed Application Package Explorer
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), RoundedCornerShape(16.dp))
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Installed Applications",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Icon(
                                imageVector = Icons.Filled.AppSettingsAlt,
                                contentDescription = "Apps Icon",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // App Search text field
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Search system package label...", fontSize = 14.sp) },
                            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search Apps", modifier = Modifier.size(18.dp)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("app_search_input"),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
                            ),
                            shape = RoundedCornerShape(8.dp)
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        // Query list of applications on IO dispatcher to prevent main-thread hitching
                        val rawAppList by produceState<List<com.example.data.AppInfo>>(
                            initialValue = emptyList(),
                            device.id
                        ) {
                            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                viewModel.getLocalInstalledApplications()
                            }
                        }
                        val filteredAppList = remember(rawAppList, searchQuery) {
                            rawAppList.filter { it.name.contains(searchQuery, ignoreCase = true) || it.packageName.contains(searchQuery, ignoreCase = true) }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (filteredAppList.isEmpty()) {
                                Text(
                                    text = "No applications match '$searchQuery'",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                                )
                            } else {
                                filteredAppList.forEach { appName ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Android,
                                            contentDescription = "App Icon",
                                            tint = EmeraldNeon,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text(
                                            text = appName.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    com.example.ui.components.EducationalPermissionsDialog(
        showDialog = showPermissionsDialog,
        onDismiss = { showPermissionsDialog = false }
    )

    // ENROLL NEW CONNECTED DEVICE DIALOG
    if (showEnrollDialog) {
        var enrollTab by remember { mutableStateOf(0) } // 0: Show My QR, 1: Scan Remote QR, 2: Manual Entry
        var remoteTokenInput by remember { mutableStateOf("") }
        var enrollDialogStatus by remember { mutableStateOf<String?>(null) }
        val activeQrUri by viewModel.activeEnrollmentQrUri.collectAsStateWithLifecycle()
        val isCloudBusy by viewModel.isCloudBusy.collectAsStateWithLifecycle()

        AlertDialog(
            onDismissRequest = { showEnrollDialog = false },
            icon = { Icon(Icons.Filled.QrCodeScanner, contentDescription = null, tint = EmeraldNeon) },
            title = {
                Text(
                    text = "Cloud Device Enrollment & Pairing",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                ) {
                    // 3-Way Mode Selector
                    ScrollableTabRow(
                        selectedTabIndex = enrollTab,
                        containerColor = Color.Transparent,
                        divider = {},
                        edgePadding = 0.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Tab(
                            selected = enrollTab == 0,
                            onClick = { enrollTab = 0 },
                            text = { Text("1. Show My QR", fontSize = 10.sp, fontWeight = FontWeight.Bold) },
                            icon = { Icon(Icons.Filled.QrCode, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            modifier = Modifier.testTag("enroll_tab_show_qr")
                        )
                        Tab(
                            selected = enrollTab == 1,
                            onClick = { enrollTab = 1 },
                            text = { Text("2. Scan Remote QR", fontSize = 10.sp, fontWeight = FontWeight.Bold) },
                            icon = { Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            modifier = Modifier.testTag("enroll_tab_scan_qr")
                        )
                        Tab(
                            selected = enrollTab == 2,
                            onClick = { enrollTab = 2 },
                            text = { Text("3. Manual Form", fontSize = 10.sp, fontWeight = FontWeight.Bold) },
                            icon = { Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            modifier = Modifier.testTag("enroll_tab_manual")
                        )
                    }

                    when (enrollTab) {
                        0 -> {
                            // MODE 1: SHOW MY QR CODE (Minted by backend createEnrollmentToken)
                            val currentCode by viewModel.adminPairingCode.collectAsStateWithLifecycle()
                            LaunchedEffect(enrollTab) {
                                if (enrollTab == 0 && currentCode.isBlank()) {
                                    viewModel.requestCloudEnrollmentToken { ok, _, msg ->
                                        if (!ok) enrollDialogStatus = msg
                                    }
                                }
                            }
                            val displayCode = currentCode.ifBlank { if (isCloudBusy) "REQUESTING..." else "NOT_MINTED" }
                            val agentId = viewModel.localDeviceId

                            Text(
                                text = "Mint a cryptographically random backend token for the managed device to scan via '2. Scan Remote QR'.",
                                fontSize = 11.sp,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                            )

                            if (currentCode.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .size(150.dp)
                                        .background(Color.White, RoundedCornerShape(12.dp))
                                        .border(2.dp, EmeraldNeon, RoundedCornerShape(12.dp))
                                        .padding(10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    QRCodeDisplay(
                                        contentString = activeQrUri.ifBlank { "sentinelx://enroll?agent_id=$agentId&token=$currentCode" },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "Admin Node: $agentId",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                                )
                                Text(
                                    text = "Enrollment Token: $displayCode",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (currentCode.isNotBlank()) EmeraldNeon else AlertOrange
                                )
                                if (!enrollDialogStatus.isNullOrBlank()) {
                                    Text(
                                        text = enrollDialogStatus ?: "",
                                        fontSize = 10.sp,
                                        color = AlertOrange,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                TextButton(
                                    enabled = !isCloudBusy,
                                    onClick = {
                                        viewModel.requestCloudEnrollmentToken { ok, _, msg ->
                                            enrollDialogStatus = if (ok) null else msg
                                        }
                                    }
                                ) {
                                    Text("Mint Backend Token", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        1 -> {
                            // MODE 2: SCAN REMOTE QR CODE OR REDEEM TOKEN
                            Text(
                                text = "Point camera at the Admin Console QR code or paste the enrollment token below to redeem via Cloud Functions:",
                                fontSize = 11.sp,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                            )

                            CameraXScannerView(
                                onTokenDetected = { token ->
                                    remoteTokenInput = token
                                }
                            )

                            OutlinedTextField(
                                value = remoteTokenInput,
                                onValueChange = { remoteTokenInput = it },
                                label = { Text("Enrollment Token or QR URI") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("scanned_token_input")
                            )

                            Button(
                                enabled = !isCloudBusy && remoteTokenInput.trim().length >= 6,
                                onClick = {
                                    viewModel.linkDeviceToAdmin(remoteTokenInput) { success, msg ->
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        if (success) {
                                            showEnrollDialog = false
                                        } else {
                                            enrollDialogStatus = msg
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("execute_qr_pairing_btn")
                            ) {
                                Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    if (isCloudBusy) "Redeeming Token..." else "Redeem Token & Bind Device",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                            }
                        }
                        2 -> {
                            // MODE 3: MANUAL ENTRY
                            Text(
                                text = "Enter connected device parameters to register cryptographic agent token manually:",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                            )

                            OutlinedTextField(
                                value = newDeviceName,
                                onValueChange = { newDeviceName = it },
                                label = { Text("Device Name (e.g. Work Phone)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("enroll_device_name_input")
                            )

                            OutlinedTextField(
                                value = newDeviceModel,
                                onValueChange = { newDeviceModel = it },
                                label = { Text("Device Model (e.g. Pixel 8 Pro)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("enroll_device_model_input")
                            )

                            OutlinedTextField(
                                value = newDeviceManufacturer,
                                onValueChange = { newDeviceManufacturer = it },
                                label = { Text("Manufacturer (e.g. Google, Samsung)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("enroll_device_manufacturer_input")
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (enrollTab == 2) {
                    Button(
                        onClick = {
                            val name = if (newDeviceName.isBlank()) "Connected Device" else newDeviceName
                            val model = if (newDeviceModel.isBlank()) "Android Terminal" else newDeviceModel
                            val mfr = if (newDeviceManufacturer.isBlank()) "Android" else newDeviceManufacturer
                            viewModel.enrollNewDevice(name, model, mfr)
                            newDeviceName = ""
                            newDeviceModel = ""
                            newDeviceManufacturer = ""
                            showEnrollDialog = false
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                        modifier = Modifier.testTag("confirm_enroll_device_btn")
                    ) {
                        Text("Complete Enrollment", fontWeight = FontWeight.Bold)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showEnrollDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    // UNENROLL DEVICE CONFIRMATION DIALOG
    if (showUnenrollConfirmDialog) {
        selectedDevice?.let { target ->
        AlertDialog(
            onDismissRequest = { showUnenrollConfirmDialog = false },
            icon = { Icon(Icons.Filled.LinkOff, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = {
                Text(
                    text = "Unenroll Device '${target.name}'?",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Unenrolling this device will revoke its security keys, remove it from the SentinelX network, and disconnect remote lock control.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.unenrollDevice(target.id)
                        showUnenrollConfirmDialog = false
                        selectedDevice = devices.find { it.id == viewModel.localDeviceId }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("confirm_unenroll_btn")
                ) {
                    Text("Revoke & Unenroll", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnenrollConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
        }
    }

    // Diagnostic & Tracing Console Dialog
    if (showDiagnosticDialog) {
        com.example.ui.components.SentinelDiagnosticsDialog(
            viewModel = viewModel,
            onDismissRequest = { showDiagnosticDialog = false }
        )
    }
}

@Composable
fun DetailRow(label: String, value: String, isWarn: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold,
            color = if (isWarn) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
fun HardwareGauge(
    modifier: Modifier = Modifier,
    title: String,
    total: String,
    used: String,
    pct: Float,
    barColor: Color = MaterialTheme.colorScheme.primary
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
            Text(
                text = "$used / $total",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { pct.coerceIn(0f, 1f) },
            color = barColor,
            trackColor = MaterialTheme.colorScheme.background,
            strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
        )
    }
}

@Composable
fun QRCodeDisplay(
    contentString: String,
    modifier: Modifier = Modifier
) {
    val bitmap = remember(contentString) {
        try {
            val writer = com.google.zxing.qrcode.QRCodeWriter()
            val bitMatrix = writer.encode(contentString, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
            val width = bitMatrix.width
            val height = bitMatrix.height
            val bmp = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.RGB_565)
            for (x in 0 until width) {
                for (y in 0 until height) {
                    bmp.setPixel(x, y, if (bitMatrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                }
            }
            bmp.asImageBitmap()
        } catch (e: Exception) {
            null
        }
    }

    if (bitmap != null) {
        androidx.compose.foundation.Image(bitmap = bitmap, contentDescription = "QR Code", modifier = modifier)
    } else {
        Box(modifier = modifier.background(Color.White))
    }
}

@Composable
fun CameraXScannerView(
    onTokenDetected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            hasCameraPermission = granted
        }
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(170.dp)
            .background(Color.Black, RoundedCornerShape(12.dp))
            .border(1.dp, EmeraldNeon, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        if (hasCameraPermission) {
            AndroidView(
                factory = { ctx ->
                    val previewView = PreviewView(ctx)
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    cameraProviderFuture.addListener({
                        try {
                            val cameraProvider = cameraProviderFuture.get()
                            Log.d("CameraScanner", "CameraProvider retrieved successfully")
                            
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val imageAnalysis = androidx.camera.core.ImageAnalysis.Builder()
                                .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            imageAnalysis.setAnalyzer(
                                ContextCompat.getMainExecutor(ctx),
                                com.example.util.QrCodeAnalyzer { token -> 
                                    Log.d("CameraScanner", "QR Code detected: $token")
                                    onTokenDetected(token)
                                    Toast.makeText(ctx, "QR Token Captured: $token", Toast.LENGTH_SHORT).show()
                                }
                            )
                            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                cameraSelector,
                                preview,
                                imageAnalysis
                            )
                            Log.d("CameraScanner", "Camera bound to lifecycle successfully")
                        } catch (e: Exception) {
                            Log.e("CameraScanner", "Camera binding failed: ${e.message}", e)
                            Toast.makeText(ctx, "Camera Error: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                },
                modifier = Modifier.fillMaxSize()
            )

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Filled.CenterFocusWeak,
                        contentDescription = "Scanner Viewfinder",
                        tint = EmeraldNeon,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "LIVE CAMERA FEED ACTIVE • SCANNING QR...",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = EmeraldNeon,
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Camera,
                    contentDescription = null,
                    tint = Color.Gray,
                    modifier = Modifier.size(36.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Camera Permission Required for QR Code Scanning",
                    fontSize = 11.sp,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = { launcher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text("Grant Camera Permission", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

