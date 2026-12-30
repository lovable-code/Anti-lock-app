package com.example.ui.components

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.receiver.SentinelDeviceAdminReceiver
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberMultiplePermissionsState

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun EducationalPermissionsDialog(
    showDialog: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!showDialog) return

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasOverlayPermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else true
        )
    }

    var isAdminActive by remember {
        mutableStateOf(
            try {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                dpm?.isAdminActive(ComponentName(context, SentinelDeviceAdminReceiver::class.java)) == true
            } catch (e: Throwable) {
                false
            }
        )
    }

    // Refresh state when coming back from system settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Settings.canDrawOverlays(context)
                } else true
                isAdminActive = try {
                    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                    dpm?.isAdminActive(ComponentName(context, SentinelDeviceAdminReceiver::class.java)) == true
                } catch (e: Throwable) {
                    false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val permissionsToRequest = remember {
        val list = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        list
    }

    val permissionsState = rememberMultiplePermissionsState(permissions = permissionsToRequest)

    val singlePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Accompanist and local state will update automatically
    }

    val cameraGranted = permissionsState.permissions.find { it.permission == Manifest.permission.CAMERA }?.status?.isGranted == true
    val locationGranted = permissionsState.permissions.filter {
        it.permission == Manifest.permission.ACCESS_FINE_LOCATION || it.permission == Manifest.permission.ACCESS_COARSE_LOCATION
    }.any { it.status.isGranted }
    val notificationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        permissionsState.permissions.find { it.permission == Manifest.permission.POST_NOTIFICATIONS }?.status?.isGranted == true
    } else true

    val allGranted = cameraGranted && locationGranted && notificationGranted && hasOverlayPermission && isAdminActive

    val dismissAndSaveChoice = {
        context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("user_dismissed_permissions_dialog", true)
            .apply()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = dismissAndSaveChoice,
        modifier = modifier.testTag("educational_permissions_dialog"),
        shape = RoundedCornerShape(20.dp),
        containerColor = Color(0xFF0F172A),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f), CircleShape)
                        .padding(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Security,
                        contentDescription = "Security Shield",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Column {
                    Text(
                        text = "SECURITY ACCESS RATIONALE",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                        letterSpacing = 0.8.sp
                    )
                    Text(
                        text = if (allGranted) "All Permissions Granted" else "Configure individual or bulk security policies",
                        fontSize = 11.sp,
                        color = if (allGranted) Color(0xFF34D399) else Color.Gray
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "SentinelX protects your device against theft and unauthorized tampering. You can grant access individually or all at once. The app will adapt safely even if some permissions are omitted.",
                    fontSize = 12.sp,
                    color = Color.LightGray,
                    lineHeight = 16.sp
                )

                // Rationale Card 1: Camera
                PermissionRationaleCard(
                    title = "Camera Security (Intruder Snapshot)",
                    description = "Captures automatic silent security snapshots when wrong PIN attempts or tamper events occur.",
                    icon = Icons.Filled.PhotoCamera,
                    isGranted = cameraGranted,
                    actionText = if (cameraGranted) "Granted" else "Allow Camera",
                    onAction = if (cameraGranted) null else {
                        { singlePermissionLauncher.launch(Manifest.permission.CAMERA) }
                    },
                    testTag = "camera_rationale_card"
                )

                // Rationale Card 2: Location
                PermissionRationaleCard(
                    title = "Location Tracking (Lost Mode GPS)",
                    description = "Tracks real-time GPS telemetry to pinpoint lost or stolen hardware on admin console maps.",
                    icon = Icons.Filled.MyLocation,
                    isGranted = locationGranted,
                    actionText = if (locationGranted) "Granted" else "Allow Location",
                    onAction = if (locationGranted) null else {
                        { singlePermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }
                    },
                    testTag = "location_rationale_card"
                )

                // Rationale Card 3: Display Over Other Apps
                PermissionRationaleCard(
                    title = "Display Over Apps (System Alert Lock)",
                    description = "Draws the impenetrable anti-theft lockdown barrier over all applications when Lost Mode is activated.",
                    icon = Icons.Filled.Layers,
                    isGranted = hasOverlayPermission,
                    actionText = if (hasOverlayPermission) "Granted" else "Enable Overlay",
                    onAction = if (hasOverlayPermission) null else {
                        {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                try {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    context.startActivity(intent)
                                } catch (e: Throwable) {
                                    Toast.makeText(context, "Please enable Overlay in App Settings", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                    testTag = "overlay_rationale_card"
                )

                // Rationale Card 4: Device Admin
                PermissionRationaleCard(
                    title = "Device Administrator (Remote Policy)",
                    description = "Enforces remote lockdown, camera disable policies, and wipes data if maximum failed attempts are reached.",
                    icon = Icons.Filled.AdminPanelSettings,
                    isGranted = isAdminActive,
                    actionText = if (isAdminActive) "Activated" else "Activate Admin",
                    onAction = if (isAdminActive) null else {
                        {
                            try {
                                val componentName = ComponentName(context, SentinelDeviceAdminReceiver::class.java)
                                val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                                    putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName)
                                    putExtra(
                                        android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                        "SentinelX requires Device Admin to enforce remote device lock and security policies."
                                    )
                                }
                                context.startActivity(intent)
                            } catch (e: Throwable) {
                                Toast.makeText(context, "Could not open Device Admin settings", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    testTag = "admin_rationale_card"
                )

                // Rationale Card 5: Notifications (Android 13+)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PermissionRationaleCard(
                        title = "Security Notifications",
                        description = "Displays persistent protection status and immediate alerts when remote lock commands arrive.",
                        icon = Icons.Filled.NotificationsActive,
                        isGranted = notificationGranted,
                        actionText = if (notificationGranted) "Granted" else "Allow Notifications",
                        onAction = if (notificationGranted) null else {
                            { singlePermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                        },
                        testTag = "notifications_rationale_card"
                    )
                }

                // Privacy Commitment Note
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = "Encrypted",
                            tint = Color(0xFF10B981),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Adaptive Security Architecture: Sentinel-X gracefully operates in standard or restricted mode even if optional permissions are declined.",
                            fontSize = 10.sp,
                            color = Color(0xFF94A3B8),
                            lineHeight = 13.sp
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (allGranted) {
                Button(
                    onClick = dismissAndSaveChoice,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                    modifier = Modifier.testTag("permissions_granted_close_btn")
                ) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("All Authorized (Continue)", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = {
                        // Request runtime permissions in one batch safely (does NOT fire multiple settings activities)
                        permissionsState.launchMultiplePermissionRequest()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.testTag("grant_permissions_request_btn")
                ) {
                    Icon(Icons.Filled.SecurityUpdateGood, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Grant Runtime Permissions", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        try {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(intent)
                        } catch (e: Throwable) {
                            Toast.makeText(context, "Could not open App Settings", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.testTag("open_settings_permissions_btn")
                ) {
                    Text("App Info", fontSize = 11.sp, color = Color.Gray)
                }
                TextButton(
                    onClick = dismissAndSaveChoice,
                    modifier = Modifier.testTag("dismiss_permissions_btn")
                ) {
                    Text(if (allGranted) "Close" else "Continue (Adaptive Mode)", fontSize = 11.sp, color = Color.White)
                }
            }
        }
    )
}

@Composable
private fun PermissionRationaleCard(
    title: String,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isGranted: Boolean,
    actionText: String,
    onAction: (() -> Unit)? = null,
    testTag: String
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isGranted) Color(0xFF064E3B).copy(alpha = 0.35f) else Color(0xFF1E293B)
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (isGranted) Color(0xFF10B981).copy(alpha = 0.5f) else Color.White.copy(alpha = 0.1f),
                RoundedCornerShape(12.dp)
            )
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .background(
                            if (isGranted) Color(0xFF10B981).copy(alpha = 0.2f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                            CircleShape
                        )
                        .padding(8.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = if (isGranted) Color(0xFF10B981) else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = title,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                        )

                        Surface(
                            color = if (isGranted) Color(0xFF10B981).copy(alpha = 0.2f) else Color(0xFF334155),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(
                                text = if (isGranted) "AUTHORIZED" else "PENDING",
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                color = if (isGranted) Color(0xFF34D399) else Color(0xFFF59E0B),
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(3.dp))

                    Text(
                        text = description,
                        fontSize = 11.sp,
                        color = Color.LightGray.copy(alpha = 0.8f),
                        lineHeight = 14.sp
                    )

                    if (!isGranted && onAction != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        FilledTonalButton(
                            onClick = onAction,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier
                                .align(Alignment.End)
                                .heightIn(min = 48.dp)
                        ) {
                            Text(actionText, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}
