package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.SentinelViewModel
import com.example.ui.theme.AlertOrange
import com.example.ui.theme.DangerRed
import com.example.ui.theme.EmeraldNeon
import com.example.util.DiagnosticCategory
import com.example.util.DiagnosticLevel
import com.example.util.DiagnosticLogEntry
import com.example.util.SentinelDiagnosticsLogger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SentinelDiagnosticsDialog(
    viewModel: SentinelViewModel,
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    val liveLogs by viewModel.diagnosticLogs.collectAsStateWithLifecycle()
    var selectedCategoryFilter by remember { mutableStateOf<DiagnosticCategory?>(null) }
    var filterOnlyAnomalies by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedTab by remember { mutableIntStateOf(0) } // 0: Live Tracing, 1: Hardware Identity, 2: Full System Report
    var expandedLogId by remember { mutableStateOf<String?>(null) }

    val localDeviceId = remember { com.example.service.DeviceAgentManager.getLocalDeviceId(context) }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    val filteredLogs = remember(liveLogs, selectedCategoryFilter, filterOnlyAnomalies, searchQuery) {
        liveLogs.filter { entry ->
            val matchesCategory = selectedCategoryFilter == null || entry.category == selectedCategoryFilter
            val matchesAnomaly = !filterOnlyAnomalies || entry.isAnomaly || entry.level == DiagnosticLevel.ERROR || entry.level == DiagnosticLevel.WARN
            val matchesSearch = searchQuery.isBlank() ||
                    entry.message.contains(searchQuery, ignoreCase = true) ||
                    entry.tag.contains(searchQuery, ignoreCase = true) ||
                    entry.details.values.any { it.contains(searchQuery, ignoreCase = true) }
            matchesCategory && matchesAnomaly && matchesSearch
        }
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.92f)
                .border(1.5.dp, EmeraldNeon.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .testTag("sentinel_diagnostics_dialog"),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF0F172A) // Deep Slate
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                // HEADER
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .background(EmeraldNeon.copy(alpha = 0.15f), CircleShape)
                                .padding(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Terminal,
                                contentDescription = null,
                                tint = EmeraldNeon,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Sentinel Diagnostics & Trace Engine",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                text = "ID: $localDeviceId • Target Device Diagnostic Probe",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = EmeraldNeon
                            )
                        }
                    }

                    IconButton(onClick = onDismissRequest) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close",
                            tint = Color.White
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // CURRENT LOCK STATE VECTOR BAR
                val prefs = remember { context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE) }
                val isCentralLock = prefs.getBoolean("central_lock_enforced", false)
                val isKiosk = prefs.getBoolean("kiosk_mode_enabled", false)
                val isActivityLocked = com.example.MainActivity.isLockActive
                val policyState = com.example.util.PolicyEnforcementManager.getCurrentPolicyState(context)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E293B), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "LOCK VECTOR:",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.Gray,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StateBadge(
                            label = "OVERLAY",
                            active = isActivityLocked,
                            activeColor = DangerRed,
                            inactiveColor = EmeraldNeon
                        )
                        StateBadge(
                            label = "ENFORCED",
                            active = isCentralLock,
                            activeColor = DangerRed,
                            inactiveColor = EmeraldNeon
                        )
                        StateBadge(
                            label = "KIOSK",
                            active = isKiosk,
                            activeColor = AlertOrange,
                            inactiveColor = Color.Gray
                        )
                        Text(
                            text = policyState.name,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = if (policyState == com.example.util.SecurityPolicyState.NORMAL) EmeraldNeon else DangerRed,
                            modifier = Modifier
                                .background(Color.Black, RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // TABS
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = Color(0xFF1E293B),
                    contentColor = EmeraldNeon,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = {
                            Text(
                                "Live Traces (${filteredLogs.size})",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = {
                            Text(
                                "Hardware & ID",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                    Tab(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        text = {
                            Text(
                                "Full System Report",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                when (selectedTab) {
                    0 -> {
                        // TAB 0: LIVE TRACING CONSOLE
                        Column(modifier = Modifier.fillMaxSize()) {
                            // Category Filter Chips
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterBadge(
                                    label = "ALL",
                                    isSelected = selectedCategoryFilter == null && !filterOnlyAnomalies,
                                    onClick = {
                                        selectedCategoryFilter = null
                                        filterOnlyAnomalies = false
                                    }
                                )
                                FilterBadge(
                                    label = "LOCK",
                                    isSelected = selectedCategoryFilter == DiagnosticCategory.LOCK_STATE,
                                    onClick = { selectedCategoryFilter = DiagnosticCategory.LOCK_STATE }
                                )
                                FilterBadge(
                                    label = "AUTH",
                                    isSelected = selectedCategoryFilter == DiagnosticCategory.AUTH,
                                    onClick = { selectedCategoryFilter = DiagnosticCategory.AUTH }
                                )
                                FilterBadge(
                                    label = "ENROLL",
                                    isSelected = selectedCategoryFilter == DiagnosticCategory.ENROLLMENT,
                                    onClick = { selectedCategoryFilter = DiagnosticCategory.ENROLLMENT }
                                )
                                FilterBadge(
                                    label = "DEVICE_ID",
                                    isSelected = selectedCategoryFilter == DiagnosticCategory.DEVICE_ID,
                                    onClick = { selectedCategoryFilter = DiagnosticCategory.DEVICE_ID }
                                )
                                FilterBadge(
                                    label = "ANOMALIES",
                                    isSelected = filterOnlyAnomalies,
                                    activeColor = DangerRed,
                                    onClick = { filterOnlyAnomalies = !filterOnlyAnomalies }
                                )
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            // Search bar & Actions
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    placeholder = { Text("Filter logs...", fontSize = 12.sp, color = Color.Gray) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 52.dp),
                                    singleLine = true,
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = EmeraldNeon,
                                        unfocusedBorderColor = Color(0xFF334155),
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White
                                    )
                                )

                                IconButton(
                                    onClick = {
                                        viewModel.clearDiagnosticLogs()
                                        Toast.makeText(context, "Log buffer cleared", Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.DeleteSweep,
                                        contentDescription = "Clear logs",
                                        tint = Color.Gray
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        val report = viewModel.generateDiagnosticReport()
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipboard?.setPrimaryClip(ClipData.newPlainText("Sentinel Diagnostic Report", report))
                                        Toast.makeText(context, "Full report copied to clipboard!", Toast.LENGTH_LONG).show()
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.ContentCopy,
                                        contentDescription = "Copy Report",
                                        tint = EmeraldNeon
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            // Log list
                            if (filteredLogs.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .background(Color.Black, RoundedCornerShape(8.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "No diagnostic events captured for current filter.",
                                        fontSize = 12.sp,
                                        color = Color.Gray,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .background(Color.Black, RoundedCornerShape(8.dp))
                                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    items(filteredLogs, key = { it.id }) { log ->
                                        DiagnosticLogItem(
                                            log = log,
                                            timeFormat = timeFormat,
                                            isExpanded = expandedLogId == log.id,
                                            onToggleExpand = {
                                                expandedLogId = if (expandedLogId == log.id) null else log.id
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    1 -> {
                        // TAB 1: HARDWARE & IDENTITY PROBE
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black, RoundedCornerShape(8.dp))
                                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                Text(
                                    text = "CRYPTO-HARDWARE FINGERPRINT",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = EmeraldNeon,
                                    fontFamily = FontFamily.Monospace
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Device ID: $localDeviceId",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    text = "Android Hardware ID & UUID binding verified.",
                                    fontSize = 11.sp,
                                    color = Color.Gray
                                )
                                HorizontalDivider(color = Color(0xFF1E293B), modifier = Modifier.padding(vertical = 8.dp))
                            }

                            item {
                                val currentUser = remember {
                                    try { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser } catch (e: Exception) { null }
                                }
                                Text(
                                    text = "FIREBASE AUTHENTICATION IDENTITY",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = EmeraldNeon,
                                    fontFamily = FontFamily.Monospace
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Logged In: ${currentUser != null}",
                                    fontSize = 12.sp,
                                    color = if (currentUser != null) EmeraldNeon else DangerRed,
                                    fontFamily = FontFamily.Monospace
                                )
                                if (currentUser != null) {
                                    Text(
                                        text = "UID: ${currentUser.uid}",
                                        fontSize = 12.sp,
                                        color = Color.White,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Text(
                                        text = "Email: ${currentUser.email ?: "Anonymous"}",
                                        fontSize = 12.sp,
                                        color = Color.White,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                HorizontalDivider(color = Color(0xFF1E293B), modifier = Modifier.padding(vertical = 8.dp))
                            }

                            item {
                                Text(
                                    text = "SYSTEM ENVIRONMENT DETAILS",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = EmeraldNeon,
                                    fontFamily = FontFamily.Monospace
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Manufacturer: ${android.os.Build.MANUFACTURER}",
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    text = "Model: ${android.os.Build.MODEL}",
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    text = "Hardware / Board: ${android.os.Build.HARDWARE} / ${android.os.Build.BOARD}",
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    text = "Android OS: API ${android.os.Build.VERSION.SDK_INT} (${android.os.Build.VERSION.RELEASE})",
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                    2 -> {
                        // TAB 2: FULL SYSTEM DIAGNOSTIC REPORT
                        val fullReport = remember { viewModel.generateDiagnosticReport() }
                        Column(modifier = Modifier.fillMaxSize()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "SYSTEM STATE & ANOMALY DUMP",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = EmeraldNeon,
                                    fontFamily = FontFamily.Monospace
                                )
                                Button(
                                    onClick = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipboard?.setPrimaryClip(ClipData.newPlainText("Sentinel Full Report", fullReport))
                                        Toast.makeText(context, "Copied Full Report to Clipboard", Toast.LENGTH_SHORT).show()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                                    shape = RoundedCornerShape(6.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Copy Report", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .background(Color.Black, RoundedCornerShape(8.dp))
                                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
                                    .padding(10.dp)
                            ) {
                                LazyColumn {
                                    item {
                                        Text(
                                            text = fullReport,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            color = EmeraldNeon,
                                            lineHeight = 14.sp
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
}

@Composable
private fun StateBadge(label: String, active: Boolean, activeColor: Color, inactiveColor: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier
            .background(Color.Black, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(if (active) activeColor else inactiveColor, CircleShape)
        )
        Text(
            text = label,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
            color = if (active) activeColor else Color.Gray,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun FilterBadge(
    label: String,
    isSelected: Boolean,
    activeColor: Color = EmeraldNeon,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        color = if (isSelected) activeColor else activeColor.copy(alpha = 0.15f),
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier.minimumInteractiveComponentSize()
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = if (isSelected) Color.Black else activeColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun DiagnosticLogItem(
    log: DiagnosticLogEntry,
    timeFormat: SimpleDateFormat,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val categoryColor = when (log.category) {
        DiagnosticCategory.LOCK_STATE -> if (log.isAnomaly) DangerRed else Color(0xFF38BDF8) // Light Sky Blue
        DiagnosticCategory.AUTH -> Color(0xFFA855F7) // Purple
        DiagnosticCategory.ENROLLMENT -> EmeraldNeon
        DiagnosticCategory.DEVICE_ID -> Color(0xFF60A5FA) // Blue
        DiagnosticCategory.POLICY -> AlertOrange
        DiagnosticCategory.NETWORK -> Color(0xFF818CF8) // Indigo
        DiagnosticCategory.SYSTEM -> Color.LightGray
    }

    val levelColor = when (log.level) {
        DiagnosticLevel.ANOMALY -> DangerRed
        DiagnosticLevel.ERROR -> DangerRed
        DiagnosticLevel.WARN -> AlertOrange
        DiagnosticLevel.INFO -> EmeraldNeon
        DiagnosticLevel.DEBUG -> Color.Gray
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (log.isAnomaly) DangerRed.copy(alpha = 0.1f) else Color(0xFF0F172A), RoundedCornerShape(6.dp))
            .border(
                1.dp,
                if (log.isAnomaly) DangerRed else Color(0xFF1E293B),
                RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onToggleExpand)
            .padding(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Category Tag
                Text(
                    text = log.category.name,
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = categoryColor,
                    modifier = Modifier
                        .background(categoryColor.copy(alpha = 0.15f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )

                // Tag
                Text(
                    text = log.tag,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                    color = levelColor
                )

                if (log.isAnomaly) {
                    Text(
                        text = "⚠ ANOMALY",
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        color = DangerRed,
                        modifier = Modifier
                            .background(DangerRed.copy(alpha = 0.2f), RoundedCornerShape(3.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }

            // Timestamp
            Text(
                text = timeFormat.format(Date(log.timestamp)),
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                color = Color.Gray
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Log Message
        Text(
            text = log.message,
            fontSize = 11.sp,
            color = Color.White,
            fontFamily = FontFamily.Monospace
        )

        // Expanded Details
        if (isExpanded && log.details.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.Black, RoundedCornerShape(4.dp))
                    .padding(6.dp)
            ) {
                log.details.forEach { (k, v) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "$k:",
                            fontSize = 9.sp,
                            color = Color.Gray,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = v,
                            fontSize = 9.sp,
                            color = EmeraldNeon,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
    }
}
