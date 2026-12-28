package com.turnerspost.phone

import android.app.PendingIntent
import android.app.RemoteInput
import com.turnerspost.shared.OntarioScamDetector
import com.turnerspost.shared.ScamAssessment
import com.turnerspost.shared.TeleprompterChunker

data class IncomingMessage(
    val id: String,
    val notificationKey: String?,
    val packageName: String,
    val appLabel: String,
    val sender: String,
    val phoneNumber: String?,
    val body: String,
    val timestamp: Long,
    val replyPendingIntent: PendingIntent? = null,
    val replyRemoteInput: RemoteInput? = null
) {
    val scam: ScamAssessment = OntarioScamDetector.analyze(sender, body)
    val chunks: List<String> = TeleprompterChunker.splitIntoChunks(body, maxWordsPerChunk = 6)

    fun canReply(): Boolean {
        if (scam.isScam) return false
        return (replyPendingIntent != null && replyRemoteInput != null) || !phoneNumber.isNullOrBlank()
    }
}
