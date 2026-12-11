package com.example.voice

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class VoiceRecognitionManager(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeUsingOnDevice: Boolean = false
    private val failedOnDeviceLocales = mutableSetOf<String>()
    private val failedOfflineExtraLocales = mutableSetOf<String>()
    private val unsupportedLocales = mutableSetOf<String>()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    fun isRecognitionAvailable(): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(context)
    } catch (_: Throwable) {
        false
    }

    fun isOnDeviceRecognitionSupported(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
    }

    private fun hasNetworkConnection(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun startListening(
        languageLocaleTag: String,
        preferOffline: Boolean,
        onResult: (String) -> Unit,
        onError: (Int, String) -> Unit
    ) {
        mainHandler.post {
            try {
                val effectiveLocale = if (unsupportedLocales.contains(languageLocaleTag)) {
                    "en-US"
                } else {
                    languageLocaleTag
                }

                // Only pick dedicated OnDevice recognizer when network is absent AND this locale hasn't failed on-device
                val networkUp = hasNetworkConnection()
                val useOnDevice = preferOffline &&
                    !networkUp &&
                    isOnDeviceRecognitionSupported() &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !failedOnDeviceLocales.contains(effectiveLocale)

                val useOfflineExtra = preferOffline &&
                    !networkUp &&
                    !failedOfflineExtraLocales.contains(effectiveLocale)

                // Reuse recognizer instance unless mode changed or not created yet (prevents mic ON/OFF flicker & busy errors)
                if (speechRecognizer == null || activeUsingOnDevice != useOnDevice) {
                    destroyRecognizerInternal()
                    speechRecognizer = if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    } else {
                        SpeechRecognizer.createSpeechRecognizer(context)
                    }
                    activeUsingOnDevice = useOnDevice
                } else {
                    try {
                        speechRecognizer?.cancel()
                    } catch (_: Throwable) {
                    }
                }

                val recognizer = speechRecognizer ?: throw IllegalStateException("SpeechRecognizer unavailable")
                var turnSettled = false

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _isListening.value = true
                        _partialText.value = ""
                    }

                    override fun onBeginningOfSpeech() {
                        _isListening.value = true
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        _rmsLevel.value = normalized
                    }

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() {
                        _rmsLevel.value = 0f
                    }

                    override fun onError(error: Int) {
                        if (turnSettled) return
                        turnSettled = true
                        _isListening.value = false
                        _rmsLevel.value = 0f

                        // Record locale/offline fallbacks so the next cycle never loops in failing offline-only mode
                        when (error) {
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                                if (useOnDevice) {
                                    failedOnDeviceLocales.add(effectiveLocale)
                                    destroyRecognizerInternal()
                                } else if (useOfflineExtra) {
                                    failedOfflineExtraLocales.add(effectiveLocale)
                                } else if (effectiveLocale != "en-US") {
                                    unsupportedLocales.add(effectiveLocale)
                                }
                            }
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                                // Only mark offline extra unavailable if network actually failed; keep recognizer intact
                                if (useOnDevice) {
                                    failedOnDeviceLocales.add(effectiveLocale)
                                    destroyRecognizerInternal()
                                }
                            }
                            SpeechRecognizer.ERROR_CLIENT,
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                if (useOnDevice) failedOnDeviceLocales.add(effectiveLocale)
                                destroyRecognizerInternal()
                            }
                        }

                        onError(error, mapErrorMessage(error))
                    }

                    override fun onResults(results: Bundle?) {
                        if (turnSettled) return
                        turnSettled = true
                        _isListening.value = false
                        _rmsLevel.value = 0f
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull().orEmpty().trim()
                        _partialText.value = best
                        if (best.isNotEmpty()) {
                            onResult(best)
                        } else {
                            onError(SpeechRecognizer.ERROR_NO_MATCH, "Listening...")
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                            .trim()
                        if (partial.isNotBlank()) {
                            _partialText.value = partial
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, effectiveLocale)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, effectiveLocale)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    if (useOfflineExtra) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2400L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1900L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
                }
                recognizer.startListening(intent)
            } catch (t: Throwable) {
                destroyRecognizerInternal()
                _isListening.value = false
                onError(-1, t.message ?: "Speech recognizer failed to start.")
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            try {
                speechRecognizer?.cancel()
            } catch (_: Throwable) {
            } finally {
                _isListening.value = false
                _rmsLevel.value = 0f
                _partialText.value = ""
            }
        }
    }

    fun destroy() {
        mainHandler.post { destroyRecognizerInternal() }
    }

    private fun destroyRecognizerInternal() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        speechRecognizer = null
        activeUsingOnDevice = false
        _isListening.value = false
        _rmsLevel.value = 0f
    }

    private fun mapErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Microphone busy or audio input error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs offline voice pack or internet."
        SpeechRecognizer.ERROR_NO_MATCH -> "Mic ON • Listening for your voice..."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Resetting speech recognizer..."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Mic ON • Ready whenever you speak..."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Switching to fallback speech language..."
        else -> "Speech status ($error)"
    }

    companion object {
        fun matchesWakePhrase(transcript: String, configuredPhrase: String): Boolean {
            val lower = transcript.lowercase().trim()
            val wake = configuredPhrase.lowercase().trim()
            return (wake.isNotEmpty() && lower.contains(wake)) ||
                lower.contains("hey aiko") ||
                lower.contains("hey eco") ||
                lower.contains("hi aiko") ||
                lower.contains("ok aiko") ||
                lower.contains("aiko") ||
                lower.contains("आइको") ||
                lower.contains("ऐको")
        }

        fun stripWakePhrase(transcript: String, configuredPhrase: String): String {
            return transcript
                .replace(configuredPhrase, "", ignoreCase = true)
                .replace("hey aiko", "", ignoreCase = true)
                .replace("hi aiko", "", ignoreCase = true)
                .replace("ok aiko", "", ignoreCase = true)
                .replace("hey eco", "", ignoreCase = true)
                .replace("aiko", "", ignoreCase = true)
                .trim(' ', ',', '.', '!', '?')
        }
    }
}
