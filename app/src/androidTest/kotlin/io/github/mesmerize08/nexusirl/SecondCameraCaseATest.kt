package io.github.mesmerize08.nexusirl

import android.Manifest
import android.app.Instrumentation
import android.graphics.Bitmap
import android.hardware.camera2.CameraManager
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import io.github.mesmerize08.nexusirl.media.mux.nal.getNalUnits
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.EncoderCapabilities
import io.github.mesmerize08.nexusirl.media.pipeline.InsetAlignment
import io.github.mesmerize08.nexusirl.media.pipeline.MediaSink
import io.github.mesmerize08.nexusirl.media.pipeline.Overlay
import io.github.mesmerize08.nexusirl.media.pipeline.SceneSwitchTransitionKind
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.media.pipeline.VideoPipeline
import io.github.mesmerize08.nexusirl.media.pipeline.VideoSourceWidgetSpec
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestVideoCodec
import io.github.mesmerize08.nexusirl.transport.rtmp.RtmpMetadata
import io.github.mesmerize08.nexusirl.transport.rtmp.RtmpStream
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpIngestMedia
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServer
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerSettings
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Emulator proof for Case A (emulator camera as a "Video source" inset over an RTMP test pattern)
 * verified on the decoded outgoing RTMP stream, plus 20 scene switches checking that camera,
 * texture and thread counts return to baseline.
 */
