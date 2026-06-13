package com.example.calitech

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.interop.UIKitView
import com.example.calitech.domain.detector.IosPoseDetector
import com.example.calitech.domain.detector.PoseDetector
import com.example.calitech.domain.model.PoseResult
import com.example.calitech.platform.CameraFrame
import kotlinx.cinterop.BetaInteropApi
import org.koin.compose.koinInject
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusDenied
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVAuthorizationStatusRestricted
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceDiscoverySession
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureDevicePositionBack
import platform.AVFoundation.AVCaptureDevicePositionFront
import platform.AVFoundation.AVCaptureDeviceTypeBuiltInWideAngleCamera
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureSessionPreset1280x720
import platform.AVFoundation.AVCaptureVideoDataOutput
import platform.AVFoundation.AVCaptureVideoDataOutputSampleBufferDelegateProtocol
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVCaptureVideoOrientationPortrait
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRetain
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.NSNumber
import kotlinx.cinterop.readValue
import platform.CoreGraphics.CGRectZero
import platform.QuartzCore.CATransaction
import platform.UIKit.UIView
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.DISPATCH_TIME_NOW

/**
 * iOS actual implementation of camera preview using AVFoundation.
 *
 * Uses AVCaptureSession to stream live camera frames into Compose
 * via UIKitView, and captures BGRA frames from the video data output.
 * Frames are delivered as-is (BGRA byte order) in [CameraFrame.data];
 * [IosPoseDetector] creates the CGImage with the matching BGRA bitmapInfo
 * so no per-frame color channel copy is needed.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
@Composable
actual fun PlatformCameraPreview(
    isFrontCamera: Boolean,
    onFrameCaptured: (CameraFrame) -> Unit,
    onPoseDetected: ((PoseResult) -> Unit)?
) {
    var permissionGranted by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }

    // Check and request camera permission
    LaunchedEffect(Unit) {
        when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
            AVAuthorizationStatusAuthorized -> {
                permissionGranted = true
            }
            AVAuthorizationStatusNotDetermined -> {
                AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                    platform.darwin.dispatch_async(platform.darwin.dispatch_get_main_queue()) {
                        permissionGranted = granted
                        permissionDenied = !granted
                    }
                }
            }
            AVAuthorizationStatusDenied, AVAuthorizationStatusRestricted -> {
                permissionDenied = true
            }
        }
    }

    when {
        permissionDenied -> {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Camera permission denied.\nPlease enable it in Settings.",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        }
        permissionGranted -> {
            IosCameraView(
                isFrontCamera = isFrontCamera,
                onFrameCaptured = onFrameCaptured,
                onPoseDetected = onPoseDetected
            )
        }
        else -> {
            // Still loading / waiting for permission response
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Requesting camera access...",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        }
    }
}

/**
 * Composable that embeds an AVCaptureSession camera preview inside Compose.
 *
 * When [onPoseDetected] is provided, uses the direct CVPixelBuffer → Vision fast path:
 * frames are passed to [IosPoseDetector.detectFromPixelBuffer] without any byte copying,
 * so any pixel format the camera delivers (YUV 420v, BGRA, etc.) works correctly.
 * This bypasses the [CameraFrame] ByteArray pipeline that breaks when AVFoundation
 * ignores the BGRA videoSettings request (observed on iOS 18).
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, kotlin.native.runtime.NativeRuntimeApi::class)
@Composable
private fun IosCameraView(
    isFrontCamera: Boolean,
    onFrameCaptured: (CameraFrame) -> Unit,
    onPoseDetected: ((PoseResult) -> Unit)?
) {
    val captureSession = remember { AVCaptureSession() }
    val videoQueue = remember { dispatch_queue_create("com.calitech.videoQueue", null) }

    // Inject IosPoseDetector via Koin for the pixel-buffer fast path.
    val poseDetector: PoseDetector = koinInject()
    val iosPoseDetector = remember(poseDetector) { poseDetector as? IosPoseDetector }

    // rememberUpdatedState ensures the callback always calls the latest onPoseDetected
    // without invalidating pixelBufferCallback's remember key on every recomposition.
    val currentOnPoseDetected = rememberUpdatedState(onPoseDetected)

    // Dedicated serial queue for Vision so it NEVER runs on the AVCaptureVideoDataOutput
    // delegate (video) queue. Blocking the video queue stalls the capture pipeline and
    // visibly freezes the preview — worst on the back camera, where a detected body makes
    // each Vision call expensive. Running Vision here keeps the video queue free.
    val visionQueue = remember { dispatch_queue_create("com.calitech.visionQueue", null) }
    // Single-permit semaphore acts as a non-blocking "busy" gate: if Vision is still
    // processing the previous frame we drop the current one instead of queueing it,
    // bounding latency and memory. (DO NOT use scope.launch(Dispatchers.Default) — the
    // Kotlin/Native thread pool interacting with the GCD video queue caused the v2 freeze.)
    val visionBusy = remember { dispatch_semaphore_create(1) }
    // Counts processed frames so we can force a GC every Nth frame (see below).
    val gcFrameCounter = remember { intArrayOf(0) }

    // Build the CVPixelBuffer callback. Invoked on the video queue; it returns almost
    // immediately. If Vision is free it retains the buffer and hands processing to
    // visionQueue, then releases the buffer and signals when done. If Vision is busy the
    // frame is dropped (semaphore not acquired). This yields a natural detection rate
    // without ever blocking the capture pipeline.
    val pixelBufferCallback: ((CVPixelBufferRef, Int, Int, Boolean) -> Unit)? =
        remember(iosPoseDetector) {
            if (iosPoseDetector != null) {
                { buffer, _, _, isFront ->
                    // Try to acquire without waiting; non-zero return = busy → drop frame.
                    if (dispatch_semaphore_wait(visionBusy, DISPATCH_TIME_NOW) == 0L) {
                        // Buffer is owned by AVFoundation only for the duration of this
                        // callback; retain it so it stays valid on the vision queue.
                        CVPixelBufferRetain(buffer)
                        dispatch_async(visionQueue) {
                            val result = autoreleasepool {
                                iosPoseDetector.detectSync(buffer, isFront)
                            }
                            CVPixelBufferRelease(buffer)
                            // Each frame creates a VNImageRequestHandler that retains the camera's
                            // CVPixelBuffer. In Kotlin/Native that ObjC wrapper is freed only on GC
                            // (unlike Swift ARC, which releases at scope exit), so without a nudge
                            // the AVCaptureVideoDataOutput buffer pool exhausts after ~14 frames and
                            // AVFoundation stops delivering frames for several seconds (the freeze).
                            // Forcing GC every few frames keeps the pool from filling. Every-frame
                            // GC also works but wastes CPU; every 5th is a safe margin under ~14.
                            if (++gcFrameCounter[0] >= 5) {
                                gcFrameCounter[0] = 0
                                kotlin.native.runtime.GC.collect()
                            }
                            dispatch_async(dispatch_get_main_queue()) {
                                currentOnPoseDetected.value?.invoke(result)
                                // Signal here (not on the vision queue) so the next frame's
                                // Vision pass cannot start until this result has been delivered
                                // to the UI. This back-pressures detection against the main
                                // queue's drain rate, bounding the main-queue backlog to one
                                // pending result. Signaling on the vision queue let Vision
                                // outrun the UI, so results piled up and displayed 5-10s late.
                                dispatch_semaphore_signal(visionBusy)
                            }
                        }
                    }
                }
            } else null
        }

    // The delegate is created once. isFrontCamera and onPixelBuffer are vars
    // so they stay in sync across recompositions without recreating the delegate.
    val delegate = remember {
        CameraFrameDelegate(
            isFrontCamera = isFrontCamera,
            onPixelBuffer = pixelBufferCallback,
            // Only wire the byte-copy path when the fast path is unavailable.
            onFrame = if (pixelBufferCallback == null) onFrameCaptured else null
        )
    }
    delegate.isFrontCamera = isFrontCamera
    delegate.onPixelBuffer = pixelBufferCallback

    // Configure then start (or reconfigure) the session whenever the camera direction changes.
    // ORDERING IS CRITICAL: configureSession MUST complete before startRunning is called.
    // Previously startRunning() was dispatched async from the UIKitView factory while
    // configureSession ran later from LaunchedEffect — a race that left the session with
    // no inputs/outputs when it started, producing FigCaptureSourceRemote err=-17281 and
    // preventing any frames from ever reaching the delegate.
    LaunchedEffect(isFrontCamera) {
        if (captureSession.isRunning()) {
            println("CaliTech: stopping running session before reconfigure")
            captureSession.stopRunning()
        }
        println("CaliTech: configuring session (isFrontCamera=$isFrontCamera)")
        configureSession(captureSession, isFrontCamera, delegate, videoQueue)
        println("CaliTech: session configured, starting...")
        // startRunning() blocks the calling thread; dispatch to a background queue.
        val startQueue = dispatch_queue_create("com.calitech.sessionStart", null)
        platform.darwin.dispatch_async(startQueue) {
            captureSession.startRunning()
            println("CaliTech: session.startRunning() returned (isRunning=${captureSession.isRunning()})")
        }
    }

    // Lifecycle management
    DisposableEffect(Unit) {
        onDispose {
            println("CaliTech: disposing camera session")
            captureSession.stopRunning()
        }
    }

    // The preview layer is created once and kept across recompositions so that
    // both the factory and the update callback operate on the same instance.
    val previewLayer = remember {
        AVCaptureVideoPreviewLayer(session = captureSession).apply {
            videoGravity = AVLayerVideoGravityResizeAspectFill
        }
    }

    UIKitView(
        factory = {
            // Use a CameraContainerView so the preview layer is resized inside
            // layoutSubviews(). Relying only on UIKitView's `update` callback is
            // unreliable: the container's bounds are CGRectZero when update first
            // runs, leaving the preview layer at zero size — which shows as a
            // black screen even though the capture session is running fine.
            val containerView = CameraContainerView(previewLayer)
            containerView.layer.addSublayer(previewLayer)
            // Session is started from LaunchedEffect (above) to guarantee
            // configureSession() completes before startRunning() is called.
            containerView
        },
        modifier = Modifier.fillMaxSize(),
        update = { containerView ->
            // Keep the preview layer in sync when Compose changes the view size.
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            previewLayer.frame = containerView.bounds
            CATransaction.commit()
        }
    )
}

/**
 * A UIView whose sole job is to keep the supplied [AVCaptureVideoPreviewLayer]
 * sized to its own bounds. This guarantees the preview fills the view as soon as
 * Auto Layout / Compose assigns a real frame, avoiding the zero-size black screen
 * that occurs when the layer frame is set only from UIKitView's `update` callback.
 */
