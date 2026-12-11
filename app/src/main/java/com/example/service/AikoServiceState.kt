package com.example.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class OrbPhase {
    OFF,
    IDLE_LISTENING,
    ACTIVE_LISTENING,
    THINKING,
    SPEAKING,
    PAUSED
}

data class AikoRuntimeState(
    val serviceRunning: Boolean = false,
    val isMicLatchedOn: Boolean = false,
    val isPaused: Boolean = false,
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val isWakeLockHeld: Boolean = false,
    val orbPhase: OrbPhase = OrbPhase.OFF,
    val micLevel: Float = 0f,
    val liveBubbleText: String = "",
    val lastTranscript: String = "",
    val livePartialTranscript: String = "",
    val statusDetail: String = "Mic is OFF. Tap Mic ON to talk continuously.",
    val recoveryCount: Int = 0,
    val pendingVoiceCallNumber: String? = null,
    val pendingVoiceCallLabel: String? = null,
    val pendingVoiceNavRoute: String? = null,
    val pendingVoiceProRequired: Boolean = false
)

object AikoServiceState {
    private val _state = MutableStateFlow(AikoRuntimeState())
    val state: StateFlow<AikoRuntimeState> = _state.asStateFlow()

    fun update(transform: (AikoRuntimeState) -> AikoRuntimeState) {
        _state.update(transform)
    }
}
