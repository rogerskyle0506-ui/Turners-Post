package com.turnerspost.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicLong

object EmmaVoiceEngine {

    private const val TAG = "EmmaVoiceEngine"
    private const val KOKORO_ASSET_DIR = "kokoro-en-v0_19"
    private const val MODEL_MARKER_VERSION = "v1"
    private const val SPEAKER_ID_EMMA = 7          // bf_emma ONLY
    private const val SPEECH_SPEED = 0.96f         // Applied once via generate(speed) with lengthScale=1.0f
    private const val ONNX_THREADS = 3
    private const val MAX_CHUNK_CACHE_BYTES = 24L * 1024L * 1024L

    enum class PromptKey(val fileName: String, val spokenText: String) {
        ASK_REPLY("ask_reply.pcm", "Do you want to reply to this?"),
        ASK_DONE("ask_done.pcm", "Are you done?"),
        CONTINUE("continue.pcm", "Carry on, Brian."),
        LISTENING("listening.pcm", "Go ahead."),
        SENT("sent.pcm", "Message sent."),
        REPLY_FAILED("reply_failed.pcm", "I could not send that reply right now."),
        NO_MESSAGES("no_messages.pcm", "Your post is all clear, Brian."),
        END_OF_POST("end_of_post.pcm", "That is the last of your post, Brian."),
        CLEARED("cleared.pcm", "All cleared."),
        SCAM_ALERT("scam_alert.pcm", "Warning. High likelihood this is a scam.")
    }

    private data class SynthTask(
        val cacheKey: String,
        val text: String,
        val priority: Int,
        val sequence: Long,
        val targetFile: File
    ) : Comparable<SynthTask> {
        override fun compareTo(other: SynthTask): Int {
            val p = priority.compareTo(other.priority)
            return if (p != 0) p else sequence.compareTo(other.sequence)
        }
    }

    private lateinit var appContext: Context
    private lateinit var promptCacheDir: File
    private lateinit var chunkCacheDir: File

