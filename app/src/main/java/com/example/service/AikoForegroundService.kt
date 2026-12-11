package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.AikoApplication
import com.example.MainActivity
import com.example.R
import com.example.data.db.ChatMessageEntity
import com.example.domain.LanguageCatalog
import com.example.voice.VoiceRecognitionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class AikoForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var listenLoopJob: Job? = null
    private var rmsCollectJob: Job? = null
    private var partialCollectJob: Job? = null
    private var speakingCollectJob: Job? = null

    private var isPausedInternal: Boolean = false
    private var isStopping: Boolean = false
    private var isMicLatchedInternal: Boolean = false
    private var isAlwaysActiveInternal: Boolean = false
    private var activeFollowUpUntilMs: Long = 0L
    private var consecutiveFatalAudioErrors: Int = 0

    private val appContainer by lazy { (application as AikoApplication).container }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        appContainer.ttsEngine.initialize()

        rmsCollectJob = serviceScope.launch {
            appContainer.voiceManager.rmsLevel.collect { rms ->
                AikoServiceState.update { it.copy(micLevel = rms) }
            }
        }
        partialCollectJob = serviceScope.launch {
            appContainer.voiceManager.partialText.collect { partial ->
                AikoServiceState.update { it.copy(livePartialTranscript = partial) }
            }
        }
        speakingCollectJob = serviceScope.launch {
            appContainer.ttsEngine.isSpeaking.collect { speaking ->
                AikoServiceState.update { state ->
                    val nextPhase = when {
                        !state.serviceRunning && !state.isMicLatchedOn -> OrbPhase.OFF
                        state.isPaused -> OrbPhase.PAUSED
                        speaking -> OrbPhase.SPEAKING
                        state.isMicLatchedOn || state.isListening -> OrbPhase.ACTIVE_LISTENING
                        else -> OrbPhase.IDLE_LISTENING
                    }
                    state.copy(isSpeaking = speaking, orbPhase = nextPhase)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                stopAiService()
                return START_NOT_STICKY
            }
            ACTION_MIC_OFF -> {
                turnMicLatchedOff()
                return if (isAlwaysActiveInternal) START_STICKY else START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseListening()
                return START_STICKY
            }
            ACTION_RESUME -> {
                resumeListening()
                return START_STICKY
            }
            ACTION_MIC_ON, ACTION_LISTEN_NOW -> {
                if (!hasMicPermission()) {
                    AikoServiceState.update {
                        it.copy(
                            isMicLatchedOn = false,
                            statusDetail = "Microphone permission required before AIKO AI can listen."
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureForegroundStarted()
                isStopping = false
                isPausedInternal = false
                isMicLatchedInternal = true
                consecutiveFatalAudioErrors = 0
                appContainer.ttsEngine.stopSpeaking()
                AikoServiceState.update {
                    it.copy(
                        serviceRunning = true,
                        isMicLatchedOn = true,
                        isPaused = false,
                        orbPhase = OrbPhase.ACTIVE_LISTENING,
                        statusDetail = "Mic ON • Speak directly until you turn Mic OFF"
                    )
                }
                updateNotification(isPaused = false)
                scheduleContinuousListenLoop()
                return START_STICKY
            }
            else -> { // ACTION_START (Always-Active AI ON)
                if (!hasMicPermission()) {
                    AikoServiceState.update {
                        it.copy(
                            serviceRunning = false,
                            isMicLatchedOn = false,
                            orbPhase = OrbPhase.OFF,
                            statusDetail = "Grant Microphone permission to enable Always-Active AI."
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureForegroundStarted()
                startAlwaysActive()
                return START_STICKY
            }
        }
    }

    private fun ensureForegroundStarted() {
        val notification = buildNotification(isPaused = isPausedInternal)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            AikoServiceState.update {
                it.copy(
                    serviceRunning = false,
                    isMicLatchedOn = false,
                    orbPhase = OrbPhase.OFF,
                    statusDetail = "Background mic blocked by OS (${t.javaClass.simpleName}). Re-open app and tap Mic ON."
                )
            }
            stopSelf()
        }
    }

    private fun startAlwaysActive() {
        isStopping = false
        isPausedInternal = false
        isAlwaysActiveInternal = true
        isMicLatchedInternal = true
        consecutiveFatalAudioErrors = 0
        acquireWakeLockIfAllowed()
        AikoServiceState.update {
            it.copy(
                serviceRunning = true,
                isMicLatchedOn = true,
                isPaused = false,
                orbPhase = OrbPhase.ACTIVE_LISTENING,
                statusDetail = "AI Active & Mic ON • Listening continuously until you press OFF"
            )
        }
        updateNotification(false)
        scheduleContinuousListenLoop()
    }

    private fun turnMicLatchedOff() {
        isMicLatchedInternal = false
        appContainer.voiceManager.stopListening()
        appContainer.ttsEngine.stopSpeaking()
        if (!isAlwaysActiveInternal) {
            stopAiService()
        } else {
            AikoServiceState.update {
                it.copy(
                    isMicLatchedOn = false,
                    isListening = false,
                    orbPhase = OrbPhase.IDLE_LISTENING,
                    statusDetail = "Direct Mic OFF • Wake Word standby"
                )
            }
        }
    }

    private fun pauseListening() {
        isPausedInternal = true
        listenLoopJob?.cancel()
        appContainer.voiceManager.stopListening()
        appContainer.ttsEngine.stopSpeaking()
        releaseWakeLock()
        AikoServiceState.update {
            it.copy(
                serviceRunning = true,
                isPaused = true,
                isListening = false,
                orbPhase = OrbPhase.PAUSED,
                statusDetail = "AI Paused • Tap Resume to listen again"
            )
        }
        updateNotification(true)
    }

    private fun resumeListening() {
        if (!hasMicPermission()) return
        isPausedInternal = false
        consecutiveFatalAudioErrors = 0
        acquireWakeLockIfAllowed()
        AikoServiceState.update {
            it.copy(
                serviceRunning = true,
                isPaused = false,
                isMicLatchedOn = true,
                orbPhase = OrbPhase.ACTIVE_LISTENING,
                statusDetail = "AI Resumed • Mic ON continuously"
            )
        }
        isMicLatchedInternal = true
        updateNotification(false)
        scheduleContinuousListenLoop()
    }

    private fun stopAiService() {
        isStopping = true
        isAlwaysActiveInternal = false
        isMicLatchedInternal = false
        listenLoopJob?.cancel()
        appContainer.voiceManager.destroy()
        appContainer.ttsEngine.stopSpeaking()
        releaseWakeLock()
        serviceScope.launch {
            appContainer.preferencesRepository.setAiEnabled(false)
        }
        AikoServiceState.update {
            it.copy(
                serviceRunning = false,
                isMicLatchedOn = false,
                isPaused = false,
                isListening = false,
                isSpeaking = false,
                isWakeLockHeld = false,
                micLevel = 0f,
                livePartialTranscript = "",
                orbPhase = OrbPhase.OFF,
                statusDetail = "Mic is OFF. Tap Mic ON to talk continuously."
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun scheduleContinuousListenLoop() {
        listenLoopJob?.cancel()
        listenLoopJob = serviceScope.launch {
            while (!isStopping && !isPausedInternal && (isMicLatchedInternal || isAlwaysActiveInternal)) {
                val settings = appContainer.preferencesRepository.settingsFlow.first()

                if (!settings.speechRecognitionEnabled) {
                    AikoServiceState.update {
                        it.copy(
                            isMicLatchedOn = false,
                            isListening = false,
                            statusDetail = "Speech Recognition is disabled in Voice Settings."
                        )
                    }
                    break
                }

                if (!appContainer.voiceManager.isRecognitionAvailable()) {
                    AikoServiceState.update {
                        it.copy(
                            isMicLatchedOn = false,
                            isListening = false,
                            orbPhase = OrbPhase.OFF,
                            statusDetail = "Android Speech Recognition service is unavailable on this device. Use System Voice Prompt or type in Chat."
                        )
                    }
                    stopAiService()
                    break
                }

                // Wait until TTS finishes speaking so mic NEVER records Aiko's own voice
                while (appContainer.ttsEngine.isSpeaking.value && !isStopping && !isPausedInternal && isMicLatchedInternal) {
                    delay(120L)
                }
                if (isStopping || isPausedInternal || (!isMicLatchedInternal && !isAlwaysActiveInternal)) break

                val localeTag = LanguageCatalog.infoFor(settings.speechRecognitionLangCode).localeTag
                val awaitResult = CompletableDeferred<Int>() // 0 = result handled, >0 = SpeechRecognizer error code

                // Keep solid ACTIVE_LISTENING UI while Mic is latched ON — never flash OFF between cycles!
                AikoServiceState.update {
                    it.copy(
                        isListening = true,
                        isMicLatchedOn = isMicLatchedInternal,
                        orbPhase = OrbPhase.ACTIVE_LISTENING,
                        statusDetail = if (isMicLatchedInternal) {
                            "Mic ON • Speak anytime (tap Mic OFF to stop)"
                        } else {
                            "AI Active • Say \"${settings.wakePhrase}\""
                        }
                    )
                }

                appContainer.voiceManager.startListening(
                    languageLocaleTag = localeTag,
                    preferOffline = settings.offlineOnlyMode,
                    onResult = { transcript ->
                        consecutiveFatalAudioErrors = 0
                        serviceScope.launch {
                            val bypass = isMicLatchedInternal ||
                                !settings.wakeWordEnabled ||
                                System.currentTimeMillis() < activeFollowUpUntilMs
                            handleRecognizedTranscript(transcript, bypassWakeWord = bypass)
                            awaitResult.complete(0)
                        }
                    },
                    onError = { errorCode, msg ->
                        if (errorCode == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            AikoServiceState.update {
                                it.copy(isListening = false, isMicLatchedOn = false, statusDetail = msg)
                            }
                            stopAiService()
                            awaitResult.complete(errorCode)
                            return@startListening
                        }

                        if (errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                            errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        ) {
                            // Silence or no match: DO NOT flip UI to OFF! Keep Mic latched ON seamlessly.
                            consecutiveFatalAudioErrors = 0
                        } else if (errorCode == SpeechRecognizer.ERROR_AUDIO || errorCode == -1) {
                            consecutiveFatalAudioErrors++
                            if (consecutiveFatalAudioErrors >= 5) {
                                AikoServiceState.update {
                                    it.copy(
                                        isListening = false,
                                        isMicLatchedOn = false,
                                        orbPhase = OrbPhase.OFF,
                                        statusDetail = "Audio input unavailable or busy in another app. Tap Mic ON to retry."
                                    )
                                }
                                stopAiService()
                                awaitResult.complete(errorCode)
                                return@startListening
                            }
                        } else {
                            consecutiveFatalAudioErrors = 0
                        }
                        awaitResult.complete(errorCode)
                    }
                )

                val code = awaitResult.await()
                if (isStopping || isPausedInternal || (!isMicLatchedInternal && !isAlwaysActiveInternal)) break

                // Smart settle delay prevents recognizer-busy loops & acoustic echo
                val settleDelayMs = when (code) {
                    0 -> 280L // After full spoken answer completed
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> 550L
                    SpeechRecognizer.ERROR_AUDIO, -1 -> 750L
                    else -> if (settings.batterySaverMode) 650L else 180L
                }
                delay(settleDelayMs)
            }
        }
    }

    private suspend fun handleRecognizedTranscript(transcript: String, bypassWakeWord: Boolean) {
        val settings = appContainer.preferencesRepository.settingsFlow.first()
        AikoServiceState.update {
            it.copy(
                lastTranscript = transcript,
                livePartialTranscript = "",
                isListening = false
            )
        }

        val effectiveQuery = if (!bypassWakeWord && settings.wakeWordEnabled) {
            if (!VoiceRecognitionManager.matchesWakePhrase(transcript, settings.wakePhrase)) {
                AikoServiceState.update {
                    it.copy(
                        orbPhase = OrbPhase.IDLE_LISTENING,
                        statusDetail = "Say \"${settings.wakePhrase}\" followed by your request"
                    )
                }
                return
            }
            activeFollowUpUntilMs = System.currentTimeMillis() + 30_000L
            val stripped = VoiceRecognitionManager.stripWakePhrase(transcript, settings.wakePhrase)
            if (stripped.isBlank()) {
                val greeting = LanguageCatalog.infoFor(settings.selectedLanguageCode).sampleGreeting
                AikoServiceState.update {
                    it.copy(
                        liveBubbleText = greeting,
                        orbPhase = OrbPhase.SPEAKING,
                        statusDetail = "Yes! Listening to your command..."
                    )
                }
                if (settings.autoSpeakReplies) {
                    appContainer.ttsEngine.speakAndAwait(
                        text = greeting,
                        languageCode = settings.voiceLanguageCode,
                        voiceId = settings.selectedVoiceId,
                        pitch = settings.voicePitch,
                        speed = settings.speechSpeed,
                        naturalPauses = settings.naturalPausesEnabled,
                        volume = settings.voiceVolume
                    )
                }
                return
            }
            stripped
        } else {
            activeFollowUpUntilMs = System.currentTimeMillis() + 30_000L
            transcript
        }

        AikoServiceState.update { it.copy(orbPhase = OrbPhase.THINKING, statusDetail = "Running \"$effectiveQuery\"...") }

        if (settings.saveHistoryLocally && !settings.privacyModeEnabled) {
            appContainer.chatDao.insertMessage(
                ChatMessageEntity(
                    sessionId = "voice_session",
                    isFromUser = true,
                    text = effectiveQuery,
                    languageCode = settings.selectedLanguageCode
                )
            )
        }

        val activeAccount = if (settings.loggedInPhone.isNotBlank()) {
            appContainer.userAccountDao.getAccount(settings.loggedInPhone)
        } else null
        val hasProAccess = (activeAccount?.isAdmin == true) || (activeAccount?.isProLifetime == true)

        val reply = appContainer.offlineAiEngine.processUserInput(effectiveQuery, settings, hasProAccess)

        if (settings.saveHistoryLocally && !settings.privacyModeEnabled) {
            appContainer.chatDao.insertMessage(
                ChatMessageEntity(
                    sessionId = "voice_session",
                    isFromUser = false,
                    text = reply.text,
                    languageCode = reply.detectedLanguage,
                    actionBadge = reply.actionBadge
                )
            )
        }

        AikoServiceState.update {
            it.copy(
                liveBubbleText = reply.text,
                orbPhase = if (settings.autoSpeakReplies) OrbPhase.SPEAKING else OrbPhase.ACTIVE_LISTENING,
                statusDetail = reply.actionBadge ?: "Executed offline",
                pendingVoiceCallNumber = reply.pendingCallNumber ?: it.pendingVoiceCallNumber,
                pendingVoiceCallLabel = reply.pendingCallLabel ?: it.pendingVoiceCallLabel,
                pendingVoiceNavRoute = reply.navigateRoute ?: it.pendingVoiceNavRoute,
                pendingVoiceProRequired = reply.requiresProUpgrade || it.pendingVoiceProRequired
            )
        }

        if (settings.autoSpeakReplies) {
            val speakLang = if (settings.autoDetectLanguage) reply.detectedLanguage else settings.voiceLanguageCode
            appContainer.ttsEngine.speakAndAwait(
                text = reply.text,
                languageCode = speakLang,
                voiceId = settings.selectedVoiceId,
                pitch = settings.voicePitch,
                speed = settings.speechSpeed,
                naturalPauses = settings.naturalPausesEnabled,
                volume = settings.voiceVolume
            )
        }
    }

    private fun acquireWakeLockIfAllowed() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AikoAi::VoiceWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(10 * 60 * 1000L)
            }
            AikoServiceState.update { it.copy(isWakeLockHeld = wakeLock?.isHeld == true) }
        } catch (_: Throwable) {
            AikoServiceState.update { it.copy(isWakeLockHeld = false) }
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
        AikoServiceState.update { it.copy(isWakeLockHeld = false) }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(isPaused: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(isPaused))
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(isPaused: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleAction = if (isPaused) {
            val resumePending = PendingIntent.getService(
                this,
                101,
                Intent(this, AikoForegroundService::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            NotificationCompat.Action(0, getString(R.string.action_resume), resumePending)
        } else {
            val pausePending = PendingIntent.getService(
                this,
                102,
                Intent(this, AikoForegroundService::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            NotificationCompat.Action(0, getString(R.string.action_pause), pausePending)
        }

        val stopPending = PendingIntent.getService(
            this,
            103,
            Intent(this, AikoForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aiko_logo_transparent)
            .setContentTitle(
                if (isPaused) getString(R.string.notification_title_paused)
                else getString(R.string.notification_title_listening)
            )
            .setContentText(
                if (isPaused) getString(R.string.notification_text_paused)
                else getString(R.string.notification_text_listening)
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(toggleAction)
            .addAction(0, getString(R.string.action_stop_ai), stopPending)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AikoServiceState.update { it.copy(recoveryCount = it.recoveryCount + 1) }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        listenLoopJob?.cancel()
        rmsCollectJob?.cancel()
        partialCollectJob?.cancel()
        speakingCollectJob?.cancel()
        releaseWakeLock()
        appContainer.voiceManager.destroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "aiko_always_active_channel"
        const val NOTIFICATION_ID = 4201

        const val ACTION_START = "com.example.aiko.ACTION_START"
        const val ACTION_PAUSE = "com.example.aiko.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.aiko.ACTION_RESUME"
        const val ACTION_STOP = "com.example.aiko.ACTION_STOP"
        const val ACTION_LISTEN_NOW = "com.example.aiko.ACTION_LISTEN_NOW"
        const val ACTION_MIC_ON = "com.example.aiko.ACTION_MIC_ON"
        const val ACTION_MIC_OFF = "com.example.aiko.ACTION_MIC_OFF"

        fun startService(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, AikoForegroundService::class.java).setAction(action)
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendControlAction(context: Context, action: String) {
            val intent = Intent(context, AikoForegroundService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                (action == ACTION_START || action == ACTION_MIC_ON || action == ACTION_LISTEN_NOW)
            ) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
