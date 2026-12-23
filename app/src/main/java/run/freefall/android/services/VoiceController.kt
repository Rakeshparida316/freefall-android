package run.freefall.android.services

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Voice I/O controller:
 * - Standalone mode: Android SpeechRecognizer (with live partial text) + TextToSpeech
 * - Brain WS mode: raw PCM16 24 kHz mono AudioRecord stream + AudioTrack playback
 */
class VoiceController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onTranscriptFinal: (String) -> Unit,
    private val onAudioChunk24k: (ByteArray) -> Unit,
    private val onAudioStreamEnded: () -> Unit
) {
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recordJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.getDefault()
            }
        }
    }

    fun startSpeechRecognition() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _partialText.value = "Speech recognition unavailable on this device."
            return
        }
        stopListening()
        _partialText.value = "Listening..."
        _listening.value = true

        val rec = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                _listening.value = false
            }

            override fun onError(error: Int) {
                _listening.value = false
                _partialText.value = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "No speech heard."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                    else -> "Voice error ($error)."
                }
            }

            override fun onResults(results: Bundle?) {
                _listening.value = false
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                _partialText.value = text
                if (text.isNotBlank()) onTranscriptFinal(text)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isNotBlank()) _partialText.value = text
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        rec.startListening(intent)
    }

    @SuppressLint("MissingPermission")
    fun startPcmStream24k() {
        stopListening()
        val sampleRate = 24_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        }.getOrNull() ?: return

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }

        audioRecord = record
        record.startRecording()
        _listening.value = true
        _partialText.value = "Streaming 24kHz audio to Brain..."

        recordJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(2400) // ~50 ms of PCM16 @ 24 kHz
            try {
                while (isActive && _listening.value) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        onAudioChunk24k(if (read == chunk.size) chunk.copyOf() else chunk.copyOf(read))
                    }
                }
            } finally {
                onAudioStreamEnded()
            }
        }
    }

    fun stopListening() {
        val wasStreaming = recordJob != null
        _listening.value = false
        recognizer?.stopListening()
        recognizer?.destroy()
        recognizer = null

        recordJob?.cancel()
        recordJob = null
        audioRecord?.runCatching {
            stop()
            release()
        }
        audioRecord = null
        if (wasStreaming) _partialText.value = ""
    }

    fun playVoiceOutPcm24k(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val track = audioTrack ?: run {
                val minBuf = AudioTrack.getMinBufferSize(
                    24_000,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4800)
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(24_000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                    .also {
                        it.play()
                        audioTrack = it
                    }
            }
            track.write(pcmBytes, 0, pcmBytes.size)
        }
    }

    fun speak(text: String) {
        if (!ttsReady || text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ff_say")
    }

    fun release() {
        stopListening()
        tts?.stop()
        tts?.shutdown()
        tts = null
        audioTrack?.runCatching {
            stop()
            release()
        }
        audioTrack = null
    }
}
