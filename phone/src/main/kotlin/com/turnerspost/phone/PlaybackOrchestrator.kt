package com.turnerspost.phone

import android.content.Context
import com.turnerspost.shared.TeleprompterChunker
import com.turnerspost.shared.TvDisplayPayload
import com.turnerspost.shared.TvProtocol
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ScreenMode {
    HOME,
    READING,
    SCAM_WARNING
}

data class CockpitUiState(
    val mode: ScreenMode = ScreenMode.HOME,
    val scamSubLabel: String = "TAP SCREEN FOR NEXT"
)

object PlaybackOrchestrator {

    private const val MAX_COMPOSE_ROUNDS = 6

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(CockpitUiState())
    val uiState: StateFlow<CockpitUiState> = _uiState.asStateFlow()

    private var sessionQueue: List<IncomingMessage> = emptyList()
    private var currentIndex: Int = 0
    private var activeJob: Job? = null

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
    }

    fun onTopSwitchPressed() {
        when (_uiState.value.mode) {
            ScreenMode.HOME -> startReadingSession()
            ScreenMode.READING -> startMessageAt(currentIndex + 1)
            ScreenMode.SCAM_WARNING -> startMessageAt(currentIndex + 1)
        }
    }

    fun onBottomSwitchPressed() {
        when (_uiState.value.mode) {
            ScreenMode.HOME -> clearAllAndFinish()
            ScreenMode.READING -> startMessageAt(currentIndex)
            ScreenMode.SCAM_WARNING -> startMessageAt(currentIndex + 1)
        }
    }

    fun onScamOverlayTapped() {
        if (_uiState.value.mode == ScreenMode.SCAM_WARNING) {
            startMessageAt(currentIndex + 1)
        }
    }

    fun onBackPressed(): Boolean {
        if (_uiState.value.mode != ScreenMode.HOME) {
            returnToHome()
        }
        return true
    }

    private fun startReadingSession() {
        cancelActiveJob()
        PostNotificationListener.scanUnreadSmsInbox(appContext)

        sessionQueue = MessageQueueStore.snapshot()
        currentIndex = 0

        if (sessionQueue.isEmpty()) {
            activeJob = scope.launch {
                TvConnectionManager.showOnTv(
                    TvDisplayPayload(
                        mode = TvProtocol.MODE_STATUS,
                        sender = "TURNER'S POST",
                        appLabel = "INBOX",
                        chunkText = "YOUR POST IS ALL CLEAR",
                        statusBadge = "UP TO DATE",
                        footerHint = ""
                    )
                )
                EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.NO_MESSAGES)
                delay(1500L)
                TvConnectionManager.hideTv()
            }
            return
        }

        sessionQueue.forEach { EmmaVoiceEngine.preBakeMessage(it) }
        startMessageAt(0)
    }

    private fun startMessageAt(index: Int) {
        cancelActiveJob()
        if (sessionQueue.isEmpty() || index < 0) {
            returnToHome()
            return
        }
        if (index >= sessionQueue.size) {
            finishSessionGracefully()
            return
        }

        currentIndex = index
        val msg = sessionQueue[index]
        activeJob = scope.launch {
            if (msg.scam.isScam) {
                handleScamMessage(msg, index)
            } else {
                handleNormalMessage(msg, index)
            }
        }
    }

    private fun clearAllAndFinish() {
        cancelActiveJob()
        sessionQueue = emptyList()
        currentIndex = 0
        MessageQueueStore.clearAll()
        PostNotificationListener.activeInstance?.clearTrackedNotifications()
        TvConnectionManager.hideTv()
        _uiState.value = CockpitUiState(mode = ScreenMode.HOME)

        activeJob = scope.launch {
            EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.CLEARED)
        }
    }

    private suspend fun handleScamMessage(msg: IncomingMessage, index: Int) {
        _uiState.value = CockpitUiState(
            mode = ScreenMode.SCAM_WARNING,
            scamSubLabel = msg.scam.shortTvReason
        )

        TvConnectionManager.showOnTv(
            TvDisplayPayload(
                mode = TvProtocol.MODE_SCAM,
                sender = msg.sender.uppercase(),
                appLabel = msg.appLabel.uppercase(),
                chunkText = msg.scam.shortTvReason,
                statusBadge = "SCAM WARNING",
                footerHint = "DO NOT REPLY — TAP SCREEN FOR NEXT",
                scamReason = msg.scam.spokenReason
            )
        )

        EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.SCAM_ALERT)
        EmmaVoiceEngine.speakMessageChunk("${msg.id}_intro", "Message from ${msg.sender} on ${msg.appLabel}.")
        EmmaVoiceEngine.speakMessageChunk("${msg.id}_scam", msg.scam.spokenReason)

        delay(6000L)
        if (currentCoroutineContext().isActive) {
            startMessageAt(index + 1)
        }
    }

    private suspend fun handleNormalMessage(msg: IncomingMessage, index: Int) {
        _uiState.value = CockpitUiState(mode = ScreenMode.READING)

        sessionQueue.getOrNull(index + 1)?.let { EmmaVoiceEngine.preBakeMessage(it) }

        TvConnectionManager.showOnTv(
            TvDisplayPayload(
                mode = TvProtocol.MODE_READING,
                sender = msg.sender.uppercase(),
                appLabel = msg.appLabel.uppercase(),
                chunkText = "MESSAGE FROM ${msg.sender.uppercase()}",
                statusBadge = "READING OUT LOUD",
                footerHint = "MESSAGE ${index + 1} OF ${sessionQueue.size}"
            )
        )
        EmmaVoiceEngine.speakMessageChunk("${msg.id}_intro", "Message from ${msg.sender} on ${msg.appLabel}.")

        val total = msg.chunks.size.coerceAtLeast(1)
        msg.chunks.forEachIndexed { idx, chunk ->
            if (!currentCoroutineContext().isActive) return
            TvConnectionManager.showOnTv(
                TvDisplayPayload(
                    mode = TvProtocol.MODE_READING,
                    sender = msg.sender.uppercase(),
                    appLabel = msg.appLabel.uppercase(),
                    chunkText = chunk.uppercase(),
                    statusBadge = "READING OUT LOUD",
                    footerHint = "GREEN = NEXT  |  BLUE = AGAIN",
                    chunkIndex = idx,
                    totalChunks = total
                )
            )
            EmmaVoiceEngine.speakMessageChunk("${msg.id}_c$idx", chunk)
        }

        if (msg.canReply() && currentCoroutineContext().isActive) {
            TvConnectionManager.showOnTv(
                TvDisplayPayload(
                    mode = TvProtocol.MODE_READING,
                    sender = msg.sender.uppercase(),
                    appLabel = msg.appLabel.uppercase(),
                    chunkText = "DO YOU WANT TO REPLY?",
                    statusBadge = "LISTENING",
                    footerHint = "SAY YES OR NO"
                )
            )
            EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.ASK_REPLY)

            val wantsReply = VoiceReplyRecognizer.listenYesNo(allowDoneWord = false) ?: return
            if (wantsReply && currentCoroutineContext().isActive) {
                runVoiceComposeLoop(msg)
            }
        }

        if (currentCoroutineContext().isActive) {
            startMessageAt(index + 1)
        }
    }

    private suspend fun runVoiceComposeLoop(msg: IncomingMessage) {
        val fullReply = StringBuilder()
        var rounds = 0

        EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.LISTENING)

        while (currentCoroutineContext().isActive && rounds < MAX_COMPOSE_ROUNDS) {
            rounds++
            TvConnectionManager.showOnTv(
                TvDisplayPayload(
                    mode = TvProtocol.MODE_COMPOSING,
                    sender = "REPLY TO ${msg.sender.uppercase()}",
                    appLabel = msg.appLabel.uppercase(),
                    chunkText = TeleprompterChunker.liveComposeWindow(fullReply.toString()).uppercase(),
                    statusBadge = "SPEAK YOUR REPLY",
                    footerHint = "PAUSE 5 SECONDS WHEN DONE"
                )
            )

            val segment = VoiceReplyRecognizer.listenDictationChunk(
                silenceTimeoutMs = 5000L,
                onPartialText = { livePartial ->
                    val preview = (fullReply.toString() + " " + livePartial).trim()
                    TvConnectionManager.showOnTv(
                        TvDisplayPayload(
                            mode = TvProtocol.MODE_COMPOSING,
                            sender = "REPLY TO ${msg.sender.uppercase()}",
                            appLabel = msg.appLabel.uppercase(),
                            chunkText = TeleprompterChunker.liveComposeWindow(preview).uppercase(),
                            statusBadge = "COMPOSING REPLY",
                            footerHint = "PAUSE 5 SECONDS WHEN DONE"
                        )
                    )
                }
            ) ?: return

            if (segment.isNotBlank()) {
                if (fullReply.isNotEmpty()) fullReply.append(" ")
                fullReply.append(segment.trim())
            }

            TvConnectionManager.showOnTv(
                TvDisplayPayload(
                    mode = TvProtocol.MODE_COMPOSING,
                    sender = "REPLY TO ${msg.sender.uppercase()}",
                    appLabel = msg.appLabel.uppercase(),
                    chunkText = "ARE YOU DONE?",
                    statusBadge = "CONFIRM REPLY",
                    footerHint = "SAY YES TO SEND — NO TO KEEP TALKING"
                )
            )
            EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.ASK_DONE)

            val done = VoiceReplyRecognizer.listenYesNo(allowDoneWord = true) ?: return
            if (done) {
                val sentOk = withContext(Dispatchers.IO) {
                    ReplySender.sendReply(appContext, msg, fullReply.toString())
                }
                if (sentOk) {
                    TvConnectionManager.showOnTv(
                        TvDisplayPayload(
                            mode = TvProtocol.MODE_STATUS,
                            sender = "REPLY TO ${msg.sender.uppercase()}",
                            appLabel = msg.appLabel.uppercase(),
                            chunkText = "MESSAGE SENT",
                            statusBadge = "DELIVERED",
                            footerHint = ""
                        )
                    )
                    EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.SENT)
                } else {
                    EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.REPLY_FAILED)
                }
                break
            } else {
                EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.CONTINUE)
            }
        }
    }

    private fun finishSessionGracefully() {
        cancelActiveJob()
        _uiState.value = CockpitUiState(mode = ScreenMode.HOME)
        activeJob = scope.launch {
            TvConnectionManager.showOnTv(
                TvDisplayPayload(
                    mode = TvProtocol.MODE_STATUS,
                    sender = "TURNER'S POST",
                    appLabel = "ALL READ",
                    chunkText = "END OF YOUR POST",
                    statusBadge = "TAP RED WHEN DONE",
                    footerHint = ""
                )
            )
            EmmaVoiceEngine.speakPrompt(EmmaVoiceEngine.PromptKey.END_OF_POST)
            delay(2000L)
            TvConnectionManager.hideTv()
        }
    }

    private fun returnToHome() {
        cancelActiveJob()
        TvConnectionManager.hideTv()
        _uiState.value = CockpitUiState(mode = ScreenMode.HOME)
    }

    private fun cancelActiveJob() {
        EmmaVoiceEngine.stopSpeakingNow()
        VoiceReplyRecognizer.cancelListening()
        activeJob?.cancel()
        activeJob = null
    }
}