    private val synthDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EmmaOnnxWorker").apply { priority = Thread.NORM_PRIORITY }
    }.asCoroutineDispatcher()

    private val audioDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EmmaAudioPlayer").apply { priority = Thread.MAX_PRIORITY }
    }.asCoroutineDispatcher()

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var kokoroTts: OfflineTts? = null
    @Volatile
    private var kokoroSampleRate: Int = 24000
    @Volatile
    private var engineReady = false
    @Volatile
    private var engineFailed = false

    private val initDeferred = CompletableDeferred<Boolean>()
    private val synthQueue = PriorityBlockingQueue<SynthTask>()
    private val pendingJobs = ConcurrentHashMap<String, CompletableDeferred<File?>>()
    private val taskSeq = AtomicLong(0L)

    private val playbackGeneration = AtomicLong(0L)
    private val audioMutex = Mutex()
    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var fallbackTts: TextToSpeech? = null
    @Volatile
    private var fallbackReady = false

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        promptCacheDir = File(appContext.cacheDir, "emma_prompts").apply { mkdirs() }
        chunkCacheDir = File(appContext.cacheDir, "emma_chunks").apply { mkdirs() }

        initFallbackTts()

        engineScope.launch(synthDispatcher) {
            loadKokoroBlocking()
            if (engineReady) {
                enqueueFixedPromptsAtIdlePriority()
            }
            runSynthWorkerLoop()
        }
    }

    fun isKokoroReady(): Boolean = engineReady
    fun hasKokoroFailed(): Boolean = engineFailed

    private fun initFallbackTts() {
        try {
            fallbackTts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    fallbackTts?.language = Locale.UK
                    fallbackTts?.setSpeechRate(0.95f)
                    fallbackReady = true
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Fallback TTS unavailable: ${t.message}")
        }
    }

    private fun loadKokoroBlocking() {
        try {
            val modelDir = ModelAssetExtractor.ensureExtracted(
                context = appContext,
                assetDirName = KOKORO_ASSET_DIR,
                markerVersion = MODEL_MARKER_VERSION
            )
            val modelFile = File(modelDir, "model.onnx")
            val voicesFile = File(modelDir, "voices.bin")
            val tokensFile = File(modelDir, "tokens.txt")
            val espeakDir = File(modelDir, "espeak-ng-data")

            if (!modelFile.exists() || !voicesFile.exists() || !tokensFile.exists()) {
                Log.e(TAG, "Missing Kokoro model files in ${modelDir.absolutePath}")
                engineFailed = true
                initDeferred.complete(false)
                return
            }

            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = modelFile.absolutePath,
                        voices = voicesFile.absolutePath,
                        tokens = tokensFile.absolutePath,
                        dataDir = espeakDir.absolutePath,
                        lengthScale = 1.0f
                    ),
                    numThreads = ONNX_THREADS,
                    debug = false,
                    provider = "cpu"
                )
            )

            val tts = OfflineTts(assetManager = null, config = config)
            kokoroSampleRate = tts.sampleRate().takeIf { it > 0 } ?: 24000
            kokoroTts = tts
            engineReady = true
            initDeferred.complete(true)
            Log.i(TAG, "Emma (Kokoro bf_emma, sid=$SPEAKER_ID_EMMA) ready at ${kokoroSampleRate}Hz")
        } catch (t: Throwable) {
            Log.e(TAG, "Kokoro init failed — falling back silently to UK TTS", t)
            engineFailed = true
            initDeferred.complete(false)
        }
    }

    private fun enqueueFixedPromptsAtIdlePriority() {
        for (prompt in PromptKey.values()) {
            val outFile = File(promptCacheDir, prompt.fileName)
            if (!outFile.exists() || outFile.length() == 0L) {
                enqueueTask("prompt_${prompt.name}", prompt.spokenText, priority = 20, targetFile = outFile)
            }
        }
    }

    fun preBakeMessage(msg: IncomingMessage) {
        val introKey = "${msg.id}_intro"
        val introText = "Message from ${msg.sender} on ${msg.appLabel}."
        enqueueTask(introKey, introText, priority = 7, File(chunkCacheDir, "$introKey.pcm"))

        if (msg.scam.isScam) {
            val scamKey = "${msg.id}_scam"
            enqueueTask(scamKey, msg.scam.spokenReason, priority = 6, File(chunkCacheDir, "$scamKey.pcm"))
            return
        }

        msg.chunks.forEachIndexed { index, chunkText ->
            val key = "${msg.id}_c$index"
            val prio = (8 + index).coerceAtMost(18)
            enqueueTask(key, chunkText, priority = prio, File(chunkCacheDir, "$key.pcm"))
        }
    }

    private fun enqueueTask(
        cacheKey: String,
        text: String,
        priority: Int,
        targetFile: File
    ): CompletableDeferred<File?> {
        if (targetFile.exists() && targetFile.length() > 0L) {
            return CompletableDeferred(targetFile)
        }
        val deferred = pendingJobs.computeIfAbsent(cacheKey) { CompletableDeferred() }
        if (!deferred.isCompleted) {
            synthQueue.offer(
                SynthTask(
                    cacheKey = cacheKey,
                    text = text,
                    priority = priority,
                    sequence = taskSeq.incrementAndGet(),
                    targetFile = targetFile
                )
            )
        }
        return deferred
    }

    private suspend fun runSynthWorkerLoop() {
        while (currentCoroutineContext().isActive) {
            val task = try {
                synthQueue.take()
            } catch (_: InterruptedException) {
                break
            }

            val deferred = pendingJobs[task.cacheKey]
            if (task.targetFile.exists() && task.targetFile.length() > 0L) {
                deferred?.complete(task.targetFile)
                pendingJobs.remove(task.cacheKey)
                continue
            }

            if (!engineReady) {
                deferred?.complete(null)
                pendingJobs.remove(task.cacheKey)
                continue
            }

            val ok = synthesizeToPcmFile(task.text, task.targetFile)
            if (task.targetFile.parentFile == chunkCacheDir) {
                enforceChunkCacheLimit()
            }
            deferred?.complete(if (ok) task.targetFile else null)
            pendingJobs.remove(task.cacheKey)
        }
    }

    private fun synthesizeToPcmFile(text: String, targetFile: File): Boolean {
        val tts = kokoroTts ?: return false
        val clean = text.trim()
        if (clean.isEmpty()) return false
        return try {
            val audio = tts.generate(text = clean, sid = SPEAKER_ID_EMMA, speed = SPEECH_SPEED)
            val samples = audio.samples
            if (samples.isEmpty()) return false

            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
            writePcm16(samples, tmpFile)
            if (targetFile.exists()) targetFile.delete()
            tmpFile.renameTo(targetFile)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Synthesis error for chunk: ${t.message}")
            false
        }
    }

    private fun writePcm16(samples: FloatArray, outFile: File) {
        val byteBuf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        BufferedOutputStream(FileOutputStream(outFile), 16384).use { fos ->
            for (s in samples) {
                if (byteBuf.remaining() < 2) {
                    fos.write(byteBuf.array(), 0, byteBuf.position())
                    byteBuf.clear()
                }
                val clamped = s.coerceIn(-1.0f, 1.0f)
                val pcm16 = (clamped * 32767.0f).toInt().toShort()
                byteBuf.putShort(pcm16)
            }
            if (byteBuf.position() > 0) {
                fos.write(byteBuf.array(), 0, byteBuf.position())
            }
        }
    }

    suspend fun speakPrompt(prompt: PromptKey) {
        val file = File(promptCacheDir, prompt.fileName)
        speakTextImmediate("prompt_${prompt.name}", prompt.spokenText, file)
    }

    suspend fun speakMessageChunk(cacheKey: String, text: String) {
        val file = File(chunkCacheDir, "$cacheKey.pcm")
        speakTextImmediate(cacheKey, text, file)
    }

    private suspend fun speakTextImmediate(cacheKey: String, text: String, file: File) {
        val myGen = playbackGeneration.get()

        if (file.exists() && file.length() > 0L) {
            playPcmFile(file, myGen)
            return
        }

        val ready = withTimeoutOrNull(8000L) { initDeferred.await() } ?: false
        if (playbackGeneration.get() != myGen) return
        if (!ready) {
            speakWithAndroidFallback(text, myGen)
            return
        }

        val deferred = enqueueTask(cacheKey, text, priority = 0, targetFile = file)
        val produced = withTimeoutOrNull(8000L) { deferred.await() }
        if (playbackGeneration.get() != myGen) return

        if (produced != null && produced.exists() && produced.length() > 0L) {
            playPcmFile(produced, myGen)
        } else {
            speakWithAndroidFallback(text, myGen)
        }
    }

    private suspend fun playPcmFile(file: File, myGen: Long) = withContext(audioDispatcher) {
        audioMutex.withLock {
            if (playbackGeneration.get() != myGen) return@withLock
            val focusReq = requestSpeechFocus()
            val track = ensureAudioTrack(kokoroSampleRate) ?: run {
                abandonSpeechFocus(focusReq)
                return@withLock
            }
            val buffer = ByteArray(2048)
            try {
                track.flush()
                track.play()
                BufferedInputStream(FileInputStream(file), 8192).use { input ->
                    while (playbackGeneration.get() == myGen && currentCoroutineContext().isActive) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING)
                    }
                }
                if (playbackGeneration.get() == myGen) {
                    val silenceBytes = ByteArray((kokoroSampleRate * 2 * 180) / 1000)
                    track.write(silenceBytes, 0, silenceBytes.size, AudioTrack.WRITE_BLOCKING)
                }
                track.pause()
                track.flush()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioTrack interrupted: ${t.message}")
                runCatching { track.pause(); track.flush() }
            } finally {
                abandonSpeechFocus(focusReq)
            }
        }
    }

    private fun requestSpeechFocus(): AudioFocusRequest? {
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            am.requestAudioFocus(req)
            req
        } catch (_: Throwable) {
            null
        }
    }

    private fun abandonSpeechFocus(req: AudioFocusRequest?) {
        if (req == null) return
        runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.abandonAudioFocusRequest(req)
        }
    }

    private fun ensureAudioTrack(sampleRate: Int): AudioTrack? {
        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return existing
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track
        return track
    }

    private suspend fun speakWithAndroidFallback(text: String, myGen: Long) {
        val tts = fallbackTts
        if (!fallbackReady || tts == null || playbackGeneration.get() != myGen) return
        val done = CompletableDeferred<Unit>()
        val uttId = "fb_${System.nanoTime()}"
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == uttId) done.complete(Unit) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { if (utteranceId == uttId) done.complete(Unit) }
        })
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId)
        withTimeoutOrNull(15000L) { done.await() }
    }

    fun stopSpeakingNow() {
        playbackGeneration.incrementAndGet()
        runCatching {
            audioTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    it.pause()
                    it.flush()
                }
            }
        }
        runCatching { fallbackTts?.stop() }
    }

    fun evictMessageCache(msgId: String) {
        synthQueue.removeIf { it.cacheKey.startsWith("${msgId}_") }
        chunkCacheDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("${msgId}_")) {
                f.delete()
            }
        }
    }

    fun clearChunkCache() {
        // Purge queued message synthesis jobs immediately so CPU never wastes cycles on cleared messages
        synthQueue.removeIf { it.targetFile.parentFile == chunkCacheDir }
        pendingJobs.keys.toList().forEach { key ->
            if (!key.startsWith("prompt_")) {
                pendingJobs.remove(key)?.complete(null)
            }
        }
        chunkCacheDir.listFiles()?.forEach { it.delete() }
    }

    private fun enforceChunkCacheLimit() {
        val files = chunkCacheDir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_CHUNK_CACHE_BYTES) break
            total -= f.length()
            f.delete()
        }
    }
}
