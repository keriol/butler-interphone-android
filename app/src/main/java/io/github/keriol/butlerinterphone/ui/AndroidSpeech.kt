package io.github.keriol.butlerinterphone.ui

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface SpeechInput {
    suspend fun listen(): String
}

internal fun interface SpeechOutput {
    suspend fun speak(text: String)
}

// Called from composition's main dispatcher. Each turn owns its callbacks.
internal class AndroidSpeech(private val context: Context) : SpeechInput, SpeechOutput {
    override suspend fun listen(): String {
        check(Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            "On-device recognition unavailable. Use Text or install local speech support."
        }
        val result = CompletableDeferred<String>()
        val mic = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            mic.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    result.complete(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty())
                }
                override fun onError(error: Int) {
                    result.completeExceptionally(IllegalStateException(
                        "Listening stopped (code $error). Check microphone and offline language."
                    ))
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            mic.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
            return withTimeoutOrNull(30000L) { result.await() }
                ?.takeIf { it.isNotBlank() } ?: error("No speech detected. Try again.")
        } finally {
            mic.destroy()
        }
    }

    override suspend fun speak(text: String) {
        check(text.isNotBlank() && text.length <= TextToSpeech.getMaxSpeechInputLength()) {
            "Reply unavailable for speech. Read it in Text."
        }
        val ready = CompletableDeferred<Int>()
        val done = CompletableDeferred<Boolean>()
        val audio = context.getSystemService(AudioManager::class.java) ?: error("No audio service.")
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs).setOnAudioFocusChangeListener {
                if (it < 0) done.complete(false)
            }.build()
        val engine = TextToSpeech(context) { ready.complete(it) }
        try {
            check(withTimeoutOrNull(10000L) { ready.await() } == TextToSpeech.SUCCESS) {
                "Speech output unavailable."
            }
            val locale = Locale.getDefault()
            val voice = engine.voices.orEmpty().filter {
                !it.isNetworkConnectionRequired && it.locale.language == locale.language &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }.maxByOrNull { if (it.locale == locale) 1 else 0 }.let { it ?: error("Install an offline voice for $locale.") }
            check(engine.setVoice(voice) == TextToSpeech.SUCCESS) { "Voice unavailable." }
            engine.setAudioAttributes(attrs)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { done.complete(true) }
                @Deprecated("Required by Android")
                override fun onError(id: String?) { done.complete(false) }
                override fun onStop(id: String?, interrupted: Boolean) { done.complete(false) }
            })
            check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                "Audio is busy."
            }
            check(engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply") == TextToSpeech.SUCCESS &&
                withTimeoutOrNull(120000L) { done.await() } == true) { "Playback stopped." }
        } finally {
            engine.stop()
            engine.shutdown()
            audio.abandonAudioFocusRequest(focus)
        }
    }
}
