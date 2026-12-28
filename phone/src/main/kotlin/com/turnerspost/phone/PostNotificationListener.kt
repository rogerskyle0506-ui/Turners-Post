package com.turnerspost.phone

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.UUID

class PostNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        Log.i(TAG, "Notification listener connected — scanning active alerts & unread SMS")
        runCatching {
            activeNotifications?.forEach { processNotification(it) }
        }
        scanUnreadSmsInbox(this)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (activeInstance === this) activeInstance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        processNotification(sbn)
    }

    private fun processNotification(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (pkg == applicationContext.packageName) return
        if (sbn.isOngoing) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val appLabel = SUPPORTED_APPS[pkg] ?: run {
            val isMsgCategory = notification.category == Notification.CATEGORY_MESSAGE ||
                notification.category == Notification.CATEGORY_SOCIAL
            val hasReply = findReplyAction(notification) != null
            if (!isMsgCategory && !hasReply) return
            resolveAppLabel(pkg)
        }

        val messagingStyle = runCatching {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        }.getOrNull()

        val lastStyleMsg = messagingStyle?.messages?.lastOrNull()
        val extras = notification.extras

        val sender = lastStyleMsg?.person?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Unknown Sender"

        val body = lastStyleMsg?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return

        if (body.matches(Regex("^\\d+\\s+new\\s+messages?$", RegexOption.IGNORE_CASE))) return

        val replyPair = findReplyAction(notification)
        val personUri = lastStyleMsg?.person?.uri
        val phoneNumber = extractPhoneFromUri(personUri) ?: resolvePhoneNumber(this, sender)

        val msg = IncomingMessage(
            id = UUID.randomUUID().toString().substring(0, 8),
            notificationKey = sbn.key,
            packageName = pkg,
            appLabel = appLabel,
            sender = sender,
            phoneNumber = phoneNumber,
            body = body,
            timestamp = sbn.postTime,
            replyPendingIntent = replyPair?.first,
            replyRemoteInput = replyPair?.second
        )

        MessageQueueStore.enqueue(msg)
    }

    private fun extractPhoneFromUri(uri: String?): String? {
        if (uri.isNullOrBlank()) return null
        if (uri.startsWith("tel:", ignoreCase = true)) {
            return uri.removePrefix("tel:").trim().takeIf { it.length >= 7 }
        }
        return null
    }

    private fun findReplyAction(notification: Notification): Pair<PendingIntent, RemoteInput>? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            val input = inputs.firstOrNull { it.allowFreeFormInput } ?: continue
            val pi = action.actionIntent ?: continue
            return pi to input
        }
        return null
    }

    private fun resolveAppLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            "Message"
        }
    }

    fun clearTrackedNotifications() {
        runCatching {
            activeNotifications?.forEach { sbn ->
                if (SUPPORTED_APPS.containsKey(sbn.packageName) ||
                    sbn.notification?.category == Notification.CATEGORY_MESSAGE ||
                    sbn.notification?.category == Notification.CATEGORY_SOCIAL
                ) {
                    cancelNotification(sbn.key)
                }
            }
        }
    }

    companion object {
        private const val TAG = "PostNotificationListener"
        private const val FOURTEEN_DAYS_MS = 14L * 24L * 60L * 60L * 1000L

        @Volatile
        var activeInstance: PostNotificationListener? = null

        private val SUPPORTED_APPS = mapOf(
            "com.google.android.apps.messaging" to "Text Message",
            "com.android.mms" to "Text Message",
            "com.samsung.android.messaging" to "Text Message",
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp",
            "com.facebook.orca" to "Facebook Messenger",
            "com.facebook.katana" to "Facebook",
            "com.facebook.lite" to "Facebook",
            "org.thoughtcrime.securesms" to "Signal",
            "org.telegram.messenger" to "Telegram",
            "com.instagram.android" to "Instagram"
        )

        /**
         * Reads unread cellular SMS newer than BOTH 14 days ago AND the last time Brian tapped RED (DONE).
         * Prevents zombie re-loading of already-cleared SMS while still catching new SMS across reboots.
         */
        fun scanUnreadSmsInbox(context: Context) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
                != PackageManager.PERMISSION_GRANTED
            ) return

            val fourteenDaysAgo = System.currentTimeMillis() - FOURTEEN_DAYS_MS
            val cutoff = maxOf(fourteenDaysAgo, MessageQueueStore.getLastClearedSmsEpochMs())
            var cursor: Cursor? = null
            try {
                cursor = context.contentResolver.query(
                    Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                    "${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.DATE} > ?",
                    arrayOf(cutoff.toString()),
                    "${Telephony.Sms.DATE} ASC"
                )
                while (cursor != null && cursor.moveToNext()) {
                    val address = cursor.getString(0)?.trim() ?: continue
                    val body = cursor.getString(1)?.trim() ?: continue
                    val date = cursor.getLong(2)
                    val displayName = resolveContactNameByNumber(context, address) ?: address
                    MessageQueueStore.enqueue(
                        IncomingMessage(
                            id = UUID.randomUUID().toString().substring(0, 8),
                            notificationKey = null,
                            packageName = "com.google.android.apps.messaging",
                            appLabel = "Text Message",
                            sender = displayName,
                            phoneNumber = address,
                            body = body,
                            timestamp = date
                        )
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Unread SMS inbox scan note: ${t.message}")
            } finally {
                cursor?.close()
            }
        }

        fun resolvePhoneNumber(context: Context, sender: String): String? {
            val cleanedDigits = sender.replace(Regex("[^+0-9]"), "")
            if (cleanedDigits.length >= 7) return cleanedDigits
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED
            ) return null

            var cursor: Cursor? = null
            return try {
                cursor = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?",
                    arrayOf(sender),
                    null
                )
                if (cursor != null && cursor.moveToFirst()) cursor.getString(0) else null
            } catch (_: Throwable) {
                null
            } finally {
                cursor?.close()
            }
        }

        private fun resolveContactNameByNumber(context: Context, number: String): String? {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED
            ) return null
            var cursor: Cursor? = null
            return try {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(number)
                )
                cursor = context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null
                )
                if (cursor != null && cursor.moveToFirst()) cursor.getString(0) else null
            } catch (_: Throwable) {
                null
            } finally {
                cursor?.close()
            }
        }
    }
}
