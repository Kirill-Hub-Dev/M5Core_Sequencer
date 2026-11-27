package com.m5core2.sequencer.service

import com.m5core2.sequencer.data.CatalogManifest
import com.m5core2.sequencer.data.CatalogProgram
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TransferStage {
    IDLE,
    DOWNLOADING,
    UPLOADING,
    FINISHING,
    DONE,
    ERROR,
    CANCELED
}

data class TransferRequest(
    val host: String,
    val port: Int,
    val program: CatalogProgram,
    val manifest: CatalogManifest,
    val isResume: Boolean = false
)

data class TransferUiState(
    val stage: TransferStage = TransferStage.IDLE,
    val programName: String = "",
    val fileName: String = "",
    val currentFileLabel: String = "",
    val progressPercent: Int = 0,
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val detailText: String = "",
    val errorMessage: String = "",
    val canResume: Boolean = false,
    val eventId: Long = 0L
) {
    val isActive: Boolean
        get() = stage == TransferStage.DOWNLOADING ||
            stage == TransferStage.UPLOADING ||
            stage == TransferStage.FINISHING
}

object TransferStateHolder {
    private val _state = MutableStateFlow(TransferUiState())
    val state: StateFlow<TransferUiState> = _state.asStateFlow()

    @Volatile
    var lastRequest: TransferRequest? = null

    fun update(newState: TransferUiState) {
        _state.value = newState.copy(eventId = System.nanoTime())
    }

    fun resetToIdle() {
        _state.value = TransferUiState(stage = TransferStage.IDLE, eventId = System.nanoTime())
    }
}