@OptIn(ExperimentalForeignApi::class)
private class CameraContainerView(
    private val previewLayer: AVCaptureVideoPreviewLayer
) : UIView(frame = CGRectZero.readValue()) {

    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        previewLayer.frame = bounds
        CATransaction.commit()
    }
}

/**
 * Configure the AVCaptureSession with the appropriate camera and video output.
 */
@OptIn(ExperimentalForeignApi::class)
private fun configureSession(
    session: AVCaptureSession,
    isFrontCamera: Boolean,
    delegate: CameraFrameDelegate,
    videoQueue: platform.darwin.dispatch_queue_t
) {
    session.beginConfiguration()

    // Remove existing inputs
    session.inputs.forEach { input ->
        @Suppress("UNCHECKED_CAST")
        session.removeInput(input as platform.AVFoundation.AVCaptureInput)
    }

    // Remove existing outputs
    session.outputs.forEach { output ->
        @Suppress("UNCHECKED_CAST")
        session.removeOutput(output as platform.AVFoundation.AVCaptureOutput)
    }

    // 720p gives a usable resolution for pose detection and is well supported
    // alongside kCVPixelFormatType_32BGRA on all modern iOS devices.
    // AVCaptureSessionPresetMedium (~480×360) can trigger FigCaptureSourceRemote
    // errors (-17281) when an explicit BGRA pixel format is also requested.
    session.sessionPreset = AVCaptureSessionPreset1280x720

    // Add camera input.
    val position = if (isFrontCamera) AVCaptureDevicePositionFront else AVCaptureDevicePositionBack
    val discoverySession = AVCaptureDeviceDiscoverySession.discoverySessionWithDeviceTypes(
        deviceTypes = listOf(AVCaptureDeviceTypeBuiltInWideAngleCamera),
        mediaType = AVMediaTypeVideo,
        position = position
    )
    val device: AVCaptureDevice? = discoverySession.devices.firstOrNull() as? AVCaptureDevice
        ?: AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo)

    if (device == null) {
        println("CaliTech ⚠️ configureSession: no camera device found for position=$position — no frames will be delivered")
        session.commitConfiguration()
        return
    }

    val input = AVCaptureDeviceInput.deviceInputWithDevice(device, null)
    if (input == null) {
        println("CaliTech ⚠️ configureSession: AVCaptureDeviceInput creation failed — no frames will be delivered")
        session.commitConfiguration()
        return
    }
    if (!session.canAddInput(input)) {
        println("CaliTech ⚠️ configureSession: session.canAddInput returned false — no frames will be delivered")
        session.commitConfiguration()
        return
    }
    session.addInput(input)
    println("CaliTech: camera input added (isFrontCamera=$isFrontCamera, device=${device.localizedName})")

    // Add video data output.
    // Use NSNumber(int:) — passing UInt/Int through a Kotlin Map→NSDictionary bridge fails
    // silently on Kotlin/Native (the runtime doesn't box them as NSNumber), so AVFoundation
    // ignores the pixel format entry. NSNumber(int:) is already an ObjC object and survives
    // the bridge without any boxing attempt.
    val videoOutput = AVCaptureVideoDataOutput()
    videoOutput.videoSettings = mapOf<Any?, Any?>(
        platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey to
                NSNumber(int = kCVPixelFormatType_32BGRA.toInt())
    )
    videoOutput.alwaysDiscardsLateVideoFrames = true
    videoOutput.setSampleBufferDelegate(delegate, queue = videoQueue)

    if (!session.canAddOutput(videoOutput)) {
        println("CaliTech ⚠️ configureSession: session.canAddOutput returned false — no frames will be delivered")
        session.commitConfiguration()
        return
    }
    session.addOutput(videoOutput)

    // DO NOT set videoOrientation = AVCaptureVideoOrientationPortrait here.
    // On iOS 18, the GPU rotation pipeline that implements portrait orientation
    // only outputs YUV (kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange).
    // It silently overrides any BGRA videoSettings request. The result is that
    // IosPoseDetector receives garbled pixel data (YUV bytes treated as BGRA).
    //
    // Instead we leave the connection in its default landscape orientation, so
    // the camera delivers native BGRA frames. IosPoseDetector passes the correct
    // orientation hint to VNImageRequestHandler so Vision internally rotates the
    // landscape frame to portrait before running pose detection — same result, no
    // format corruption.
    val connection = videoOutput.connectionWithMediaType(AVMediaTypeVideo)
    if (connection != null) {
        // Mirror front camera pixels so left/right match what the user sees in the preview.
        // NOTE: mirroring also moves the physical "top of scene" from the right edge of the
        // raw landscape frame to the LEFT edge. IosPoseDetector accounts for this by using
        // orientation 8 (kCGImagePropertyOrientationLeft) for the front camera.
        if (isFrontCamera && connection.isVideoMirroringSupported()) {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.videoMirrored = true
            println("CaliTech: front camera mirroring enabled")
        }
    } else {
        println("CaliTech ⚠️ configureSession: no video connection found on output — orientation cannot be set")
    }

    session.commitConfiguration()
    println("CaliTech: session configured successfully (preset=1280x720, format=BGRA)")
}

