package com.example.calitech.domain.detector

import com.example.calitech.domain.model.BodyPart
import com.example.calitech.domain.model.Keypoint
import com.example.calitech.domain.model.PoseResult
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.Foundation.NSError
import platform.Vision.VNDetectHumanBodyPoseRequest
import platform.Vision.VNHumanBodyPoseObservation
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftAnkle
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftEar
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftElbow
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftEye
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftHip
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftKnee
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftShoulder
import platform.Vision.VNHumanBodyPoseObservationJointNameLeftWrist
import platform.Vision.VNHumanBodyPoseObservationJointNameNose
import platform.Vision.VNHumanBodyPoseObservationJointNameRightAnkle
import platform.Vision.VNHumanBodyPoseObservationJointNameRightEar
import platform.Vision.VNHumanBodyPoseObservationJointNameRightElbow
import platform.Vision.VNHumanBodyPoseObservationJointNameRightEye
import platform.Vision.VNHumanBodyPoseObservationJointNameRightHip
import platform.Vision.VNHumanBodyPoseObservationJointNameRightKnee
import platform.Vision.VNHumanBodyPoseObservationJointNameRightShoulder
import platform.Vision.VNHumanBodyPoseObservationJointNameRightWrist
import platform.Vision.VNHumanBodyPoseObservationJointsGroupNameAll
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizedPoint

/**
 * A native-framework-agnostic joint reading produced by [IosPoseDetector] before mapping.
 *
 * Coordinates are in Apple Vision's normalized space (bottom-left origin, y-up).
 */
internal data class VisionJoint(val x: Float, val y: Float, val confidence: Float)

/**
 * iOS implementation of [PoseDetector] using Apple's Vision framework
 * (`VNDetectHumanBodyPoseRequest`), reached through Kotlin/Native `platform.Vision` interop.
 *
 * No TensorFlow Lite, no model file, no CocoaPods. Vision ships with iOS 14+.
 *
 * Pipeline:
 *  1. Build a [CGImageRef] from the raw BGRA byte buffer received from [CameraFrameDelegate].
 *     Uses `kCGBitmapByteOrder32Little | kCGImageAlphaNoneSkipFirst` — the native BGRA layout
 *     on ARM64; no per-pixel channel swap is needed.
 *  2. Run `VNDetectHumanBodyPoseRequest` synchronously via a [VNImageRequestHandler].
 *  3. Read the best [VNHumanBodyPoseObservation] and map its 19 joints → canonical COCO-17,
 *     flipping the y axis (Vision is bottom-left origin; the canonical schema is top-left).
 */
@OptIn(ExperimentalForeignApi::class)
class IosPoseDetector : PoseDetector {

    // Apple docs recommend reusing the request object across frames for performance.
    private val poseRequest = VNDetectHumanBodyPoseRequest()

    override suspend fun detect(
        imageBytes: ByteArray,
        width: Int,
        height: Int,
        isFrontCamera: Boolean
    ): PoseResult = withContext(Dispatchers.Default) {
        if (imageBytes.isEmpty() || width <= 0 || height <= 0) {
            println("IosPoseDetector: detect() called with invalid input (bytes=${imageBytes.size}, ${width}x${height})")
            return@withContext PoseResult.EMPTY
        }
        try {
            // Log a sample of pixel values so we can verify image data is valid (not black/garbled).
            if (imageBytes.size >= 8) {
                val b0 = imageBytes[0].toInt() and 0xFF
                val g0 = imageBytes[1].toInt() and 0xFF
                val r0 = imageBytes[2].toInt() and 0xFF
                val a0 = imageBytes[3].toInt() and 0xFF
                val midOff = (height / 2 * width + width / 2) * 4
                val bm = if (imageBytes.size > midOff + 3) imageBytes[midOff].toInt() and 0xFF else -1
                val gm = if (imageBytes.size > midOff + 3) imageBytes[midOff + 1].toInt() and 0xFF else -1
                val rm = if (imageBytes.size > midOff + 3) imageBytes[midOff + 2].toInt() and 0xFF else -1
                println("IosPoseDetector: pixel(0,0) BGRA=[$b0,$g0,$r0,$a0]  pixel(center) BGR=[$bm,$gm,$rm]")
            }
            val cgImage = createCgImage(imageBytes, width, height)
                ?: return@withContext PoseResult.EMPTY
            try {
                val joints = runVision(cgImage, isFrontCamera) ?: return@withContext PoseResult.EMPTY
                val result = mapVisionJointsToPose(joints)
                println("IosPoseDetector: detected ${joints.size} joints, score=${result.score}")
                result
            } finally {
                CGImageRelease(cgImage)
            }
        } catch (t: Throwable) {
            println("IosPoseDetector: detect() threw ${t::class.simpleName}: ${t.message}")
            PoseResult.EMPTY
        }
    }

