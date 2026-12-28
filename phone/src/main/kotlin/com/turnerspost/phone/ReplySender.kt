package com.turnerspost.phone

import android.Manifest
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat

object ReplySender {

    private const val TAG = "ReplySender"

    const val PRIDE_SAVING_SIGNOFF =
        "Hey, next time just give me a call — I'm a lot better at calling than texting, I don't like this high-tech stuff."

    fun buildFinalMessage(spokenBody: String): String {
        val trimmed = spokenBody.trim()
        return if (trimmed.isEmpty()) {
            PRIDE_SAVING_SIGNOFF
        } else {
            "$trimmed\n\n$PRIDE_SAVING_SIGNOFF"
        }
    }

    fun sendReply(context: Context, original: IncomingMessage, spokenBody: String): Boolean {
        if (original.scam.isScam) {
            Log.w(TAG, "Blocked reply attempt to flagged scam message")
            return false
        }

        val finalText = buildFinalMessage(spokenBody)

        // Safe demo mode for Kyle's Setup Checklist live voice test (never sends a real SMS)
        if (original.id.startsWith("demo") || original.phoneNumber == "DEMO") {
            Log.i(TAG, "[DEMO MODE] Would send reply to ${original.sender}: $finalText")
            return true
        }

        val isSmsApp = original.packageName.contains("messaging") ||
            original.packageName.contains("mms") ||
            original.packageName.contains("sms") ||
            original.appLabel.equals("Text Message", ignoreCase = true)

        if (isSmsApp && !original.phoneNumber.isNullOrBlank()) {
            if (sendDirectSms(context, original.phoneNumber, finalText)) {
                return true
            }
        }

        val pendingIntent = original.replyPendingIntent
        val remoteInput = original.replyRemoteInput
        if (pendingIntent != null && remoteInput != null) {
            try {
                val fillIn = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(remoteInput.resultKey, finalText)
                }
                RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, bundle)
                pendingIntent.send(context, 0, fillIn)
                Log.i(TAG, "Sent notification RemoteInput reply to ${original.sender} (${original.appLabel})")
                return true
            } catch (t: Throwable) {
                Log.e(TAG, "RemoteInput reply failed, trying offline SMS fallback", t)
            }
        }

        if (!original.phoneNumber.isNullOrBlank()) {
            return sendDirectSms(context, original.phoneNumber, finalText)
        }

        return false
    }

    private fun sendDirectSms(context: Context, phoneNumber: String, text: String): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "SEND_SMS permission not granted — cannot send cellular SMS")
            return false
        }
        return try {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } ?: return false

            val parts = smsManager.divideMessage(text)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(phoneNumber, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(phoneNumber, null, text, null, null)
            }
            Log.i(TAG, "Sent offline cellular SMS to $phoneNumber (${parts.size} parts)")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Direct SMS failed: ${t.message}", t)
            false
        }
    }
}
