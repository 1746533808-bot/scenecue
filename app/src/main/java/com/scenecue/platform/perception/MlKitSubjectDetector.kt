package com.scenecue.platform.perception

import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import com.scenecue.domain.perception.Subject2DTracker
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ObservedSubject2D
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * On-device ML Kit Pose Detection adapter: converts a JPEG keyframe into person boxes
 * (ObservedSubject2D) and assigns stable IDs with [Subject2DTracker]. Runs fully offline
 * with the bundled base pose model; failures degrade to an empty list (non-fatal).
 */
class MlKitSubjectDetector(
    private val tracker: Subject2DTracker = Subject2DTracker()
) {
    private val detector: PoseDetector by lazy {
        val options = PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.SINGLE_IMAGE_MODE)
            .build()
        PoseDetection.getClient(options)
    }

    suspend fun detect(jpeg: ByteArray): List<ObservedSubject2D> {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
            ?: return emptyList()
        return suspendCancellableCoroutine { cont ->
            val input = InputImage.fromBitmap(bitmap, 0)
            detector.process(input)
                .addOnSuccessListener { pose ->
                    if (cont.isActive) {
                        val boxes = mapPose(pose, bitmap.width, bitmap.height)
                        cont.resume(tracker.update(boxes))
                    }
                    runCatching { bitmap.recycle() }
                }
                .addOnFailureListener {
                    if (cont.isActive) {
                        cont.resume(tracker.update(emptyList()))
                    }
                    runCatching { bitmap.recycle() }
                }
        }
    }

    private fun mapPose(pose: Pose, bitmapWidth: Int, bitmapHeight: Int): List<ObservedSubject2D> {
        val landmarks = pose.allPoseLandmarks
        if (landmarks.isEmpty()) return emptyList()
        val valid = landmarks.filter { landmark ->
            landmark.inFrameLikelihood >= MIN_LANDMARK_PROBABILITY &&
                landmark.position.x >= 0f && landmark.position.y >= 0f
        }
        if (valid.size < MIN_VALID_LANDMARKS) return emptyList()
        val width = bitmapWidth.toFloat().coerceAtLeast(1f)
        val height = bitmapHeight.toFloat().coerceAtLeast(1f)
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var probSum = 0f
        for (landmark in valid) {
            val nx = (landmark.position.x / width).coerceIn(0f, 1f)
            val ny = (landmark.position.y / height).coerceIn(0f, 1f)
            if (nx < minX) minX = nx
            if (ny < minY) minY = ny
            if (nx > maxX) maxX = nx
            if (ny > maxY) maxY = ny
            probSum += landmark.inFrameLikelihood
        }
        if (maxX - minX < MIN_BOX_SIZE && maxY - minY < MIN_BOX_SIZE) return emptyList()
        // Slightly expand the landmark hull to approximate the body/head box.
        val padX = ((maxX - minX) * 0.06f).coerceAtLeast(0.01f)
        val padY = ((maxY - minY) * 0.08f).coerceAtLeast(0.015f)
        val box = NormalizedBox(
            left = (minX - padX).coerceIn(0f, 1f),
            top = (minY - padY).coerceIn(0f, 1f),
            right = (maxX + padX).coerceIn(0f, 1f),
            bottom = (maxY + padY).coerceIn(0f, 1f)
        )
        val confidence = (probSum / valid.size).coerceIn(0f, 1f)
        return listOf(
            ObservedSubject2D(
                subjectId = null,
                label = "person",
                box = box,
                confidence = confidence,
                isUserSelected = false
            )
        )
    }

    fun close() {
        runCatching { detector.close() }
    }

    companion object {
        private const val MIN_LANDMARK_PROBABILITY = 0.45f
        private const val MIN_VALID_LANDMARKS = 5
        private const val MIN_BOX_SIZE = 0.03f
    }
}
