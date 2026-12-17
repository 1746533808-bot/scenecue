package com.scenecue

import com.scenecue.domain.model.CameraIntrinsics as DomainCameraIntrinsics
import com.scenecue.domain.model.Pose
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.platform.ar.ObservationDumpMetadata
import com.scenecue.platform.ar.ObservationDumpRecorder
import com.scenecue.spatial.ar.ArCoreCoordinateMath
import com.scenecue.spatial.contract.CalibrationMetadata
import com.scenecue.spatial.contract.DepthAlignmentMetadata
import com.scenecue.spatial.contract.DepthBuffer
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.NoOpSpatialEngine
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.RgbFrameMetadata
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialObservationQuality
import com.scenecue.spatial.contract.SpatialSessionState
import com.scenecue.spatial.contract.SpatialTier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArCoreCoordinateMathTest {

    @Test
    fun arCoreIdentityCameraConvertsToCvAxes() {
        val q = ArCoreCoordinateMath.arToCvQuaternion(0f, 0f, 0f, 1f)
        // 180 degrees about X: [x,y,z,w] = [1,0,0,0]
        assertTrue(abs(q[0] - 1f) < 1e-5f)
        assertTrue(abs(q[1]) < 1e-5f)
        assertTrue(abs(q[2]) < 1e-5f)
        assertTrue(abs(q[3]) < 1e-5f)
        val forward = ArCoreCoordinateMath.rotateVectorByQuaternion(0f, 0f, 1f, q[0], q[1], q[2], q[3])
        // CV +Z forward maps to ARCore identity camera forward = world -Z
        assertTrue(abs(forward[0]) < 1e-5f)
        assertTrue(abs(forward[1]) < 1e-5f)
        assertTrue(abs(forward[2] + 1f) < 1e-5f)
        val down = ArCoreCoordinateMath.rotateVectorByQuaternion(0f, 1f, 0f, q[0], q[1], q[2], q[3])
        // CV +Y down maps to world -Y (up)
        assertTrue(abs(down[0]) < 1e-5f)
        assertTrue(abs(down[1] + 1f) < 1e-5f)
        assertTrue(abs(down[2]) < 1e-5f)
    }

    @Test
    fun arCoreArbitraryQuaternionConvertsWithSameForwardMapping() {
        // ARCore quaternion for +90deg about Y: camera looks -X in world; verify CV +Z maps accordingly.
        val s = kotlin.math.sqrt(0.5f)
        val qCv = ArCoreCoordinateMath.arToCvQuaternion(0f, s, 0f, s)
        val forward = ArCoreCoordinateMath.rotateVectorByQuaternion(0f, 0f, 1f, qCv[0], qCv[1], qCv[2], qCv[3])
        // AR camera local forward (0,0,-1) rotated by +90 about Y -> (-1,0,0)
        assertTrue(abs(forward[0] + 1f) < 1e-4f)
        assertTrue(abs(forward[1]) < 1e-4f)
        assertTrue(abs(forward[2]) < 1e-4f)
    }

    @Test
    fun depthResampleNearestScalesAndKeepsInvalidZeros() {
        val depth = shortArrayOf(
            1000, 0,
            0, 4000
        )
        val conf = byteArrayOf(10, 0, 0, 90)
        val resampled = ArCoreCoordinateMath.resampleDepthNearest(depth, 2, 2, conf, 4, 4)
        assertEquals(16, resampled.depthMm.size)
        // top-left quadrant -> 1000, top-right -> 0, bottom-left -> 0, bottom-right -> 4000
        assertEquals(1000.toShort(), resampled.depthMm[0])
        assertEquals(1000.toShort(), resampled.depthMm[1])
        assertEquals(0.toShort(), resampled.depthMm[2])
        assertEquals(0.toShort(), resampled.depthMm[3])
        assertEquals(0.toShort(), resampled.depthMm[12])
        assertEquals(4000.toShort(), resampled.depthMm[15])
        assertEquals(10.toByte(), resampled.confidence?.get(0))
        assertEquals(90.toByte(), resampled.confidence?.get(15))
    }
}

class SpatialContractAndDumpTest {