/**
 * AVCaptureVideoDataOutput delegate.
 *
 * Supports two modes:
 *
 * **Fast path** ([onPixelBuffer] ≠ null): passes the raw [CVPixelBufferRef] directly
 * to the caller without any byte copying. Works with any pixel format the camera
 * delivers (YUV 420v, BGRA, etc.). The caller is responsible for retaining the buffer
 * before the callback returns and releasing it after processing.
 *
 * **Legacy path** ([onFrame] ≠ null): copies raw BGRA bytes into a tightly-packed
 * [ByteArray] (stripping hardware row-alignment padding) and wraps it as a [CameraFrame].
 * Only works when the camera delivers BGRA (kCVPixelFormatType_32BGRA).
 */
@OptIn(ExperimentalForeignApi::class)
private class CameraFrameDelegate(
    var isFrontCamera: Boolean = false,
    var onPixelBuffer: ((CVPixelBufferRef, Int, Int, Boolean) -> Unit)? = null,
    private val onFrame: ((CameraFrame) -> Unit)? = null
) : NSObject(), AVCaptureVideoDataOutputSampleBufferDelegateProtocol {

    private var frameCount = 0

    override fun captureOutput(
        output: platform.AVFoundation.AVCaptureOutput,
        didOutputSampleBuffer: CMSampleBufferRef?,
        fromConnection: platform.AVFoundation.AVCaptureConnection
    ) {
        frameCount++
        if (frameCount <= 3 || frameCount % 60 == 0) {
            println("CaliTech: captureOutput called (frame #$frameCount, bufferNull=${didOutputSampleBuffer == null})")
        }
        val sampleBuffer = didOutputSampleBuffer ?: return
        val pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) ?: return

        try {
            // ── Fast path: hand CVPixelBuffer to the callback ────────────────────
            // The callback offloads Vision to a dedicated queue and returns at once
            // (or drops the frame if Vision is busy), so this delegate never blocks.
            val pixelBufferCb = onPixelBuffer
            if (pixelBufferCb != null) {
                val width = CVPixelBufferGetWidth(pixelBuffer).toInt()
                val height = CVPixelBufferGetHeight(pixelBuffer).toInt()
                val fmt = CVPixelBufferGetPixelFormatType(pixelBuffer)
                if (frameCount <= 3) {
                    println("CaliTech: [fast path] frame #$frameCount format=0x${fmt.toString(16).uppercase()} ${width}x${height}")
                }
                pixelBufferCb(pixelBuffer, width, height, isFrontCamera)
                return
            }

            // ── Legacy path: byte copy (BGRA only) ───────────────────────────────
            CVPixelBufferLockBaseAddress(pixelBuffer, platform.CoreVideo.kCVPixelBufferLock_ReadOnly)
            try {
                val baseAddress = CVPixelBufferGetBaseAddress(pixelBuffer) ?: return
                val width = CVPixelBufferGetWidth(pixelBuffer).toInt()
                val height = CVPixelBufferGetHeight(pixelBuffer).toInt()
                val bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer).toInt()
                val pixelWidth = width * 4
                val actualFormat = CVPixelBufferGetPixelFormatType(pixelBuffer)
                if (frameCount <= 3) {
                    println("CaliTech: [legacy path] frame format=0x${actualFormat.toString(16).uppercase()} (BGRA=0x42475241), ${width}x${height}, bytesPerRow=$bytesPerRow, pixelWidth=$pixelWidth")
                }
                if (bytesPerRow < pixelWidth) {
                    if (frameCount <= 3) {
                        println("CaliTech: ⚠️ bytesPerRow=$bytesPerRow < pixelWidth=$pixelWidth — wrong pixel format! Skipping frame.")
                    }
                    return
                }
                val bgraBytes = ByteArray(width * height * 4)
                @Suppress("UNCHECKED_CAST")
                val srcPtr: CPointer<ByteVar> = baseAddress.reinterpret()
                bgraBytes.usePinned { pinned ->
                    for (y in 0 until height) {
                        val srcRowOffset = y * bytesPerRow
                        val dstRowOffset = y * pixelWidth
                        for (i in 0 until pixelWidth) {
                            pinned.get()[dstRowOffset + i] = srcPtr[srcRowOffset + i]
                        }
                    }
                }
                if (frameCount <= 3) {
                    println("CaliTech: sending BGRA frame (${width}x${height}, ${bgraBytes.size} bytes)")
                }
                onFrame?.invoke(
                    CameraFrame(
                        data = bgraBytes,
                        width = width,
                        height = height,
                        timestampMs = (platform.Foundation.NSDate().timeIntervalSince1970() * 1000).toLong(),
                        isFrontCamera = isFrontCamera
                    )
                )
            } finally {
                CVPixelBufferUnlockBaseAddress(pixelBuffer, platform.CoreVideo.kCVPixelBufferLock_ReadOnly)
            }
        } catch (t: Throwable) {
            println("CaliTech CameraDelegate Error: ${t.message}")
        }
    }
}
