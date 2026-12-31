package com.localai.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * On-device Speech-to-Text and Text-to-Speech controller for LocalAI's talking agent.
 * Uses Android's built-in SpeechRecognizer (preferring offline recognition) and TextToSpeech.
 */
class LocalVoiceController(
    private val context: Context,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onPartialText: (String) -> Unit,
    private val onFinalSpeech: (String) -> Unit,
    private val onVoiceError: (String) -> Unit,
    private val onAllSpeechDone: () -> Unit
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private val pendingUtterances = AtomicInteger(0)
    private var speechRate: Float = 1.05f

    @Volatile
    var isListening: Boolean = false
        private set

    init {
        tts = TextToSpeech(context.applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            tts?.setSpeechRate(speechRate)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (pendingUtterances.decrementAndGet() <= 0) {
                        pendingUtterances.set(0)
                        onAllSpeechDone()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (pendingUtterances.decrementAndGet() <= 0) {
                        pendingUtterances.set(0)
                    }
                }
            })
            ttsReady = true
        }
    }

    fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.6f, 1.8f)
        if (ttsReady) {
            tts?.setSpeechRate(speechRate)
        }
    }

    fun speakQueued(sentence: String) {
        val clean = sentence.trim()
        if (!ttsReady || clean.isBlank()) return
        val id = "localai-${System.nanoTime()}"
        pendingUtterances.incrementAndGet()
        tts?.speak(clean, TextToSpeech.QUEUE_ADD, null, id)
    }

    fun stopSpeaking() {
        pendingUtterances.set(0)
        runCatching { tts?.stop() }
    }

    fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onVoiceError("On-device speech recognition service is unavailable on this device.")
            return
        }
        stopSpeaking()
        stopListeningInternal()

        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                onListeningChanged(true)
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
                onListeningChanged(false)
            }

            override fun onError(error: Int) {
                isListening = false
                onListeningChanged(false)
                val msg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Grant microphone permission first"
                    SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that — tap mic to speak again"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
                    else -> "Voice recognition error ($error)"
                }
                onVoiceError(msg)
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                onListeningChanged(false)
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotBlank()) {
                    onFinalSpeech(text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    onPartialText(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognizer.startListening(intent)
    }

    fun stopListening() {
        stopListeningInternal()
        isListening = false
        onListeningChanged(false)
    }

    private fun stopListeningInternal() {
        runCatching { speechRecognizer?.stopListening() }
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    fun release() {
        stopListeningInternal()
        stopSpeaking()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }
}
