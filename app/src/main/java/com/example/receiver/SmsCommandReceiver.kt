package com.example.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.example.util.SmsCommandManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * BroadcastReceiver for android.provider.Telephony.SMS_RECEIVED.
 * Reassembles multi-part SMS messages and delegates to SmsCommandManager off the main thread.
 * Ignores any non-matching message silently without crashing or logging secrets.
 */
class SmsCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            return
        }

        val candidates: List<Pair<String, String>> = try {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (messages.isNullOrEmpty()) return

            // Group parts by originating address in case of multi-part messages
            messages
                .groupBy { it.originatingAddress ?: "UNKNOWN" }
                .mapNotNull { (sender, parts) ->
                    val fullBody = parts.joinToString("") { it.messageBody ?: "" }
                    if (fullBody.startsWith("SX", ignoreCase = true)) sender to fullBody else null
                }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing incoming SMS intent", e)
            return
        }

        if (candidates.isEmpty()) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                for ((sender, fullBody) in candidates) {
                    val maskedSender = if (sender.length > 4) "***${sender.takeLast(4)}" else "***"
                    Log.i(TAG, "Received potential SentinelX SMS command from $maskedSender")
                    val result = SmsCommandManager.processIncomingSms(appContext, fullBody, sender)
                    Log.i(TAG, "SmsCommand processed: ${result::class.simpleName}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling incoming SMS command", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "SmsCommandReceiver"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