@RunWith(AndroidJUnit4::class)
class SecondCameraCaseATest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cleanups = ArrayList<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { runCatching { it() } }
        cleanups.clear()
    }

    private fun grantCameraPermission() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
    }

    private fun firstCameraId(): String {
        val ids = context.getSystemService(CameraManager::class.java).cameraIdList
        assumeTrue("No camera available on device", ids.isNotEmpty())
        return ids.first()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun countThreads(exactName: String): Int = Thread.getAllStackTraces().keys.count { it.name == exactName }

    private fun emit(line: String) {
        Log.i(TAG, line)
        instrumentation.sendStatus(
            1,
            Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$line\n") },
        )
    }

    private fun VideoPipeline.snapshot(): Bitmap? {
        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        takeSnapshot {
            result = it
            latch.countDown()
        }
        return if (latch.await(3, TimeUnit.SECONDS)) result else null
    }

    @Test
    fun caseACameraInsetOverRtmpTestPatternAppearsInOutgoingStream() {
        grantCameraPermission()
        val cameraId = firstCameraId()

        // 1. Start a local RTMP ingest server feeding an IngestSource.
        val ingestPort = freePort()
        val ingestKey = "pattern-in"
        val ingestStreamId = UUID.randomUUID()
        val ingestSource = IngestSource(
            name = "TestPattern",
            latencyNanos = 250_000_000L,
            softwareDecoding = false,
            outputChannels = 2,
            onEnded = { Log.w(TAG, "IngestSource ended: $it") },
        )
        cleanups += { ingestSource.close() }

        val ingestServer = RtmpServer(
            RtmpServerSettings(ingestPort, listOf(RtmpServerStream(ingestStreamId, "Pattern", ingestKey, 250))),
            object : RtmpServerListener {
                override fun onPublishStart(streamId: UUID) = Unit
                override fun onPublishStop(streamId: UUID, reason: String) = Unit
                override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                    when (media) {
                        is RtmpIngestMedia.VideoConfig ->
                            ingestSource.setVideoConfig(IngestVideoCodec.H264, media.config)
                        is RtmpIngestMedia.VideoFrame ->
                            ingestSource.addVideo(
                                media.isKeyFrame,
                                media.ptsMs * 1_000_000L,
                                media.dtsMs * 1_000_000L,
                                media.data,
                            )
                        else -> Unit
                    }
                }
            },
            { _, _ -> true },
        ).also {
            it.start()
            cleanups += { it.stop() }
        }

        // 2. Encode a vivid magenta H.264 test pattern (Y=105, U=212, V=234 -> RGB ~(255, 0, 255))
        //    and publish it in real time over RTMP to the ingest server.
        val patternFrames = encodeSolidH264(WIDTH, HEIGHT, FPS, totalFrames = 180, yVal = 105, uVal = 212, vVal = 234)
        val publishStopped = AtomicBoolean(false)
        val publisherConnected = CountDownLatch(1)
        val patternExecutor = SerialExecutor.create("rtmp-pattern-pub")
        val patternPublisher = RtmpStream(
            url = "rtmp://127.0.0.1:$ingestPort/live/$ingestKey",
            executor = patternExecutor,
            clock = HostClock.system,
            listener = object : RtmpStream.Listener {
                override fun onStatus(code: String) = Unit
                override fun onConnected() = publisherConnected.countDown()
            },
        )
        patternPublisher.setMetadata(
            RtmpMetadata(
                width = WIDTH,
                height = HEIGHT,
                frameRate = FPS.toDouble(),
                isHevc = false,
                videoBitrate = 800_000L,
                audioBitrate = null,
                audioSampleRate = null,
            ),
        )
        cleanups += {
            publishStopped.set(true)
            patternPublisher.disconnect()
            patternExecutor.shutdown()
        }
        patternPublisher.connect()
        assertTrue("Pattern RTMP publisher did not connect", publisherConnected.await(10, TimeUnit.SECONDS))
        patternPublisher.setVideoConfig(MpegTsVideoConfig.Avc(patternFrames.sps, patternFrames.pps))

        val publisherThread = Thread({
            val startNanos = System.nanoTime()
            var index = 0
            while (!publishStopped.get()) {
                val frame = patternFrames.units[index % patternFrames.units.size]
                val ptsSeconds = index.toDouble() / FPS
                val targetNanos = startNanos + (ptsSeconds * 1e9).toLong()
                val sleepMs = (targetNanos - System.nanoTime()) / 1_000_000L
                if (sleepMs > 0) {
                    runCatching { Thread.sleep(sleepMs) }
                }
                if (publishStopped.get()) break
                patternPublisher.writeVideo(
                    frame.annexB,
                    MediaTime.fromSeconds(ptsSeconds),
                    null,
                    frame.isKeyFrame,
                )
                index++
            }
        }, "test-pattern-rtmp-publisher").apply { start() }
        cleanups += {
            publishStopped.set(true)
            publisherThread.join(2_000)
        }

        // 3. Start VideoPipeline in Case A: RTMP test pattern as main + emulator camera as inset
        //    in the bottom-right corner (size 40%, x 2%, y 2%).
        val pipelineSettings = VideoEncoderSettings(WIDTH, HEIGHT, FPS, 1_000_000)
        val insetSpec = VideoSourceWidgetSpec(
            overlayId = "videosource:case-a",
            cameraId = cameraId,
            isFront = false,
            xPercent = 2.0,
            yPercent = 2.0,
            sizePercent = 40.0,
            alignment = InsetAlignment.BOTTOM_RIGHT,
        )
        val insetNotes = CopyOnWriteArrayList<String>()
        val pipeline = VideoPipeline(
            context,
            pipelineSettings,
            onError = { Log.w(TAG, "Pipeline error: $it") },
            onInsetStatus = { it?.let { insetNotes += it } },
        ).also {
            it.sceneSwitchTransition = SceneSwitchTransitionKind.FREEZE
            cleanups += { it.stop() }
        }
        pipeline.updateSceneSources(
            source = ingestSource,
            keepCameraReleased = true,
            videoSourceWidgets = listOf(insetSpec),
        )
        pipeline.start()
        pipeline.setOverlays(listOf(Overlay(insetSpec.overlayId, null, 0f, 0f, 0f, 0f)))

        assertTrue("RTMP test pattern never rendered", waitUntil(12_000) { ingestSource.hasVideo })
        assertTrue("Inset camera never became active", waitUntil(10_000) { pipeline.activeInsetCameraCount == 1 })
        // Let both the RTMP test pattern and the emulator camera produce several composited frames.
        Thread.sleep(1_200)

        // 4. Stream the composited pipeline output over real RTMP to an outgoing receiver and
        //    collect the received H.264 stream.
        val outPort = freePort()
        val outKey = "composited-out"
        val receivedAvcC = CopyOnWriteArrayList<ByteArray>()
        val receivedFrames = CopyOnWriteArrayList<ReceivedFrame>()
        val outServer = RtmpServer(
            RtmpServerSettings(outPort, listOf(RtmpServerStream(UUID.randomUUID(), "Out", outKey, 500))),
            object : RtmpServerListener {
                override fun onPublishStart(streamId: UUID) = Unit
                override fun onPublishStop(streamId: UUID, reason: String) = Unit
                override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                    when (media) {
                        is RtmpIngestMedia.VideoConfig -> receivedAvcC += media.config
                        is RtmpIngestMedia.VideoFrame -> receivedFrames += ReceivedFrame(
                            isKeyFrame = media.isKeyFrame,
                            ptsNanos = media.ptsMs * 1_000_000L,
                            lengthPrefixedData = media.data,
                        )
                        else -> Unit
                    }
                }
            },
            { _, _ -> true },
        ).also {
            it.start()
            cleanups += { it.stop() }
        }

        val outConnected = CountDownLatch(1)
        val outExecutor = SerialExecutor.create("rtmp-out-pub")
        val outStream = RtmpStream(
            url = "rtmp://127.0.0.1:$outPort/live/$outKey",
            executor = outExecutor,
            clock = HostClock.system,
            listener = object : RtmpStream.Listener {
                override fun onStatus(code: String) = Unit
                override fun onConnected() = outConnected.countDown()
            },
        )
        outStream.setMetadata(
            RtmpMetadata(
                width = WIDTH,
                height = HEIGHT,
                frameRate = FPS.toDouble(),
                isHevc = false,
                videoBitrate = 1_000_000L,
                audioBitrate = null,
                audioSampleRate = null,
            ),
        )
        cleanups += {
            outStream.disconnect()
            outExecutor.shutdown()
        }
        outStream.connect()
        assertTrue("Outgoing RTMP did not connect", outConnected.await(10, TimeUnit.SECONDS))

        val encoder = checkNotNull(
            pipeline.startEncoder(
                pipelineSettings,
                object : MediaSink {
                    override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit
                    override fun setVideoConfig(config: MpegTsVideoConfig) = outStream.setVideoConfig(config)
                    override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit
                    override fun writeVideo(
                        accessUnit: ByteArray,
                        presentationTimeStamp: MediaTime,
                        decodeTimeStamp: MediaTime?,
                        isSync: Boolean,
                    ) = outStream.writeVideo(accessUnit, presentationTimeStamp, decodeTimeStamp, isSync)
                },
            ),
        ) { "Could not start outgoing video encoder" }
        cleanups += { pipeline.stopEncoder(encoder) }

        assertTrue(
            "Outgoing RTMP receiver did not get enough frames (got ${receivedFrames.size})",
            waitUntil(12_000) {
                receivedAvcC.isNotEmpty() &&
                    receivedFrames.any { it.isKeyFrame } &&
                    receivedFrames.size >= 35
            },
        )
        pipeline.stopEncoder(encoder)
        outStream.disconnect()

        // Verify outgoing frame PTS monotonicity.
        val framesSnapshot = receivedFrames.toList()
        for (i in 1 until framesSnapshot.size) {
            assertTrue(
                "Outgoing PTS went backwards at $i: ${framesSnapshot[i - 1].ptsNanos} -> ${framesSnapshot[i].ptsNanos}",
                framesSnapshot[i].ptsNanos >= framesSnapshot[i - 1].ptsNanos,
            )
        }

        // 5. Independently decode the outgoing RTMP H.264 frames and verify pixel regions.
        val decoded = decodeLastFrameToRgb(receivedAvcC.last(), framesSnapshot)
        assertNotNull("Failed to decode outgoing RTMP stream", decoded)
        val frame = decoded!!
        assertEquals(WIDTH, frame.width)
        assertEquals(HEIGHT, frame.height)

        // Background (top-left): vivid magenta RTMP test pattern.
        val bg = frame.regionStats(40, 280, 40, 160)
        // Left of bottom-right inset: still vivid magenta (inset not stretched horizontally).
        val leftOfInset = frame.regionStats(140, 310, 230, 330)
        // Above bottom-right inset: still vivid magenta (inset not stretched vertically).
        val aboveInset = frame.regionStats(470, 600, 50, 160)
        // Inside bottom-right inset (40% size on 640x360, x=2%, y=2%): even for an unstretched
        // portrait 9:16 sensor (81x144 -> x:546..627, y:209..353), x:556..618, y:222..340 lies
        // strictly inside the inset with margin on every side.
        val inset = frame.regionStats(556, 618, 222, 340)

        emit(
            String.format(
                Locale.US,
                "CASE_A_PROOF frames=%d bg=%s left=%s above=%s inset=%s notes=%s",
                framesSnapshot.size,
                bg.describe(),
                leftOfInset.describe(),
                aboveInset.describe(),
                inset.describe(),
                insetNotes,
            ),
        )

        assertTrue("Background is not RTMP magenta test pattern: ${bg.describe()}", bg.isMagenta())
        assertTrue("Left of inset is not RTMP magenta: ${leftOfInset.describe()}", leftOfInset.isMagenta())
        assertTrue("Above inset is not RTMP magenta: ${aboveInset.describe()}", aboveInset.isMagenta())
        assertTrue(
            "Inset region does not show emulator camera (still magenta or black): ${inset.describe()}",
            !inset.isMagenta() && inset.avgLuma > 0.08 && inset.nonMagentaShare > 0.85,
        )

        // Keep references alive until end.
        ingestServer.stop()
        outServer.stop()
    }

    @Test
    fun twentySceneSwitchesLeaveCameraTextureAndThreadCountsClean() {
        grantCameraPermission()
        val cameraId = firstCameraId()
        assertTrue("camera-inset thread existed before test", waitUntil(3_000) { countThreads("camera-inset") == 0 })
        val baselineCameraThreads = countThreads("camera")
        val baselineGlThreads = countThreads("video-gl")

        val pipeline = VideoPipeline(context, VideoEncoderSettings(WIDTH, HEIGHT, FPS, 1_000_000))
        pipeline.sceneSwitchTransition = SceneSwitchTransitionKind.FREEZE
        cleanups += { pipeline.stop() }
        pipeline.start(cameraId)
        assertTrue("Initial camera frame never arrived", waitUntil(10_000) { pipeline.snapshot() != null })

        assertEquals(0, pipeline.activeInsetCameraCount)
        assertEquals(0, pipeline.activeInsetTextureCount)
        assertEquals(0, countThreads("camera-inset"))

        val insetSpec = VideoSourceWidgetSpec(
            overlayId = "videosource:switch-test",
            cameraId = cameraId,
            alignment = InsetAlignment.BOTTOM_RIGHT,
            sizePercent = 35.0,
        )
        val insetOverlay = listOf(Overlay(insetSpec.overlayId, null, 0f, 0f, 0f, 0f))

        // 20 rapid scene switches across Case A (None + inset), Main only, Same-camera inset, and None.
        repeat(20) { step ->
            when (step % 4) {
                0 -> {
                    // Case A: main held off (None/RTMP), emulator camera as inset.
                    pipeline.setOverlays(insetOverlay)
                    pipeline.updateSceneSources(null, keepCameraReleased = true, videoSourceWidgets = listOf(insetSpec))
                }
                1 -> {
                    // Main camera only (no inset).
                    pipeline.setOverlays(emptyList())
                    pipeline.updateSceneSources(
                        null,
                        cameraIdWhenNull = cameraId,
                        keepCameraReleased = false,
                        videoSourceWidgets = emptyList(),
                    )
                }
                2 -> {
                    // Same camera as main + inset (must draw same texture twice, zero second open).
                    pipeline.setOverlays(insetOverlay)
                    pipeline.updateSceneSources(
                        null,
                        cameraIdWhenNull = cameraId,
                        keepCameraReleased = false,
                        videoSourceWidgets = listOf(insetSpec),
                    )
                }
                3 -> {
                    // Scene with no camera and no inset.
                    pipeline.setOverlays(emptyList())
                    pipeline.updateSceneSources(null, keepCameraReleased = true, videoSourceWidgets = emptyList())
                }
            }
            Thread.sleep(150)
        }

        // End on Main camera only (no inset) and verify inset camera, texture and thread counts return to 0,
        // AND that fresh main camera frames resume cleanly (not black or stuck on a stale timestamp).
        pipeline.setOverlays(emptyList())
        pipeline.updateSceneSources(null, cameraIdWhenNull = cameraId, keepCameraReleased = false, videoSourceWidgets = emptyList())
        assertTrue(
            "Inset camera did not close after 20 switches",
            waitUntil(6_000) { pipeline.activeInsetCameraCount == 0 && pipeline.activeInsetTextureCount == 0 },
        )
        assertTrue("camera-inset thread leaked after 20 switches", waitUntil(6_000) { countThreads("camera-inset") == 0 })
        var finalMainLuma = 0.0
        assertTrue(
            "Main camera did not deliver fresh frames after 20 switches (luma=$finalMainLuma)",
            waitUntil(6_000) {
                val bmp = pipeline.snapshot() ?: return@waitUntil false
                try {
                    var sum = 0.0
                    var count = 0
                    for (y in 0 until bmp.height step 8) {
                        for (x in 0 until bmp.width step 8) {
                            val px = bmp.getPixel(x, y)
                            sum += (
                                0.299 * ((px ushr 16) and 0xFF) +
                                    0.587 * ((px ushr 8) and 0xFF) +
                                    0.114 * (px and 0xFF)
                                ) / 255.0
                            count++
                        }
                    }
                    finalMainLuma = if (count == 0) 0.0 else sum / count
                    finalMainLuma > 0.08
                } finally {
                    bmp.recycle()
                }
            },
        )

        // Stop pipeline and verify all camera and GL threads return strictly to baseline.
        pipeline.stop()
        assertTrue(
            "Threads did not return to baseline after stop",
            waitUntil(6_000) {
                countThreads("camera") <= baselineCameraThreads &&
                    countThreads("camera-inset") == 0 &&
                    countThreads("camera-probe") == 0 &&
                    countThreads("video-gl") <= baselineGlThreads
            },
        )
        emit(
            String.format(
                Locale.US,
                "SWITCH_20_PROOF finalMainLuma=%.3f insetCameras=%d insetTextures=%d " +
                    "cameraThreads=%d (baseline=%d) insetThreads=%d probeThreads=%d glThreads=%d (baseline=%d)",
                finalMainLuma,
                pipeline.activeInsetCameraCount,
                pipeline.activeInsetTextureCount,
                countThreads("camera"),
                baselineCameraThreads,
                countThreads("camera-inset"),
                countThreads("camera-probe"),
                countThreads("video-gl"),
                baselineGlThreads,
            ),
        )
    }

    // --- Minimal H.264 test-pattern encoder & outgoing-stream decoder helpers ---

    private class EncodedUnit(val isKeyFrame: Boolean, val annexB: ByteArray)
    private class EncodedPattern(val sps: ByteArray, val pps: ByteArray, val units: List<EncodedUnit>)
    private class ReceivedFrame(val isKeyFrame: Boolean, val ptsNanos: Long, val lengthPrefixedData: ByteArray)

    private class RegionStats(val avgR: Double, val avgG: Double, val avgB: Double, val avgLuma: Double, val nonMagentaShare: Double) {
        fun isMagenta(): Boolean = avgR > 160.0 && avgG < 90.0 && avgB > 160.0

        fun describe(): String = String.format(
            Locale.US,
            "RGB=(%.0f,%.0f,%.0f) luma=%.3f nonMag=%.2f",
            avgR,
            avgG,
            avgB,
            avgLuma,
            nonMagentaShare,
        )
    }

    private class RgbFrame(val width: Int, val height: Int, val rgb: IntArray) {
        fun regionStats(fromX: Int, toX: Int, fromY: Int, toY: Int): RegionStats {
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            var nonMag = 0
            var count = 0
            for (y in fromY.coerceAtLeast(0) until toY.coerceAtMost(height) step 2) {
                for (x in fromX.coerceAtLeast(0) until toX.coerceAtMost(width) step 2) {
                    val p = rgb[y * width + x]
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    sumR += r
                    sumG += g
                    sumB += b
                    if (!(r > 150 && g < 95 && b > 150)) {
                        nonMag++
                    }
                    count++
                }
            }
            if (count == 0) return RegionStats(0.0, 0.0, 0.0, 0.0, 0.0)
            val r = sumR / count
            val g = sumG / count
            val b = sumB / count
            val luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
            return RegionStats(r, g, b, luma, nonMag.toDouble() / count)
        }
    }

    private fun encodeSolidH264(width: Int, height: Int, fps: Int, totalFrames: Int, yVal: Int, uVal: Int, vVal: Int): EncodedPattern {
        val codecInfo = checkNotNull(EncoderCapabilities.best(MediaFormat.MIMETYPE_VIDEO_AVC)) { "No AVC encoder" }
        val encoder = MediaCodec.createByCodecName(codecInfo.name)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 800_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        var csdBytes: ByteArray? = null
        val units = ArrayList<EncodedUnit>()
        val info = MediaCodec.BufferInfo()
        var queued = 0
        var done = false
        val deadline = System.nanoTime() + 30_000_000_000L
        try {
            while (!done) {
                check(System.nanoTime() < deadline) { "Pattern encoder timed out" }
                if (queued <= totalFrames) {
                    val idx = encoder.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val ptsUs = queued * 1_000_000L / fps
                        if (queued == totalFrames) {
                            encoder.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            fillSolidYuv(encoder.getInputImage(idx)!!, yVal, uVal, vVal)
                            encoder.queueInputBuffer(idx, 0, width * height * 3 / 2, ptsUs, 0)
                        }
                        queued++
                    }
                }
                val outIdx = encoder.dequeueOutputBuffer(info, 5_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = ByteArrayOutputStream()
                    for (key in listOf("csd-0", "csd-1")) {
                        val buf = encoder.outputFormat.getByteBuffer(key) ?: continue
                        val dup = buf.duplicate()
                        out.write(ByteArray(dup.remaining()).also { dup.get(it) })
                    }
                    csdBytes = out.toByteArray()
                } else if (outIdx >= 0) {
                    val buf = encoder.getOutputBuffer(outIdx)!!
                    buf.position(info.offset)
                    val bytes = ByteArray(info.size).also { buf.get(it) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        csdBytes = csdBytes ?: bytes
                    } else if (bytes.isNotEmpty()) {
                        units += EncodedUnit(
                            isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                            annexB = bytes,
                        )
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        } finally {
            encoder.stop()
            encoder.release()
        }
        val csd = checkNotNull(csdBytes) { "No SPS/PPS from encoder" }
        val nals = getNalUnits(csd).map { csd.copyOfRange(it.dataOffset(), it.dataOffset() + it.dataLength) }
        val sps = nals.first { (it[0].toInt() and 0x1F) == 7 }
        val pps = nals.first { (it[0].toInt() and 0x1F) == 8 }
        return EncodedPattern(sps, pps, units)
    }

    private fun fillSolidYuv(image: Image, yVal: Int, uVal: Int, vVal: Int) {
        val values = intArrayOf(yVal, uVal, vVal)
        for ((planeIdx, plane) in image.planes.withIndex()) {
            val sub = if (planeIdx == 0) 1 else 2
            val w = image.width / sub
            val h = image.height / sub
            val fill = values[planeIdx].toByte()
            val row = ByteArray(w) { fill }
            val buf = plane.buffer
            for (y in 0 until h) {
                if (plane.pixelStride == 1) {
                    buf.position(y * plane.rowStride)
                    buf.put(row)
                } else {
                    for (x in 0 until w) {
                        buf.put(y * plane.rowStride + x * plane.pixelStride, fill)
                    }
                }
            }
        }
    }

    private fun lengthPrefixedToAnnexB(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 16)
        var offset = 0
        while (offset + 4 <= data.size) {
            val len = ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
            offset += 4
            if (len <= 0 || offset + len > data.size) break
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, offset, len)
            offset += len
        }
        return out.toByteArray()
    }

    private fun decodeLastFrameToRgb(avcC: ByteArray, frames: List<ReceivedFrame>): RgbFrame? {
        val firstKey = frames.indexOfFirst { it.isKeyFrame }
        if (firstKey < 0) return null
        val avc = MpegTsVideoConfig.Avc.fromAvcC(avcC)
        val sps = avc.sequenceParameterSet ?: return null
        val pps = avc.pictureParameterSet ?: return null
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + pps))
        }
        decoder.configure(format, null, null, 0)
        decoder.start()
        var lastRgb: RgbFrame? = null
        val info = MediaCodec.BufferInfo()
        val toFeed = frames.subList(firstKey, frames.size)
        var fed = 0
        var eosQueued = false
        var done = false
        val deadline = System.nanoTime() + 15_000_000_000L
        try {
            while (!done && System.nanoTime() < deadline) {
                if (!eosQueued) {
                    val inIdx = decoder.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        if (fed < toFeed.size) {
                            val unit = lengthPrefixedToAnnexB(toFeed[fed].lengthPrefixedData)
                            val buf = decoder.getInputBuffer(inIdx)!!
                            buf.clear()
                            buf.put(unit)
                            decoder.queueInputBuffer(inIdx, 0, unit.size, toFeed[fed].ptsNanos / 1_000L, 0)
                            fed++
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        }
                    }
                }
                val outIdx = decoder.dequeueOutputBuffer(info, 5_000)
                if (outIdx >= 0) {
                    if (info.size > 0) {
                        decoder.getOutputImage(outIdx)?.use { img ->
                            lastRgb = yuvImageToRgb(img)
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        done = true
                    }
                }
            }
        } finally {
            decoder.stop()
            decoder.release()
        }
        return lastRgb
    }

    private fun yuvImageToRgb(image: Image): RgbFrame {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val rgb = IntArray(w * h)
        for (y in 0 until h) {
            val yRow = y * yPlane.rowStride
            val uvRow = (y / 2) * uPlane.rowStride
            val vvRow = (y / 2) * vPlane.rowStride
            for (x in 0 until w) {
                val yVal = (yBuf.get(yRow + x * yPlane.pixelStride).toInt() and 0xFF) - 16
                val uVal = (uBuf.get(uvRow + (x / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(vvRow + (x / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
                val c = yVal.coerceAtLeast(0) * 298
                val r = ((c + 409 * vVal + 128) shr 8).coerceIn(0, 255)
                val g = ((c - 100 * uVal - 208 * vVal + 128) shr 8).coerceIn(0, 255)
                val b = ((c + 516 * uVal + 128) shr 8).coerceIn(0, 255)
                rgb[y * w + x] = (r shl 16) or (g shl 8) or b
            }
        }
        return RgbFrame(w, h, rgb)
    }

    private companion object {
        const val TAG = "SecondCameraProof"
        const val WIDTH = 640
        const val HEIGHT = 360
        const val FPS = 25
    }
}