    @Test
    fun noOpSpatialEngineReportsNoOpAndTracksTrackingState() = runBlocking {
        val engine = NoOpSpatialEngine()
        engine.resetSession(
            SpatialCapabilities(
                tier = SpatialTier.UNSUPPORTED,
                arCoreInstalled = false,
                depthSupported = false,
                concurrentVideoSupported = false,
                reason = "no ARCore"
            )
        )
        val afterReset = engine.guidanceState.value
        assertEquals(GuidancePhase.INACTIVE, afterReset.phase)
        assertTrue(afterReset.degradeReason?.contains("2D mode only") == true)

        val frame = fakeObservation(
            frameId = 7L,
            tracking = TrackingStatus.TRACKING,
            depth = DepthBuffer(2, 2, shortArrayOf(1000, 0, 0, 2000), byteArrayOf(5, 0, 0, 90)),
            keyframe = byteArrayOf(1, 2, 3)
        )
        engine.onObservation(frame)
        assertEquals(TrackingStatus.TRACKING, engine.guidanceState.value.tracking)
    }

    @Test
    fun observationDumpRecorderWritesJsonlDepthConfidenceAndKeyframe() {
        val root = Files.createTempDirectory("scenecue_dump_test").toFile()
        try {
            val metadata = ObservationDumpMetadata(
                capabilities = SpatialCapabilities(
                    tier = SpatialTier.AR_DEPTH,
                    arCoreInstalled = true,
                    depthSupported = true,
                    concurrentVideoSupported = false,
                    reason = "test"
                ),
                cameraConfig = "640x480",
                intrinsicsSummary = "test-intrinsics",
                device = "TestDevice",
                android = "Android Test",
                notes = "unit-test"
            )
            val recorder = ObservationDumpRecorder(root, metadata)
            val depth = DepthBuffer(
                width = 2,
                height = 2,
                depthMm = shortArrayOf(1000, 0, 0, 4000),
                confidence = byteArrayOf(10, 0, 0, 90)
            )
            val frame = fakeObservation(
                frameId = 42L,
                tracking = TrackingStatus.TRACKING,
                depth = depth,
                keyframe = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            )
            recorder.enqueue(frame)
            val stats = recorder.finish()
            assertEquals(1, stats.totalFrames)
            assertEquals(1, stats.depthFrames)
            assertEquals(1, stats.keyframeFrames)
            assertFalse(stats.truncated)

            val sessionJson = File(recorder.directory, "session.json").readText()
            assertTrue(sessionJson.contains("\"tier\":\"AR_DEPTH\""))
            assertTrue(sessionJson.contains("\"frames\":1"))

            val lines = File(recorder.directory, "frames.jsonl").readLines()
            assertEquals(1, lines.size)
            assertTrue(lines[0].contains("\"frameId\":42"))
            assertTrue(lines[0].contains("\"tracking\":\"TRACKING\""))
            assertTrue(lines[0].contains("\"depth\":{\"width\":2"))
            assertTrue(lines[0].contains("\"keyframeFile\":\"keyframes/42.jpg\""))
            assertTrue(lines[0].contains("\"sessionState\":\"RUNNING\""))
            assertTrue(lines[0].contains("\"lensProfileId\":\"test-lens\""))
            assertTrue(lines[0].contains("\"depthAlignment\":{"))
            assertTrue(lines[0].contains("\"calibrationVersion\":\"arcore-pinhole-cv-v1\""))
            assertTrue(lines[0].contains("\"quality\":{"))
            assertTrue(lines[0].contains("\"timestampsAligned\":true"))

            val depthBytes = File(recorder.directory, "depth/42.bin").readBytes()
            val shorts = ByteBuffer.wrap(depthBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            assertEquals(1000.toShort(), shorts.get(0))
            assertEquals(0.toShort(), shorts.get(1))
            assertEquals(0.toShort(), shorts.get(2))
            assertEquals(4000.toShort(), shorts.get(3))
            assertArrayEquals(byteArrayOf(10, 0, 0, 90), File(recorder.directory, "confidence/42.bin").readBytes())
            assertArrayEquals(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                File(recorder.directory, "keyframes/42.jpg").readBytes()
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun depthBufferAndObservationFrameAreDefensivelyImmutable() {
        val sourceDepth = shortArrayOf(1000, 0, 0, 2000)
        val sourceConf = byteArrayOf(10, 0, 0, 90)
        val depth = DepthBuffer(2, 2, sourceDepth, sourceConf)
        sourceDepth[0] = 77
        sourceConf[0] = 5
        assertEquals(1000.toShort(), depth.depthAt(0))
        assertEquals(10, depth.confidenceAt(0))
        val exported = depth.copyDepthMm()
        exported[1] = 123
        assertEquals(0.toShort(), depth.depthAt(1))
        val exportedConf = depth.copyConfidence()
        exportedConf?.set(1, 99)
        assertEquals(0, depth.confidenceAt(1))

        val sourceKeyframe = byteArrayOf(1, 2, 3)
        val sourceSubjects = mutableListOf(
            ObservedSubject2D("s1", "person", NormalizedBox(0.1f, 0.1f, 0.5f, 0.8f), 0.9f)
        )
        val frame = SpatialObservationFrame(
            frameId = 7L,
            timestampNs = 123456789L,
            tracking = TrackingStatus.TRACKING,
            cameraPose = Pose(1f, 2f, 3f, 0f, 0f, 0f, 1f),
            intrinsics = DomainCameraIntrinsics(400f, 400f, 320f, 240f, 640, 480),
            depth = depth,
            planes = emptyList(),
            subjects2D = sourceSubjects,
            keyframeRgbJpeg = sourceKeyframe,
            rgb = RgbFrameMetadata(
                width = 640,
                height = 480,
                lensProfileId = "test-lens",
                timestampNs = 111L
            ),
            depthAlignment = DepthAlignmentMetadata(
                mode = "RESAMPLED_NEAREST_TO_RGB",
                sourceWidth = 2,
                sourceHeight = 2,
                targetWidth = 640,
                targetHeight = 480,
                timestampNs = 112L,
                confidenceTimestampNs = 113L,
                alignedToRgb = true,
                timestampDeltaFromRgbMs = 1f
            ),
            calibration = CalibrationMetadata(),
            sessionState = SpatialSessionState.RUNNING,
            quality = SpatialObservationQuality(
                tracking = TrackingStatus.TRACKING,
                sessionState = SpatialSessionState.RUNNING,
                rgbAvailable = true,
                depthAvailable = true,
                depthValidRatio = 0.5f,
                depthConfidenceMean = 0.4f,
                depthConfidenceHighRatio = 0.25f,
                rgbDepthTimestampDeltaMs = 1f,
                timestampsAligned = true,
                depthToRgbAligned = true
            )
        )
        sourceKeyframe[0] = 9
        sourceSubjects.clear()
        val firstRead = frame.keyframeRgbJpeg
        assertEquals(1.toByte(), firstRead?.get(0))
        firstRead?.set(1, 55)
        assertEquals(2.toByte(), frame.keyframeRgbJpeg?.get(1))
        assertEquals(1, frame.subjects2D.size)
        assertTrue(frame.planes.isEmpty())
        assertEquals("test-lens", frame.rgb?.lensProfileId)
        assertEquals(SpatialSessionState.RUNNING, frame.sessionState)
        assertEquals(true, frame.quality?.timestampsAligned)
        assertEquals("RESAMPLED_NEAREST_TO_RGB", frame.depthAlignment?.mode)

        // Unmodifiable list guard
        var listRejected = false
        try {
            @Suppress("UNCHECKED_CAST")
            (frame.subjects2D as MutableList<ObservedSubject2D>).clear()
        } catch (_: UnsupportedOperationException) {
            listRejected = true
        }
        assertTrue(listRejected)
        assertEquals(1, frame.subjects2D.size)
    }

    private fun fakeObservation(
        frameId: Long,
        tracking: TrackingStatus,
        depth: DepthBuffer?,
        keyframe: ByteArray?
    ): SpatialObservationFrame = SpatialObservationFrame(
        frameId = frameId,
        timestampNs = 123456789L,
        tracking = tracking,
        cameraPose = Pose(1f, 2f, 3f, 0f, 0f, 0f, 1f),
        intrinsics = DomainCameraIntrinsics(400f, 400f, 320f, 240f, 640, 480),
        depth = depth,
        planes = emptyList(),
        imu = null,
        subjects2D = emptyList(),
        keyframeRgbJpeg = keyframe,
        rgb = RgbFrameMetadata(640, 480, lensProfileId = "test-lens", timestampNs = 111L),
        depthAlignment = DepthAlignmentMetadata(
            mode = "RESAMPLED_NEAREST_TO_RGB",
            sourceWidth = 2,
            sourceHeight = 2,
            targetWidth = 640,
            targetHeight = 480,
            timestampNs = 112L,
            confidenceTimestampNs = 113L,
            alignedToRgb = true,
            timestampDeltaFromRgbMs = 1f
        ),
        calibration = CalibrationMetadata(),
        sessionState = SpatialSessionState.RUNNING,
        quality = SpatialObservationQuality(
            tracking = tracking,
            sessionState = SpatialSessionState.RUNNING,
            rgbAvailable = true,
            depthAvailable = depth != null,
            depthValidRatio = 0.5f,
            depthConfidenceMean = 0.4f,
            depthConfidenceHighRatio = 0.25f,
            rgbDepthTimestampDeltaMs = 1f,
            timestampsAligned = true,
            depthToRgbAligned = depth != null
        )
    )
}
