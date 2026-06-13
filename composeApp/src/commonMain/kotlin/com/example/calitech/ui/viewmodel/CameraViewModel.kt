package com.example.calitech.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.calitech.domain.model.PoseResult
import com.example.calitech.domain.usecase.PoseEstimationUseCase
import com.example.calitech.platform.CameraFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

import kotlinx.coroutines.sync.Mutex

/**
 * UI State for the Camera screen.
 */
data class CameraUiState(
    val isDetecting: Boolean = false,
    val poseResult: PoseResult = PoseResult.EMPTY,
    val isFrontCamera: Boolean = true,
    val errorMessage: String? = null
)

/**
 * ViewModel for the Live Camera screen.
 *
 * Follows MVVM — exposes reactive [StateFlow] for the UI to observe.
 * Uses the Observer pattern via StateFlow for reactive updates.
 *
 * @property poseEstimationUseCase Injected use case for running pose detection
 */
class CameraViewModel(
    private val poseEstimationUseCase: PoseEstimationUseCase
) : ViewModel() {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val inferenceMutex = Mutex()

    /**
     * Process a single camera frame through MoveNet.
     * Called by the camera preview for each analysis frame.
     */
    private var vmFrameCount = 0

    fun onFrameCaptured(frame: CameraFrame) {
        vmFrameCount++
        if (vmFrameCount <= 3 || vmFrameCount % 60 == 0) {
            println("CaliTech ViewModel: onFrameCaptured #$vmFrameCount (${frame.width}x${frame.height})")
        }
        // Strict thread-safe frame drop to prevent overlapping invocations
        if (!inferenceMutex.tryLock()) return

        viewModelScope.launch {
            _uiState.update { it.copy(isDetecting = true) }

            try {
                val result = poseEstimationUseCase(
                    imageBytes = frame.data,
                    width = frame.width,
                    height = frame.height,
                    isFrontCamera = frame.isFrontCamera
                )
                if (vmFrameCount <= 5 || result.score > 0f) {
                    println("CaliTech ViewModel: result score=${result.score}, keypoints=${result.keypoints.size}, nonZero=${result.keypoints.count { it.confidence > 0.2f }}")
                }
                _uiState.update {
                    it.copy(
                        isDetecting = false,
                        poseResult = result,
                        errorMessage = null
                    )
                }
            } catch (e: Throwable) {
                println("CaliTech ViewModel: detection threw ${e::class.simpleName}: ${e.message}")
                _uiState.update {
                    it.copy(
                        isDetecting = false,
                        errorMessage = e.message ?: "Unknown error in pose detection"
                    )
                }
            } finally {
                inferenceMutex.unlock()
            }
        }
    }

    /**
     * Toggle between front and back cameras.
     */
    fun toggleCamera() {
        _uiState.update { it.copy(isFrontCamera = !it.isFrontCamera) }
    }

    /**
     * Receive a pose result detected via the iOS native CVPixelBuffer fast path.
     * Called from [PlatformCameraPreview]'s onPoseDetected callback; bypasses the
     * ByteArray pipeline entirely so detection works regardless of pixel format.
     */
    fun onPoseResultReceived(result: PoseResult) {
        _uiState.update { it.copy(poseResult = result, isDetecting = false) }
    }

    /**
     * Clear any error state.
     */
    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }
}
