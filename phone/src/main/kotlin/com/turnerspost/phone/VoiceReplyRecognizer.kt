package com.turnerspost.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

object VoiceReplyRecognizer {

    private const val TAG = "VoiceReplyRecognizer"
    private const val ASR_ASSET_DIR = "asr-en-20m"
    private const val MODEL_MARKER_VERSION = "v1"
    private const val SAMPLE_RATE = 16000
    private const val MIN_VOICE_RMS = 0.018f
    private const val MAX_ADAPTIVE_THRESHOLD = 0.085f

    private lateinit var appContext: Context
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initDeferred = CompletableDeferred<Boolean>()

    @Volatile
    private var recognizer: OnlineRecognizer? = null
    private val cancelRequested = AtomicBoolean(false)

    private val baseYesWords = setOf("yes", "yeah", "yep", "aye", "sure", "okay", "ok", "go", "reply", "send", "correct", "right")
    private val doneYesWords = baseYesWords + setOf("done", "finished", "complete", "that")
    private val noWords = setOf("no", "nope", "nah", "skip", "next", "cancel", "more", "wait", "continue", "keep", "not")

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        initScope.launch {
            loadAsrBlocking()
        }
    }

    fun isReady(): Boolean = recognizer != null

    private fun loadAsrBlocking() {
        try {
            val dir = ModelAssetExtractor.ensureExtracted(
                context = appContext,
                assetDirName = ASR_ASSET_DIR,
                markerVersion = MODEL_MARKER_VERSION
            )
            val encoder = File(dir, "encoder.onnx")
            val decoder = File(dir, "decoder.onnx")
            val joiner = File(dir, "joiner.onnx")
            val tokens = File(dir, "tokens.txt")

            if (!encoder.exists() || !decoder.exists() || !joiner.exists() || !tokens.exists()) {
                Log.e(TAG, "Missing ASR model files in ${dir.absolutePath}")
                initDeferred.complete(false)
                return
            }

            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                ),
                enableEndpoint = false,
                decodingMethod = "greedy_search"
            )

            recognizer = OnlineRecognizer(assetManager = null, config = config)
            initDeferred.complete(true)
            Log.i(TAG, "Offline Streaming ASR ready")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load offline ASR", t)
            initDeferred.complete(false)
        }
    }

    fun cancelListening() {
        cancelRequested.set(true)
    }

    suspend fun listenYesNo(allowDoneWord: Boolean = false, timeoutMs: Long = 6500L): Boolean? {
        delay(250L)
        val activeYes = if (allowDoneWord) doneYesWords else baseYesWords
        val spoken = listenSegment(
            silenceTimeoutMs = 1500L,
            maxDurationMs = timeoutMs,
            quickStopWords = activeYes + noWords,
            onPartialText = {}
        ) ?: return null

        val words = spoken.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (words.any { it in noWords }) return false
        if (words.any { it in activeYes }) return true
        return false
    }

    suspend fun listenDictationChunk(
        silenceTimeoutMs: Long = 5000L,
        maxDurationMs: Long = 60_000L,
        onPartialText: (String) -> Unit
    ): String? {
        delay(250L)
        return listenSegment(
            silenceTimeoutMs = silenceTimeoutMs,
            maxDurationMs = maxDurationMs,
            quickStopWords = null,
            onPartialText = onPartialText
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun listenSegment(
        silenceTimeoutMs: Long,
        maxDurationMs: Long,
        quickStopWords: Set<String>?,
        onPartialText: (String) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        cancelRequested.set(false)

        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO permission not granted yet — skipping voice capture cleanly")
            return@withContext ""
        }

        val ready = withTimeoutOrNull(4000L) { initDeferred.await() } ?: false
        val rec = recognizer
        if (!ready || rec == null) return@withContext ""

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        var recorder: AudioRecord? = null
        val stream = rec.createStream()
        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                return@withContext ""
            }

            recorder.startRecording()
            val chunkShorts = ShortArray(1600)
            val chunkFloats = FloatArray(1600)

            val startTime = System.currentTimeMillis()
            var lastVoiceTime = startTime
            var heardAnySpeech = false
            var lastText = ""

            var noiseFloorSum = 0f
            var calibFrames = 0
            var dynamicRmsThreshold = MIN_VOICE_RMS

            while (!cancelRequested.get() && currentCoroutineContext().isActive) {
                val read = recorder.read(chunkShorts, 0, chunkShorts.size)
                if (read <= 0) continue

                var sumSq = 0.0
                for (i in 0 until read) {
                    val f = chunkShorts[i] / 32768.0f
                    chunkFloats[i] = f
                    sumSq += f * f
                }
                val rms = sqrt(sumSq / read).toFloat()

                if (calibFrames < 3) {
                    noiseFloorSum += rms
                    calibFrames++
                    if (calibFrames == 3) {
                        val avgFloor = noiseFloorSum / 3f
                        dynamicRmsThreshold = (avgFloor * 2.2f).coerceIn(MIN_VOICE_RMS, MAX_ADAPTIVE_THRESHOLD)
                    }
                }

                val slice = if (read == chunkFloats.size) chunkFloats else chunkFloats.copyOf(read)
                stream.acceptWaveform(samples = slice, sampleRate = SAMPLE_RATE)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }

                val currentText = rec.getResult(stream).text.trim()
                val now = System.currentTimeMillis()
                val textGrew = currentText.isNotEmpty() && currentText != lastText

                if (textGrew || rms > dynamicRmsThreshold) {
                    lastVoiceTime = now
                    if (textGrew) heardAnySpeech = true
                }

                if (textGrew) {
                    lastText = currentText
                    onPartialText(currentText)

                    if (quickStopWords != null) {
                        val tokens = currentText.lowercase().split(Regex("[^a-z]+"))
                        if (tokens.any { it in quickStopWords }) {
                            break
                        }
                    }
                }

                val silentFor = now - lastVoiceTime
                if (heardAnySpeech && silentFor >= silenceTimeoutMs) break
                if (!heardAnySpeech && (now - startTime) >= maxDurationMs.coerceAtMost(9000L)) break
                if ((now - startTime) >= maxDurationMs) break
            }

            if (cancelRequested.get()) return@withContext null
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            rec.getResult(stream).text.trim()
        } catch (t: Throwable) {
            Log.e(TAG, "ASR recording error: ${t.message}")
            ""
        } finally {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            runCatching { stream.release() }
        }
    }
}
