package com.example.ui.components

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.data.DeviceEntity
import com.example.ui.theme.AlertOrange
import com.example.ui.theme.DangerRed
import com.example.ui.theme.EmeraldNeon
import com.example.util.SmsCommandManager

/**
 * Direct, non-simulated Offline SMS Command Center for SentinelX.
 * Allows pairing a 32-byte (64 hex char) HMAC-SHA256 secret locally between two phones,
 * granting SEND_SMS / RECEIVE_SMS permissions, and sending signed SX2 LOCK / UNLOCK SMS commands.
 */
@Composable
fun OfflineSmsCommandCard(
    devices: List<DeviceEntity>,
    localDeviceId: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val remoteDevices = remember(devices, localDeviceId) {
        devices.filter { it.id != localDeviceId }
    }
    var selectedTargetId by remember(remoteDevices) {
        mutableStateOf(remoteDevices.firstOrNull()?.id ?: "manual_sms_target")
    }
    var targetPhone by remember(selectedTargetId) {
        mutableStateOf(SmsCommandManager.getTargetDevicePhoneNumber(context, selectedTargetId))
    }
    var secretInput by remember(selectedTargetId) {
        mutableStateOf(SmsCommandManager.getTargetDeviceSmsSecret(context, selectedTargetId))
    }
    var localReceiverSecret by remember {
        mutableStateOf(SmsCommandManager.getDeviceSharedSecret(context).orEmpty())
    }
    var allowedSenderInput by remember {
        mutableStateOf(SmsCommandManager.getAuthorizedSenders(context).joinToString(", "))
    }
    var statusFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var showReceiverSetup by remember { mutableStateOf(false) }

    var hasSendSms by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasReceiveSms by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        hasSendSms = result[Manifest.permission.SEND_SMS] ?: (
            ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED
            )
        hasReceiveSms = result[Manifest.permission.RECEIVE_SMS] ?: (
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED
            )
    }

    val hasValidTargetSecret = secretInput.trim().length == 64 &&
        secretInput.trim().all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .testTag("offline_sms_command_center_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .background(EmeraldNeon.copy(alpha = 0.16f), CircleShape)
                            .padding(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Sms,
                            contentDescription = "Offline SMS Commands",
                            tint = EmeraldNeon,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "Offline SMS Command Center",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Send real signed SX2 LOCK / UNLOCK SMS to another phone",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                    }
                }
            }

            // Permission status strip
            Surface(
                color = if (hasSendSms && hasReceiveSms) EmeraldNeon.copy(alpha = 0.12f) else AlertOrange.copy(alpha = 0.12f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SEND_SMS: ${if (hasSendSms) "OK" else "MISSING"}  •  RECEIVE_SMS: ${if (hasReceiveSms) "OK" else "MISSING"}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = if (hasSendSms && hasReceiveSms) EmeraldNeon else AlertOrange,
                        modifier = Modifier.weight(1f)
                    )
                    if (!hasSendSms || !hasReceiveSms) {
                        TextButton(
                            onClick = {
                                smsPermissionLauncher.launch(
                                    arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS)
                                )
                            },
                            modifier = Modifier.testTag("grant_sms_permissions_btn")
                        ) {
                            Text("Grant", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                        }
                    }
                }
            }

            // Target selector chips (if enrolled remote devices exist + Manual Phone option)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedTargetId == "manual_sms_target",
                    onClick = { selectedTargetId = "manual_sms_target" },
                    label = { Text("Direct Phone #", fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                    modifier = Modifier.testTag("sms_target_manual_chip")
                )
                remoteDevices.forEach { dev ->
                    FilterChip(
                        selected = selectedTargetId == dev.id,
                        onClick = { selectedTargetId = dev.id },
                        label = { Text(dev.name, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                    )
                }
            }

            OutlinedTextField(
                value = targetPhone,
                onValueChange = { value ->
                    targetPhone = value
                    SmsCommandManager.setTargetDevicePhoneNumber(context, selectedTargetId, value)
                },
                label = { Text("Target Phone Number (e.g. +2547...)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sms_center_phone_input")
            )

            OutlinedTextField(
                value = secretInput,
                onValueChange = { value ->
                    secretInput = value.trim()
                },
                label = { Text("Shared HMAC Secret (64 hex chars)") },
                supportingText = {
                    Text(
                        text = if (hasValidTargetSecret) {
                            "Valid 32-byte secret ready — paste the exact same secret into the target phone."
                        } else {
                            "Tap Generate Secret below, then copy the same secret to the target phone's Receiver Setup."
                        },
                        fontSize = 10.sp
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sms_center_secret_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val generated = SmsCommandManager.generateSharedSecret()
                        secretInput = generated
                        SmsCommandManager.setTargetDeviceSmsSecret(context, selectedTargetId, generated)
                        statusFeedback = true to "New 64-hex shared secret generated and saved to Keystore Vault."
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("sms_generate_secret_btn")
                ) {
                    Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Generate", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                OutlinedButton(
                    onClick = {
                        if (secretInput.trim().length == 64) {
                            try {
                                SmsCommandManager.setTargetDeviceSmsSecret(context, selectedTargetId, secretInput)
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("SentinelX SMS Secret", secretInput.trim()))
                                statusFeedback = true to "Secret saved & copied! Paste it into the other phone's Receiver Setup."
                            } catch (e: Exception) {
                                statusFeedback = false to "Invalid secret: ${e.message}"
                            }
                        } else {
                            statusFeedback = false to "Secret must be exactly 64 hex characters (32 bytes)."
                        }
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("sms_save_copy_secret_btn")
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Save & Copy", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        if (targetPhone.trim().isBlank()) {
                            statusFeedback = false to "Enter the target phone number first."
                            return@Button
                        }
                        if (!hasValidTargetSecret) {
                            statusFeedback = false to "Generate or paste a valid 64-hex shared secret first."
                            return@Button
                        }
                        SmsCommandManager.setTargetDevicePhoneNumber(context, selectedTargetId, targetPhone)
                        SmsCommandManager.setTargetDeviceSmsSecret(context, selectedTargetId, secretInput)
                        SmsCommandManager.sendSmsCommand(context, selectedTargetId, "LOCK") { ok, msg ->
                            statusFeedback = ok to msg
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("sms_send_lock_btn")
                ) {
                    Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("SEND SMS LOCK", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                Button(
                    onClick = {
                        if (targetPhone.trim().isBlank()) {
                            statusFeedback = false to "Enter the target phone number first."
                            return@Button
                        }
                        if (!hasValidTargetSecret) {
                            statusFeedback = false to "Generate or paste a valid 64-hex shared secret first."
                            return@Button
                        }
                        SmsCommandManager.setTargetDevicePhoneNumber(context, selectedTargetId, targetPhone)
                        SmsCommandManager.setTargetDeviceSmsSecret(context, selectedTargetId, secretInput)
                        SmsCommandManager.sendSmsCommand(context, selectedTargetId, "UNLOCK") { ok, msg ->
                            statusFeedback = ok to msg
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldNeon, contentColor = Color.Black),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("sms_send_unlock_btn")
                ) {
                    Icon(Icons.Filled.LockOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("SEND SMS UNLOCK", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            statusFeedback?.let { (ok, msg) ->
                Surface(
                    color = if (ok) EmeraldNeon.copy(alpha = 0.12f) else DangerRed.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, if (ok) EmeraldNeon.copy(alpha = 0.5f) else DangerRed.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (ok) EmeraldNeon else DangerRed,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

            TextButton(
                onClick = { showReceiverSetup = !showReceiverSetup },
                modifier = Modifier.fillMaxWidth().testTag("sms_toggle_receiver_setup_btn")
            ) {
                Icon(
                    imageVector = if (showReceiverSetup) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Configure THIS Phone as SMS Receiver",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            if (showReceiverSetup) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = localReceiverSecret,
                        onValueChange = { localReceiverSecret = it.trim() },
                        label = { Text("This Phone's Receiver Secret (64 hex chars)") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().testTag("sms_receiver_secret_input")
                    )
                    OutlinedTextField(
                        value = allowedSenderInput,
                        onValueChange = { allowedSenderInput = it },
                        label = { Text("Allowed Admin Sender Numbers (comma-separated)") },
                        placeholder = { Text("+2547..., +1...") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().testTag("sms_allowed_senders_input")
                    )
                    Button(
                        onClick = {
                            try {
                                if (localReceiverSecret.isNotBlank()) {
                                    SmsCommandManager.saveDeviceSharedSecret(context, localReceiverSecret)
                                }
                                val senders = allowedSenderInput.split(",")
                                    .map { it.trim() }
                                    .filter { it.isNotBlank() }
                                    .toSet()
                                SmsCommandManager.setAuthorizedSenders(context, senders)
                                statusFeedback = true to "Receiver secret & allowed sender list saved in Android Keystore."
                            } catch (e: Exception) {
                                statusFeedback = false to "Failed saving receiver config: ${e.message}"
                            }
                        },
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sms_save_receiver_btn")
                    ) {
                        Text("Save Receiver Setup", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
