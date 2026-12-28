package com.turnerspost.phone

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe queue with persistent SMS-clear watermark so tapping RED (DONE)
 * permanently dismisses old unread SMS (even though Android only lets the default
 * SMS app mark system inbox rows as read).
 */
object MessageQueueStore {

    private const val PREFS_NAME = "turners_post_prefs"
    private const val KEY_LAST_CLEARED_MS = "last_cleared_sms_ms"
    private const val MAX_QUEUE_SIZE = 40

    private val lock = Any()
    private val items = CopyOnWriteArrayList<IncomingMessage>()
    private val recentFingerprints = LinkedHashMap<String, Long>()
    private var prefs: SharedPreferences? = null

    private val _countFlow = MutableStateFlow(0)
    val countFlow: StateFlow<Int> = _countFlow.asStateFlow()

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun getLastClearedSmsEpochMs(): Long {
        return prefs?.getLong(KEY_LAST_CLEARED_MS, 0L) ?: 0L
    }

    fun enqueue(msg: IncomingMessage): Boolean {
        val fingerprint = "${msg.packageName}|${msg.sender.lowercase()}|${msg.body.trim().lowercase()}"
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = recentFingerprints[fingerprint]
            if (prev != null && (now - prev) < 180_000L) {
                return false
            }
            recentFingerprints[fingerprint] = now
            if (recentFingerprints.size > 120) {
                val oldestKey = recentFingerprints.entries.first().key
                recentFingerprints.remove(oldestKey)
            }

            if (items.size >= MAX_QUEUE_SIZE) {
                val removed = items.removeAt(0)
                EmmaVoiceEngine.evictMessageCache(removed.id)
            }
            items.add(msg)
            _countFlow.value = items.size
        }

        EmmaVoiceEngine.preBakeMessage(msg)
        return true
    }

    fun snapshot(): List<IncomingMessage> = items.toList()

    fun clearAll() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            items.clear()
            recentFingerprints.clear()
            _countFlow.value = 0
        }
        prefs?.edit()?.putLong(KEY_LAST_CLEARED_MS, now)?.apply()
        EmmaVoiceEngine.clearChunkCache()
    }
}