    /**
     * Build a [CGImageRef] from raw BGRA bytes (B,G,R,A per pixel, 4 bytes/pixel, tightly packed).
     *
     * `kCGBitmapByteOrder32Little | kCGImageAlphaNoneSkipFirst` is the canonical Core Graphics
     * descriptor for BGRA on little-endian (ARM64) hardware. It is listed in Apple's "Supported
     * Pixel Formats" table for 8 bits-per-component / 32 bits-per-pixel / RGB color space.
     * Using it here avoids any per-pixel channel swap and guarantees Vision receives a correctly
     * formatted image.
     *
     * The caller owns the returned image and must [CGImageRelease] it.
     */
    private fun createCgImage(imageBytes: ByteArray, width: Int, height: Int): CGImageRef? {
        val bytesPerRow = width * 4
        if (imageBytes.size < bytesPerRow * height) {
            println("IosPoseDetector: buffer too small (${imageBytes.size} < ${bytesPerRow * height}), skipping frame")
            return null
        }

        val colorSpace = CGColorSpaceCreateDeviceRGB() ?: run {
            println("IosPoseDetector: CGColorSpaceCreateDeviceRGB returned null")
            return null
        }
        try {
            return imageBytes.usePinned { pinned ->
                // kCGBitmapByteOrder32Little | kCGImageAlphaNoneSkipFirst describes BGRA on ARM64:
                // memory layout [B,G,R,A], little-endian word, alpha at the most-significant byte
                // (byte[3]) is SKIPPED — not interpreted as transparency.
                // CRITICAL: this device's camera delivers BGRA with alpha=0 (unused channel).
                // Using kCGImageAlphaPremultipliedFirst instead would cause CG to treat alpha=0
                // as fully transparent, zeroing all RGB channels and giving Vision a black image.
                // kCGImageAlphaNoneSkipFirst ignores the alpha byte and reads B,G,R directly.
                val bitmapInfo = kCGBitmapByteOrder32Little or CGImageAlphaInfo.kCGImageAlphaNoneSkipFirst.value
                val context = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = width.toULong(),
                    height = height.toULong(),
                    bitsPerComponent = 8u,
                    bytesPerRow = bytesPerRow.toULong(),
                    space = colorSpace,
                    bitmapInfo = bitmapInfo
                ) ?: run {
                    println("IosPoseDetector: CGBitmapContextCreate returned null (bitmapInfo=$bitmapInfo)")
                    return@usePinned null
                }

                try {
                    CGBitmapContextCreateImage(context)
                } finally {
                    CGContextRelease(context)
                }
            }
        } finally {
            CGColorSpaceRelease(colorSpace)
        }
    }

    /**
     * Run a synchronous human-body-pose request on [cgImage] and return the recognized joints
     * keyed by Vision joint name, or `null` if no body was detected.
     *
     * Errors from [VNImageRequestHandler.performRequests] and from individual joint lookups
     * are logged so failures are visible in the device console.
     */
    private fun runVision(cgImage: CGImageRef, isFrontCamera: Boolean): Map<String, VisionJoint>? = memScoped {
        // Reuse cached request — Apple documentation recommends this for performance.
        //
        // Orientation hint tells Vision the physical orientation of the scene in the landscape
        // 1280×720 frame delivered by AVFoundation (no portrait rotation set on the connection,
        // to avoid iOS 18's YUV override — see PlatformCameraPreview.ios.kt).
        //
        // Back camera (isFrontCamera=false):
        //   Physical top of scene (head) is at the RIGHT edge of the raw landscape frame.
        //   → kCGImagePropertyOrientationRight (6): "image was captured 90° CCW from portrait;
        //     rotate 90° CW to display correctly." Vision processes the image as upright portrait.
        //
        // Front camera (isFrontCamera=true, videoMirrored=true):
        //   Hardware mirroring flips the frame horizontally. The physical top (head) moves from
        //   the right edge to the LEFT edge of the landscape frame.
        //   → kCGImagePropertyOrientationLeft (8): "image was captured 90° CW from portrait;
        //     rotate 90° CCW to display correctly." Vision processes the mirrored frame as upright.
        val orientation: UInt = if (isFrontCamera) 8u else 6u
        println("IosPoseDetector: runVision orientation=$orientation isFrontCamera=$isFrontCamera size=${cgImage}")
        val handler = VNImageRequestHandler(cGImage = cgImage, orientation = orientation, options = emptyMap<Any?, Any?>())

        val errorVar = alloc<ObjCObjectVar<NSError?>>()
        val ok = handler.performRequests(listOf(poseRequest), errorVar.ptr)
        if (!ok) {
            val error = errorVar.value
            println("IosPoseDetector: performRequests failed — ${error?.localizedDescription ?: "unknown"} (code=${error?.code})")
            return null
        }

        val observation = poseRequest.results?.firstOrNull() as? VNHumanBodyPoseObservation
            ?: run {
                println("IosPoseDetector: Vision ran OK but found no body (results=${poseRequest.results?.size ?: "null"})")
                return null
            }

        // Apple documentation recommends recognizedPoints(forGroupKey: .all) to get every
        // available joint in one call instead of querying each joint individually.
        // Per-joint lookup (recognizedPointForJointName) can silently return nil for joints
        // that are present but not queried correctly; the group API is more robust.
        val groupErrorVar = alloc<ObjCObjectVar<NSError?>>()
        val allPoints = observation.recognizedPointsForGroupKey(
            groupKey = VNHumanBodyPoseObservationJointsGroupNameAll,
            error = groupErrorVar.ptr
        ) ?: run {
            val err = groupErrorVar.value
            println("IosPoseDetector: recognizedPointsForGroupKey(all) failed — ${err?.localizedDescription}")
            return null
        }

        println("IosPoseDetector: recognizedPointsForGroupKey returned ${allPoints.size} joints")

        val joints = HashMap<String, VisionJoint>(allPoints.size)
        for (entry in allPoints.entries) {
            val jointName = entry.key?.toString() ?: continue
            val point = entry.value as? VNRecognizedPoint ?: continue
            point.location.useContents {
                joints[jointName] = VisionJoint(
                    x = this.x.toFloat(),
                    y = this.y.toFloat(),
                    confidence = point.confidence
                )
            }
        }
        joints
    }

    override fun close() {
        // Vision request handlers are per-call and self-releasing; nothing to retain.
    }

    /**
     * Synchronous fast path: run Vision directly on [pixelBuffer] without byte copying.
     * Must be called from a non-main thread (e.g. AVCaptureVideoDataOutput's serial queue).
     * The buffer must remain valid for the duration of this call.
     */
    fun detectSync(
        pixelBuffer: CVPixelBufferRef,
        isFrontCamera: Boolean
    ): PoseResult {
        return try {
            val joints = runVisionOnPixelBuffer(pixelBuffer, isFrontCamera)
                ?: return PoseResult.EMPTY
            val mapped = mapVisionJointsToPose(joints)
            // Front camera: AVFoundation hardware-mirrors the pixels (videoMirrored=true in
            // PlatformCameraPreview.ios.kt), so Vision already reports x in mirrored/preview
            // space. The shared SkeletonOverlay then applies an additional 1-x flip for front
            // cameras (required by Android). Pre-invert x here so the two flips cancel and the
            // skeleton aligns with what the user sees in the mirrored preview. Without this the
            // skeleton was left/right reversed.
            val result = if (isFrontCamera) {
                mapped.copy(keypoints = mapped.keypoints.map { it.copy(x = 1f - it.x) })
            } else {
                mapped
            }
            // NOTE: do NOT println per frame here. This runs on the Vision queue at ~30fps;
            // when the stdout/Xcode console pipe buffer fills, write() blocks this queue for
            // seconds, the busy semaphore is never signaled, detection halts, and the skeleton
            // freezes in ~6s cycles while the camera preview (separate render layer) keeps going.
            result
        } catch (t: Throwable) {
            println("IosPoseDetector: detectSync threw ${t::class.simpleName}: ${t.message}")
            PoseResult.EMPTY
        }
    }

    /**
     * Suspend fast path kept for compatibility. Prefer [detectSync] when already on
     * a background queue (e.g. AVCaptureVideoDataOutput delegate queue).
     */
    suspend fun detectFromPixelBuffer(
        pixelBuffer: CVPixelBufferRef,
        isFrontCamera: Boolean
    ): PoseResult = withContext(Dispatchers.Default) {
        try {
            val joints = runVisionOnPixelBuffer(pixelBuffer, isFrontCamera)
                ?: return@withContext PoseResult.EMPTY
            val result = mapVisionJointsToPose(joints)
            println("IosPoseDetector: PixelBuffer detected ${joints.size} joints, score=${result.score}")
            result
        } catch (t: Throwable) {
            println("IosPoseDetector: detectFromPixelBuffer threw ${t::class.simpleName}: ${t.message}")
            PoseResult.EMPTY
        }
    }

    private fun runVisionOnPixelBuffer(
        pixelBuffer: CVPixelBufferRef,
        isFrontCamera: Boolean
    ): Map<String, VisionJoint>? {
        // Back camera: head is at the RIGHT edge of the raw landscape frame → orientation 6.
        if (!isFrontCamera) {
            return recognizeAt(pixelBuffer, 6u)
        }

        // Front camera: deterministic orientation 8u (kCGImagePropertyOrientationLeft).
        // The connection is hardware-mirrored (videoMirrored=true), which moves the physical
        // top of the scene to the LEFT edge of the landscape frame, so 8u is the correct,
        // NON-mirrored rotation. Do NOT probe a candidate set: EXIF orientations 5 and 7 add a
        // horizontal mirror, so a probe that locks onto one of those flips the skeleton left↔right
        // nondeterministically between runs.
        return recognizeAt(pixelBuffer, 8u)
    }

    /**
     * Run the pose request on [pixelBuffer] with a specific [orientation] hint and return
     * the recognized joints, or `null` if no body was found / Vision failed.
     */
    private fun recognizeAt(
        pixelBuffer: CVPixelBufferRef,
        orientation: UInt
    ): Map<String, VisionJoint>? = memScoped {
        val handler = VNImageRequestHandler(
            cVPixelBuffer = pixelBuffer,
            orientation = orientation,
            options = emptyMap<Any?, Any?>()
        )
        val errorVar = alloc<ObjCObjectVar<NSError?>>()
        val ok = handler.performRequests(listOf(poseRequest), errorVar.ptr)
        if (!ok) {
            val error = errorVar.value
            println("IosPoseDetector: PixelBuffer performRequests failed — ${error?.localizedDescription ?: "unknown"}")
            return@memScoped null
        }
        val observation = poseRequest.results?.firstOrNull() as? VNHumanBodyPoseObservation
            ?: return@memScoped null
        val groupErrorVar = alloc<ObjCObjectVar<NSError?>>()
        val allPoints = observation.recognizedPointsForGroupKey(
            groupKey = VNHumanBodyPoseObservationJointsGroupNameAll,
            error = groupErrorVar.ptr
        ) ?: run {
            println("IosPoseDetector: PixelBuffer recognizedPointsForGroupKey failed")
            return@memScoped null
        }
        val joints = HashMap<String, VisionJoint>(allPoints.size)
        for (entry in allPoints.entries) {
            val jointName = entry.key?.toString() ?: continue
            val point = entry.value as? VNRecognizedPoint ?: continue
            point.location.useContents {
                joints[jointName] = VisionJoint(x = this.x.toFloat(), y = this.y.toFloat(), confidence = point.confidence)
            }
        }
        joints
    }

    companion object {
        /**
         * Canonical `BodyPart` → Apple Vision joint-name constant.
         * Vision also exposes `neck` and `root`, which are not part of COCO-17 and are discarded.
         */
        internal val JOINT_NAME_BY_BODY_PART: Map<BodyPart, String?> = mapOf(
            BodyPart.NOSE to VNHumanBodyPoseObservationJointNameNose,
            BodyPart.LEFT_EYE to VNHumanBodyPoseObservationJointNameLeftEye,
            BodyPart.RIGHT_EYE to VNHumanBodyPoseObservationJointNameRightEye,
            BodyPart.LEFT_EAR to VNHumanBodyPoseObservationJointNameLeftEar,
            BodyPart.RIGHT_EAR to VNHumanBodyPoseObservationJointNameRightEar,
            BodyPart.LEFT_SHOULDER to VNHumanBodyPoseObservationJointNameLeftShoulder,
            BodyPart.RIGHT_SHOULDER to VNHumanBodyPoseObservationJointNameRightShoulder,
            BodyPart.LEFT_ELBOW to VNHumanBodyPoseObservationJointNameLeftElbow,
            BodyPart.RIGHT_ELBOW to VNHumanBodyPoseObservationJointNameRightElbow,
            BodyPart.LEFT_WRIST to VNHumanBodyPoseObservationJointNameLeftWrist,
            BodyPart.RIGHT_WRIST to VNHumanBodyPoseObservationJointNameRightWrist,
            BodyPart.LEFT_HIP to VNHumanBodyPoseObservationJointNameLeftHip,
            BodyPart.RIGHT_HIP to VNHumanBodyPoseObservationJointNameRightHip,
            BodyPart.LEFT_KNEE to VNHumanBodyPoseObservationJointNameLeftKnee,
            BodyPart.RIGHT_KNEE to VNHumanBodyPoseObservationJointNameRightKnee,
            BodyPart.LEFT_ANKLE to VNHumanBodyPoseObservationJointNameLeftAnkle,
            BodyPart.RIGHT_ANKLE to VNHumanBodyPoseObservationJointNameRightAnkle
        )

        private val VISION_JOINT_NAMES: List<String> = JOINT_NAME_BY_BODY_PART.values.filterNotNull()

        /**
         * Pure mapping function: Apple Vision joints (keyed by joint-name constant, normalized,
         * bottom-left origin) → canonical COCO-17 [PoseResult] (normalized, top-left origin).
         *
         * - Applies the y-flip `y_canonical = 1 - y_vision`.
         * - Missing joints (absent from [visionJoints]) become `Keypoint(part, 0f, 0f, 0f)`,
         *   so the result always has 17 keypoints in index order.
         * - The overall [PoseResult.score] is the mean per-joint confidence.
         *
         * Extracted for unit testing without a live Vision call (design §13.2).
         */
        internal fun mapVisionJointsToPose(visionJoints: Map<String, VisionJoint>): PoseResult {
            var totalConfidence = 0f
            val keypoints = ArrayList<Keypoint>(BodyPart.entries.size)

            for (bodyPart in BodyPart.entries) {
                val jointName = JOINT_NAME_BY_BODY_PART[bodyPart]
                val joint = jointName?.let { visionJoints[it] }
                val keypoint = if (joint != null) {
                    Keypoint(
                        bodyPart = bodyPart,
                        x = joint.x,
                        y = 1f - joint.y, // Vision is bottom-left/y-up; canonical is top-left/y-down.
                        confidence = joint.confidence
                    )
                } else {
                    Keypoint(bodyPart, 0f, 0f, 0f)
                }
                totalConfidence += keypoint.confidence
                keypoints.add(keypoint)
            }

            val score = if (keypoints.isNotEmpty()) totalConfidence / keypoints.size else 0f
            return PoseResult(keypoints = keypoints, score = score)
        }
    }
}
