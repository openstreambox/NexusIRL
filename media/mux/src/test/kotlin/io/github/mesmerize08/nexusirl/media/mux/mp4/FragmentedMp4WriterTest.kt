package io.github.mesmerize08.nexusirl.media.mux.mp4

import io.github.mesmerize08.nexusirl.media.mux.ByteReader
import io.github.mesmerize08.nexusirl.media.mux.testing.Ffmpeg
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FragmentedMp4WriterTest {
    private val aacConfig = MpegTsAudioConfig.aacLc(48_000, 2).encode()

    private fun openChannel(file: File): FileChannel = FileChannel.open(
        file.toPath(),
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE,
    )

    private fun decodeStrictly(file: File) {
        val (exit, log) = Ffmpeg.run(
            "ffmpeg", "-v", "error", "-xerror", "-i", file.path, "-f", "null", "-",
        )
        assertEquals(0, exit, "ffmpeg strict decode failed for ${file.name}:\n$log")
        assertTrue(log.isBlank(), "ffmpeg reported errors/warnings for ${file.name}:\n$log")
    }

    private fun decodePermissive(file: File): Pair<Int, String> = Ffmpeg.run("ffmpeg", "-v", "error", "-i", file.path, "-f", "null", "-")

    private data class ProbeInfo(val formatDurationSec: Double, val streams: Map<String, Pair<String, Int>>)

    private fun probe(file: File): ProbeInfo {
        val (durExit, durOut) = Ffmpeg.run(
            "ffprobe",
            "-v",
            "error",
            "-show_entries",
            "format=duration",
            "-of",
            "default=noprint_wrappers=1:nokey=1",
            file.path,
        )
        assertEquals(0, durExit, durOut)
        val duration = durOut.trim().toDouble()

        val (exit, out) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-count_frames",
            "-show_entries", "stream=codec_type,codec_name,nb_read_frames",
            "-of", "csv=p=0", file.path,
        )
        assertEquals(0, exit, out)
        val streams = LinkedHashMap<String, Pair<String, Int>>()
        for (line in out.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            val parts = line.split(',')
            if (parts.size >= 3) {
                val codecName = parts[0]
                val codecType = parts[1]
                val frames = parts.last().toIntOrNull() ?: 0
                streams[codecType] = codecName to frames
            }
        }
        return ProbeInfo(duration, streams)
    }

    /** Generates H.264 or HEVC elementary packets with real B-frames in decode order and exact PTS. */
    private data class EncodedPacket(val data: ByteArray, val ptsUs: Long, val isKey: Boolean)

    private data class ReorderedVideo(
        val vps: List<ByteArray>,
        val sps: List<ByteArray>,
        val pps: List<ByteArray>,
        val packets: List<EncodedPacket>,
        val audioFrames: List<ByteArray>,
    )

    private fun generateReorderedVideo(dir: File, hevc: Boolean, seconds: Int = 6): ReorderedVideo {
        val aac = File(dir, "src_bf.aac")
        val bsf = if (hevc) "hevc_mp4toannexb" else "h264_mp4toannexb"
        val fmt = if (hevc) "hevc" else "h264"
        val mp4Aud = File(dir, if (hevc) "src_hevc_bf_aud.mp4" else "src_avc_bf_aud.mp4")
        val audCodecArgs = if (hevc) {
            listOf("-c:v", "libx265", "-x265-params", "aud=1:bframes=2:keyint=60:min-keyint=60:scenecut=0:log-level=error")
        } else {
            listOf(
                "-c:v", "libx264", "-bf", "2", "-g", "60", "-keyint_min", "60", "-sc_threshold", "0",
                "-x264-params", "aud=1:no-info=1",
            )
        }
        val (a1Exit, a1Log) = Ffmpeg.run(
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-t", "$seconds",
            *audCodecArgs.toTypedArray(), "-pix_fmt", "yuv420p", mp4Aud.path,
        )
        assertEquals(0, a1Exit, a1Log)

        val annexBAud = File(dir, if (hevc) "src_hevc_bf_aud.bin" else "src_avc_bf_aud.bin")
        val (a2Exit, a2Log) = Ffmpeg.run(
            "ffmpeg", "-y", "-v", "error", "-i", mp4Aud.path, "-c:v", "copy", "-bsf:v", bsf, "-f", fmt, annexBAud.path,
        )
        assertEquals(0, a2Exit, a2Log)

        val (p2Exit, p2Out) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "packet=pts_time,flags",
            "-of", "csv=p=0", mp4Aud.path,
        )
        assertEquals(0, p2Exit, p2Out)
        val audMeta = p2Out.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            val parts = line.split(',')
            val ptsUs = Math.round(parts[0].toDouble() * 1_000_000.0)
            val isKey = parts[1].contains('K')
            ptsUs to isKey
        }

        val (auExit, auLog) = Ffmpeg.run(
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "$seconds",
            "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", aac.path,
        )
        assertEquals(0, auExit, auLog)

        val raw = if (hevc) {
            io.github.mesmerize08.nexusirl.media.mux.testing.ElementaryStreams.fromHevc(annexBAud.readBytes(), aac.readBytes())
        } else {
            io.github.mesmerize08.nexusirl.media.mux.testing.ElementaryStreams.from(annexBAud.readBytes(), aac.readBytes())
        }
        // Drop any leading non-picture AU (e.g. x264 user-data SEI before the first AUD).
        val pictureUnits = raw.accessUnits.filter { au ->
            io.github.mesmerize08.nexusirl.media.mux.nal.getNalUnits(au.data).any { nal ->
                val b = au.data[nal.dataOffset()].toInt()
                if (hevc) ((b ushr 1) and 0x3F) <= 31 else (b and 0x1F) in 1..5
            }
        }
        assertEquals(audMeta.size, pictureUnits.size, "AU count must match ffprobe packet count")
        // Verify B-frame reordering actually occurred in the generated stream.
        assertTrue(
            (1 until audMeta.size).any { audMeta[it].first < audMeta[it - 1].first },
            "Expected reordered PTS (B-frames) in generated stream",
        )
        val packets = pictureUnits.indices.map { i ->
            EncodedPacket(pictureUnits[i].data, audMeta[i].first, audMeta[i].second)
        }
        return ReorderedVideo(
            vps = listOfNotNull(raw.vps),
            sps = listOf(raw.sps),
            pps = listOf(raw.pps),
            packets = packets,
            audioFrames = raw.audioFrames,
        )
    }

    @Test
    fun avcAndAacDecodeStrictlyWithExactCountsAndDuration(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 10)
        val outFile = File(dir, "avc_aac.mp4")

        openChannel(outFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            streams.forEachInterleaved(
                video = { au, sec -> writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec -> writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true) },
            )
            writer.stop()
            assertTrue(writer.flushedFragments >= 4, "Expected ~2s fragments over 10s, got ${writer.flushedFragments}")
        }

        decodeStrictly(outFile)
        val info = probe(outFile)
        assertEquals("h264" to streams.accessUnits.size, info.streams["video"])
        assertEquals("aac" to streams.audioFrames.size, info.streams["audio"])
        assertTrue(abs(info.formatDurationSec - 10.0) < 0.1, "Expected ~10.0s, got ${info.formatDurationSec}")
    }

    @Test
    fun hevcAndAacDecodeStrictlyWithExactCountsAndDuration(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateHevcElementaryStreams(dir, seconds = 6)
        val outFile = File(dir, "hevc_aac.mp4")

        openChannel(outFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(
                Mp4VideoCodec.HEVC,
                640,
                360,
                listOf(streams.sps),
                listOf(streams.pps),
                listOf(streams.vps!!),
            )
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            streams.forEachInterleaved(
                video = { au, sec -> writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec -> writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true) },
            )
            writer.stop()
            assertTrue(writer.flushedFragments >= 3, "Expected ~3 fragments over 6s, got ${writer.flushedFragments}")
        }

        decodeStrictly(outFile)
        val info = probe(outFile)
        assertEquals("hevc" to streams.accessUnits.size, info.streams["video"])
        assertEquals("aac" to streams.audioFrames.size, info.streams["audio"])
        assertTrue(abs(info.formatDurationSec - 6.0) < 0.1, "Expected ~6.0s, got ${info.formatDurationSec}")
    }

    @Test
    fun avcWithBFramesDecodesStrictlyWithMonotonicPresentationTimes(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val src = generateReorderedVideo(dir, hevc = false, seconds = 6)
        val outFile = File(dir, "avc_bframes.mp4")

        openChannel(outFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, src.sps, src.pps)
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()

            var vi = 0
            var ai = 0
            while (vi < src.packets.size || ai < src.audioFrames.size) {
                val vUs = if (vi < src.packets.size) src.packets[vi].ptsUs else Long.MAX_VALUE
                val aUs = if (ai < src.audioFrames.size) Math.round(ai * 1024.0 / 48000.0 * 1_000_000.0) else Long.MAX_VALUE
                if (ai < src.audioFrames.size && aUs <= vUs) {
                    writer.writeSample(aTrack, src.audioFrames[ai++], aUs, true)
                } else {
                    val p = src.packets[vi++]
                    writer.writeSample(vTrack, p.data, p.ptsUs, p.isKey)
                }
            }
            writer.stop()
        }

        decodeStrictly(outFile)
        val info = probe(outFile)
        assertEquals("h264" to src.packets.size, info.streams["video"])
        assertEquals("aac" to src.audioFrames.size, info.streams["audio"])
        assertTrue(abs(info.formatDurationSec - 6.0) < 0.15, "Expected ~6.0s, got ${info.formatDurationSec}")

        // Verify decoded frames come out in strictly increasing presentation time order.
        val (fExit, fOut) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "frame=pts_time", "-of", "csv=p=0", outFile.path,
        )
        assertEquals(0, fExit, fOut)
        val ptsList = fOut.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { it.toDouble() }
        assertEquals(src.packets.size, ptsList.size)
        for (i in 1 until ptsList.size) {
            assertTrue(ptsList[i] > ptsList[i - 1], "Frame $i PTS ${ptsList[i]} did not increase over ${ptsList[i - 1]}")
        }
    }

    @Test
    fun hevcWithBFramesDecodesStrictly(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val src = generateReorderedVideo(dir, hevc = true, seconds = 6)
        val outFile = File(dir, "hevc_bframes.mp4")

        openChannel(outFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.HEVC, 640, 360, src.sps, src.pps, src.vps)
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()

            var vi = 0
            var ai = 0
            while (vi < src.packets.size || ai < src.audioFrames.size) {
                val vUs = if (vi < src.packets.size) src.packets[vi].ptsUs else Long.MAX_VALUE
                val aUs = if (ai < src.audioFrames.size) Math.round(ai * 1024.0 / 48000.0 * 1_000_000.0) else Long.MAX_VALUE
                if (ai < src.audioFrames.size && aUs <= vUs) {
                    writer.writeSample(aTrack, src.audioFrames[ai++], aUs, true)
                } else {
                    val p = src.packets[vi++]
                    writer.writeSample(vTrack, p.data, p.ptsUs, p.isKey)
                }
            }
            writer.stop()
        }

        decodeStrictly(outFile)
        val info = probe(outFile)
        assertEquals("hevc" to src.packets.size, info.streams["video"])
        assertEquals("aac" to src.audioFrames.size, info.streams["audio"])
    }

    @Test
    fun randomByteTruncationsKeepAllCompleteFragmentsDecodable(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 10)
        val outFile = File(dir, "trunc_source.mp4")

        val fragmentEnds = ArrayList<Long>()
        var runningOffset = 0L
        openChannel(outFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false) { isInit, bytes ->
                runningOffset += bytes.size
                if (!isInit) {
                    fragmentEnds.add(runningOffset)
                }
            }
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            streams.forEachInterleaved(
                video = { au, sec -> writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec -> writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true) },
            )
            writer.stop()
        }

        assertTrue(fragmentEnds.size >= 5, "Expected >=5 fragments, got ${fragmentEnds.size}")
        val fullBytes = outFile.readBytes()

        // Measure exact video frame counts at each complete fragment boundary.
        val expectedFramesAtBoundary = fragmentEnds.mapIndexed { idx, end ->
            val boundaryFile = File(dir, "boundary_$idx.mp4")
            boundaryFile.writeBytes(fullBytes.copyOf(end.toInt()))
            decodeStrictly(boundaryFile)
            probe(boundaryFile).streams["video"]!!.second
        }
        assertEquals(streams.accessUnits.size, expectedFramesAtBoundary.last())

        // Record the byte range of every `moof` box so we know which cuts land mid-moof vs mid-mdat.
        val moofRanges = ArrayList<LongRange>()
        run {
            var pos = 0L
            while (pos + 8 <= fullBytes.size) {
                val r = ByteReader(fullBytes, pos.toInt())
                val sz = r.readUInt32()
                val ty = r.readUtf8Bytes(4)
                if (ty == "moof") {
                    moofRanges.add(pos until (pos + sz))
                }
                pos += sz
            }
        }

        // Test 45 cut points: mid-moof, mid-mdat, exact boundaries, and 35 random offsets.
        val rng = Random(42)
        val firstFragmentEnd = fragmentEnds[0].toInt()
        val cutPoints = LinkedHashSet<Int>()
        for (end in fragmentEnds) {
            val e = end.toInt()
            if (e + 12 < fullBytes.size) cutPoints.add(e + 12)
            if (e + 200 < fullBytes.size) cutPoints.add(e + 200)
            if (e + 4096 < fullBytes.size) cutPoints.add(e + 4096)
        }
        while (cutPoints.size < 50) {
            cutPoints.add(rng.nextInt(firstFragmentEnd, fullBytes.size))
        }

        var rawDecodedDirectly = 0
        for ((index, cut) in cutPoints.withIndex()) {
            val cutFile = File(dir, "cut_${index}_$cut.mp4")
            cutFile.writeBytes(fullBytes.copyOf(cut))

            val completeFragmentIdx = fragmentEnds.indexOfLast { it <= cut }
            assertTrue(completeFragmentIdx >= 0)
            val expectedMinFrames = expectedFramesAtBoundary[completeFragmentIdx]
            val insideMoof = moofRanges.any { cut.toLong() in (it.first + 1) until it.last }

            // 1. Every cut outside a partial moof (i.e. inside mdat, at boundaries, or inside mfra)
            //    must decode directly via ffmpeg/ffprobe without any repair.
            if (!insideMoof) {
                val rawInfo = probe(cutFile)
                val rawVideoFrames = rawInfo.streams["video"]?.second ?: 0
                assertTrue(
                    rawVideoFrames >= expectedMinFrames,
                    "Cut at byte $cut (after fragment ${completeFragmentIdx + 1}) decoded only $rawVideoFrames < $expectedMinFrames",
                )
                val (rawExit, rawLog) = decodePermissive(cutFile)
                assertEquals(0, rawExit, "Raw cut at $cut failed decode: $rawLog")
                rawDecodedDirectly++
            }

            // 2. For ALL 50 cuts (including cuts right inside a partial moof/trun), tail repair
            //    trims cleanly to the last complete fragment and passes strict ffmpeg decode.
            FileChannel.open(cutFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch)
            }
            val expectedTrimmedSize = if (cut >= fragmentEnds.last()) {
                if (cut == fullBytes.size) fullBytes.size.toLong() else fragmentEnds.last()
            } else {
                fragmentEnds[completeFragmentIdx]
            }
            assertEquals(expectedTrimmedSize, cutFile.length(), "Trimmed size mismatch for cut at $cut")
            decodeStrictly(cutFile)
            val repairedFrames = probe(cutFile).streams["video"]!!.second
            assertEquals(expectedMinFrames, repairedFrames, "Repaired frame count mismatch for cut at $cut")
        }
        assertTrue(rawDecodedDirectly >= 35, "Expected most random cuts to decode directly without repair, got $rawDecodedDirectly")
    }

    @Test
    fun rotationMetadataMatchesAllFourAngles(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 2)
        // ffprobe reports displaymatrix counter-clockwise rotation (so 90 CW -> -90, 270 CW -> 90, 180 -> -180 or 180).
        val expectedFfprobe = mapOf(
            0 to null,
            90 to -90,
            180 to -180,
            270 to 90,
        )
        for ((degrees, expected) in expectedFfprobe) {
            val outFile = File(dir, "rot_$degrees.mp4")
            openChannel(outFile).use { ch ->
                val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
                val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
                writer.setOrientationHint(degrees)
                writer.start()
                for (i in streams.accessUnits.indices) {
                    val au = streams.accessUnits[i]
                    writer.writeSample(vTrack, au.data, Math.round(i / 30.0 * 1_000_000.0), au.isIdr)
                }
                writer.stop()
            }
            decodeStrictly(outFile)
            val (exit, out) = Ffmpeg.run(
                "ffprobe", "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream_side_data=rotation",
                "-of", "default=noprint_wrappers=1:nokey=1", outFile.path,
            )
            assertEquals(0, exit, out)
            val actual = out.trim().toIntOrNull()
            if (expected == null) {
                assertTrue(actual == null || actual == 0, "Expected 0 rotation for 0 deg, got $actual")
            } else {
                assertEquals(
                    abs(expected),
                    abs(actual ?: Int.MIN_VALUE),
                    "Rotation mismatch for $degrees deg (expected $expected, got $actual)",
                )
                if (expected != -180) {
                    assertEquals(expected, actual, "Rotation sign mismatch for $degrees deg")
                }
            }
        }
    }

    @Test
    fun videoOnlyAndAudioOnlyRecordingsDecodeStrictly(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 5)

        // Video-only
        val videoOnly = File(dir, "video_only.mp4")
        openChannel(videoOnly).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            for (i in streams.accessUnits.indices) {
                val au = streams.accessUnits[i]
                writer.writeSample(vTrack, au.data, Math.round(i / 30.0 * 1_000_000.0), au.isIdr)
            }
            writer.stop()
        }
        decodeStrictly(videoOnly)
        val vInfo = probe(videoOnly)
        assertEquals("h264" to streams.accessUnits.size, vInfo.streams["video"])
        assertEquals(null, vInfo.streams["audio"])

        // Audio-only
        val audioOnly = File(dir, "audio_only.mp4")
        openChannel(audioOnly).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            for (i in streams.audioFrames.indices) {
                writer.writeSample(aTrack, streams.audioFrames[i], Math.round(i * 1024.0 / 48_000.0 * 1_000_000.0), true)
            }
            writer.stop()
            assertTrue(writer.flushedFragments >= 2, "Audio-only recording should still fragment every ~2s")
        }
        decodeStrictly(audioOnly)
        val aInfo = probe(audioOnly)
        assertEquals("aac" to streams.audioFrames.size, aInfo.streams["audio"])
        assertEquals(null, aInfo.streams["video"])
    }

    @Test
    fun delayedAudioStartAndDelayedVideoStartDecodeStrictly(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 6)

        // Video starts at t=0, audio enters at t=2.5s.
        val videoFirst = File(dir, "video_first.mp4")
        val delayedAudioFrames = streams.audioFrames.filterIndexed { i, _ -> i * 1024.0 / 48_000.0 >= 2.5 }
        openChannel(videoFirst).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            streams.forEachInterleaved(
                video = { au, sec -> writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec ->
                    if (sec >= 2.5) {
                        writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true)
                    }
                },
            )
            writer.stop()
        }
        decodeStrictly(videoFirst)
        val vfInfo = probe(videoFirst)
        assertEquals("h264" to streams.accessUnits.size, vfInfo.streams["video"])
        assertEquals("aac" to delayedAudioFrames.size, vfInfo.streams["audio"])

        // Audio starts at t=0, video enters at t=3.0s (on a keyframe).
        val audioFirst = File(dir, "audio_first.mp4")
        val videoStartIdx = streams.accessUnits.indexOfFirst { it.isIdr && streams.accessUnits.indexOf(it) >= 90 }
            .takeIf { it >= 0 } ?: 90
        val delayedVideoCount = streams.accessUnits.size - videoStartIdx
        openChannel(audioFirst).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            var vIdx = 0
            streams.forEachInterleaved(
                video = { au, sec ->
                    if (vIdx >= videoStartIdx) {
                        writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr)
                    }
                    vIdx++
                },
                audio = { frame, sec -> writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true) },
            )
            writer.stop()
        }
        decodeStrictly(audioFirst)
        val afInfo = probe(audioFirst)
        assertEquals("h264" to delayedVideoCount, afInfo.streams["video"])
        assertEquals("aac" to streams.audioFrames.size, afInfo.streams["audio"])
    }

    @Test
    fun longRecordingUses64BitTimesAndOffsets(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        // 1. Verify 64-bit tfra encoding with > 4 GiB moofOffset and > 32-bit time.
        val hugeTime = 5_000_000_000L // > 2^32 (~15.4 hours at 90 kHz)
        val hugeOffset = 5_368_709_120L // 5 GiB (> 4 GiB)
        val mfra = Mp4BoxWriter.buildMfra(
            mapOf(1 to listOf(RandomAccessEntry(time = hugeTime, moofOffset = hugeOffset, trafNumber = 1))),
        )
        val reader = ByteReader(mfra)
        assertEquals(mfra.size.toLong(), reader.readUInt32())
        assertEquals("mfra", reader.readUtf8Bytes(4))
        reader.readUInt32() // tfra size
        assertEquals("tfra", reader.readUtf8Bytes(4))
        assertEquals(1, reader.readUInt8()) // version 1 (64-bit)
        reader.skipBytes(3) // flags
        assertEquals(1L, reader.readUInt32()) // track_ID
        assertEquals(0L, reader.readUInt32()) // length sizes (1 byte each)
        assertEquals(1L, reader.readUInt32()) // number_of_entry
        assertEquals(hugeTime, reader.readUInt64())
        assertEquals(hugeOffset, reader.readUInt64())

        // 2. Verify overflow-safe tick conversion across > 15 hours (exceeding uint32 at 90 kHz).
        val fifteenHoursUs = 15L * 3600L * 1_000_000L
        val ticks90k = FragmentedMp4Writer.usToTicks(fifteenHoursUs, 90_000L)
        assertEquals(4_860_000_000L, ticks90k)
        assertEquals(fifteenHoursUs, FragmentedMp4Writer.ticksToUs(ticks90k, 90_000L))

        // 3. Write a fragment with a 15-hour jump after fragment 1 and assert every 64-bit & 32-bit box value.
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 4)
        val outFile = File(dir, "long_64bit.mp4")
        val uptimeBaseUs = 120L * 86_400L * 1_000_000L // 120 days device uptime (would overflow naive us * 90_000)
        openChannel(outFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            // Fragment 1 at uptimeBaseUs (frames 0..59)
            for (i in 0 until 60) {
                val au = streams.accessUnits[i]
                writer.writeSample(vTrack, au.data, uptimeBaseUs + Math.round(i / 30.0 * 1_000_000.0), au.isIdr)
            }
            // Fragment 2 jumped 15 hours forward so tfdt.baseMediaDecodeTime > 2^32.
            for (i in 60 until 90) {
                val au = streams.accessUnits[i]
                val ts = uptimeBaseUs + fifteenHoursUs + Math.round((i - 60) / 30.0 * 1_000_000.0)
                writer.writeSample(vTrack, au.data, ts, au.isIdr)
            }
            writer.stop()
        }
        decodeStrictly(outFile)
        val (pExit, pOut) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "packet=pts_time", "-of", "csv=p=0", outFile.path,
        )
        assertEquals(0, pExit, pOut)
        val pts = pOut.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { it.toDouble() }
        assertEquals(90, pts.size)
        assertTrue(pts[60] >= 54_000.0 - 0.1, "Expected 64-bit tfdt >= 54000s at frame 60, got ${pts[60]}")

        // Assert parsed binary box values: trun durations (no 32-bit wrap), 64-bit tfdt, 64-bit tfra, downscaled sidx, 64-bit mvhd/mdhd.
        val parsed = inspectMp4Boxes(outFile.readBytes())
        assertEquals(2, parsed.tfdtTimes.size)
        assertEquals(0L, parsed.tfdtTimes[0])
        assertEquals(4_860_000_000L, parsed.tfdtTimes[1])
        // Every trun sample duration must be ~3000 ticks (33.3 ms), never wrapped modulo 2^32.
        assertEquals(90, parsed.trunDurations.size)
        assertTrue(parsed.trunDurations.all { it in 2500L..3500L }, "Unexpected trun durations: ${parsed.trunDurations.maxOrNull()}")
        // tfra v1 carries exact 64-bit random access times.
        assertEquals(listOf(0L, 4_860_000_000L), parsed.tfraTimes)
        // sidx downscales its timescale so entry 0 spans 54,000 s without 32-bit overflow.
        val sidx = checkNotNull(parsed.sidx) { "Missing sidx box" }
        assertEquals(2, sidx.entries.size)
        val entry0Seconds = sidx.entries[0].second.toDouble() / sidx.timescale.toDouble()
        val entry1Seconds = sidx.entries[1].second.toDouble() / sidx.timescale.toDouble()
        assertTrue(abs(entry0Seconds - 54_000.0) < 0.05, "Expected sidx entry 0 = 54000s, got $entry0Seconds (scale=${sidx.timescale})")
        assertTrue(abs(entry1Seconds - 1.0) < 0.05, "Expected sidx entry 1 = 1s, got $entry1Seconds")
        assertTrue(parsed.mvhdDurationUs in 54_000_900_000L..54_001_100_000L, "Unexpected mvhd duration: ${parsed.mvhdDurationUs}")

        // 4. Verify coalesceSidxEntries never wraps uint32 durations when merging many long entries.
        val longEntries = List(10) { SegmentIndexEntry(referencedSize = 1000L, subsegmentDuration = 2_000_000_000L) }
        val coalesced = Mp4BoxWriter.coalesceSidxEntries(longEntries, maxEntries = 2)
        assertTrue(coalesced.all { it.subsegmentDuration <= 0xFFFF_FFFFL })
        assertEquals(20_000_000_000L, coalesced.sumOf { it.subsegmentDuration })
    }

    @Test
    fun diskFullMidFragmentRollsBackAndKeepsEarlierFragmentsPlayable(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 10)

        // First measure how big 2 fragments (~4 s) are.
        val refFile = File(dir, "ref.mp4")
        val boundaries = ArrayList<Long>()
        var total = 0L
        openChannel(refFile).use { ch ->
            val w = FragmentedMp4Writer(ch, syncOnFlush = false) { isInit, bytes ->
                total += bytes.size
                if (!isInit) boundaries.add(total)
            }
            val vt = w.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val at = w.addAudioTrack(48_000, 2, aacConfig)
            w.start()
            streams.forEachInterleaved(
                video = { au, sec -> w.writeSample(vt, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec -> w.writeSample(at, frame, Math.round(sec * 1_000_000.0), true) },
            )
            w.stop()
        }
        assertTrue(boundaries.size >= 4)

        // Cap disk space right in the middle of fragment 3.
        val limitBytes = boundaries[1] + 512L
        val fullFile = File(dir, "disk_full.mp4")
        var writeThrew = false
        LimitedSeekableChannel(openChannel(fullFile), limitBytes).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val at = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            try {
                streams.forEachInterleaved(
                    video = { au, sec -> writer.writeSample(vt, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                    audio = { frame, sec -> writer.writeSample(at, frame, Math.round(sec * 1_000_000.0), true) },
                )
            } catch (e: IOException) {
                writeThrew = true
            }
            assertTrue(writeThrew, "Expected ENOSPC IOException")
            assertTrue(writer.hasPlayableOutput, "Earlier fragments must remain playable")
            assertEquals(2, writer.flushedFragments)
            // stop() must succeed without throwing since 2 complete fragments are already on disk.
            writer.stop()
        }

        // File must have been rolled back cleanly to the exact end of fragment 2 and decode strictly.
        assertEquals(boundaries[1], fullFile.length())
        decodeStrictly(fullFile)
        val info = probe(fullFile)
        assertTrue(info.streams["video"]!!.second >= 115, "Expected ~4s (~120 frames), got ${info.streams["video"]}")
        assertTrue(info.formatDurationSec >= 3.8, "Expected ~4s duration, got ${info.formatDurationSec}")
        // Declared duration (mvhd/mehd/sidx) must match actual decodable duration within 1 video frame (~34 ms).
        val (vEndExit, vEndOut) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "packet=pts_time,duration_time", "-of", "csv=p=0", fullFile.path,
        )
        assertEquals(0, vEndExit, vEndOut)
        val lastLine = vEndOut.lines().map { it.trim() }.last { it.isNotEmpty() }.split(",")
        val decodableEndSec = lastLine[0].toDouble() + lastLine[1].toDouble()
        val parsedDiskFull = inspectMp4Boxes(fullFile.readBytes())
        val declaredMvhdSec = parsedDiskFull.mvhdDurationUs / 1_000_000.0
        assertTrue(
            abs(declaredMvhdSec - decodableEndSec) <= 0.04,
            "Declared mvhd duration ($declaredMvhdSec s) diverged from decodable ($decodableEndSec s)",
        )
        val sidxDiskFull = checkNotNull(parsedDiskFull.sidx) { "Missing sidx on disk-full file" }
        val sidxTotalSec = (sidxDiskFull.earliestPts + sidxDiskFull.entries.sumOf { it.second }).toDouble() / sidxDiskFull.timescale
        assertTrue(
            abs(sidxTotalSec - decodableEndSec) <= 0.04,
            "Declared sidx duration ($sidxTotalSec s) diverged from decodable ($decodableEndSec s)",
        )

        // Also test disk full BEFORE fragment 1 finishes: nothing playable, stop() must throw.
        val emptyFailFile = File(dir, "disk_full_early.mp4")
        LimitedSeekableChannel(openChannel(emptyFailFile), 256L).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            assertFailsWith<IOException> {
                for (i in streams.accessUnits.indices) {
                    val au = streams.accessUnits[i]
                    writer.writeSample(vt, au.data, Math.round(i / 30.0 * 1_000_000.0), au.isIdr)
                }
            }
            assertFalse(writer.hasPlayableOutput)
            assertFailsWith<IOException> { writer.stop() }
        }
        assertEquals(0L, emptyFailFile.length())
    }

    @Test
    fun tailRepairNeverTruncatesEmptyOrHeaderOnlyFiles(@TempDir dir: File) {
        val headerOnly = File(dir, "header_only.mp4")
        val init = Mp4BoxWriter.buildInitSegment(
            video = Mp4VideoTrackConfig(
                trackId = 1,
                codec = Mp4VideoCodec.AVC,
                width = 640,
                height = 360,
                sps = listOf(byteArrayOf(0x67, 0x42, 0, 0x1F)),
                pps = listOf(byteArrayOf(0x68, 0xCE.toByte())),
            ),
            audio = null,
        )
        headerOnly.writeBytes(init.bytes)
        FileChannel.open(headerOnly.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            assertEquals(null, FragmentedMp4TailRepair.findLastCompleteLength(ch))
            assertFalse(FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch))
        }
        assertEquals(init.bytes.size.toLong(), headerOnly.length())
    }

    @Test
    fun crashRecoveryDurationPatchesFillMoovWithoutStop(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 6)
        val crashFile = File(dir, "crash_no_stop.mp4")

        openChannel(crashFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            streams.forEachInterleaved(
                video = { au, sec -> writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec -> writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true) },
            )
            // Intentionally do NOT call stop() to simulate a hard kill.
            assertTrue(writer.flushedFragments >= 2)
        }

        FileChannel.open(crashFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            val patches = FragmentedMp4TailRepair.computeDurationPatches(ch)
            // Expect tkhd+mdhd for both tracks (4) + mvhd (1) + mehd (1) + staged sidx (2) = 8 patches.
            assertEquals(8, patches.size)
            assertTrue(patches[patches.size - 2].syncAfter)
            assertTrue(patches[patches.size - 1].syncAfter)
            for (patch in patches) {
                ch.position(patch.offset)
                val buf = ByteBuffer.wrap(patch.bytes)
                while (buf.hasRemaining()) ch.write(buf)
            }
            // Retry must recognize the already-written sidx and NOT emit a second sidx patch.
            val retryPatches = FragmentedMp4TailRepair.computeDurationPatches(ch)
            assertEquals(6, retryPatches.size, "Retry should skip sidx when already present")
        }

        decodeStrictly(crashFile)
        val info = probe(crashFile)
        assertTrue(info.formatDurationSec >= 3.8, "Expected recovered duration >= 3.8s, got ${info.formatDurationSec}")
        assertEquals(1, inspectMp4Boxes(crashFile.readBytes()).sidxCount)
    }

    @Test
    fun stagedSidxWriteSurvivesInterruptionAtEveryByteAndShortWrites(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 6)
        val baseFile = File(dir, "base_no_sidx.mp4")

        openChannel(baseFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val aTrack = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            streams.forEachInterleaved(
                video = { au, sec -> writer.writeSample(vTrack, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec -> writer.writeSample(aTrack, frame, Math.round(sec * 1_000_000.0), true) },
            )
            // Leave without stop() so the reserved free slot has not been patched yet.
            assertTrue(writer.flushedFragments >= 2)
        }
        val baseBytes = baseFile.readBytes()
        val expectedInfo = probe(baseFile)
        val expectedVideo = expectedInfo.streams["video"]!!.second
        val expectedAudio = expectedInfo.streams["audio"]!!.second

        val patches = FileChannel.open(baseFile.toPath(), StandardOpenOption.READ).use { ch ->
            FragmentedMp4TailRepair.computeDurationPatches(ch)
        }
        val stage1 = patches[patches.size - 2] // sidx body + trailing free header at slotOffset + 8
        val stage2 = patches[patches.size - 1] // 8-byte [sidxSize]["sidx"] header at slotOffset
        assertEquals(0L, stage2.offset % 8L, "sidx header offset must be 8-byte aligned")
        assertEquals(8, stage2.bytes.size)

        // 1. Interrupt Stage 1 at EVERY SINGLE BYTE (0..stage1.bytes.size); file must stay 100% playable as-is.
        for (cut in 0..stage1.bytes.size) {
            val copy = baseBytes.copyOf()
            if (cut > 0) {
                stage1.bytes.copyInto(copy, destinationOffset = stage1.offset.toInt(), startIndex = 0, endIndex = cut)
            }
            val probeFile = File(dir, "stage1_cut_$cut.mp4").apply { writeBytes(copy) }
            val info = probe(probeFile)
            assertEquals(expectedVideo, info.streams["video"]?.second, "Video count lost at Stage 1 cut=$cut")
            assertEquals(expectedAudio, info.streams["audio"]?.second, "Audio count lost at Stage 1 cut=$cut")
            probeFile.delete()
        }

        // 2. After Stage 1 is synced, interrupt Stage 2 at byte 0 and bytes 4..8 (size updated, type partial/complete).
        val afterStage1 = baseBytes.copyOf()
        stage1.bytes.copyInto(afterStage1, destinationOffset = stage1.offset.toInt())
        for (cut in listOf(0, 4, 5, 6, 7, 8)) {
            val copy = afterStage1.copyOf()
            if (cut > 0) {
                stage2.bytes.copyInto(copy, destinationOffset = stage2.offset.toInt(), startIndex = 0, endIndex = cut)
            }
            val probeFile = File(dir, "stage2_cut_$cut.mp4").apply { writeBytes(copy) }
            decodeStrictly(probeFile)
            val info = probe(probeFile)
            assertEquals(expectedVideo, info.streams["video"]?.second, "Video count lost at Stage 2 cut=$cut")
            assertEquals(expectedAudio, info.streams["audio"]?.second, "Audio count lost at Stage 2 cut=$cut")
            probeFile.delete()
        }

        // 3. Short-write channel (max 1 byte per write) still produces a complete valid file with sidx.
        val shortWriteFile = File(dir, "short_write.mp4")
        OneByteAtATimeChannel(openChannel(shortWriteFile)).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vTrack = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            for (i in 0 until 90) {
                val au = streams.accessUnits[i]
                writer.writeSample(vTrack, au.data, Math.round(i / 30.0 * 1_000_000.0), au.isIdr)
            }
            writer.stop()
        }
        decodeStrictly(shortWriteFile)
        assertEquals(1, inspectMp4Boxes(shortWriteFile.readBytes()).sidxCount)
    }

    @Test
    fun tailRepairLeavesMalformedInteriorHeaderUntouchedAndReportsIt(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 6)
        val file = File(dir, "malformed_interior.mp4")
        val moofOffsets = ArrayList<Long>()
        var cursor = 0L
        openChannel(file).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false) { isInit, bytes ->
                if (!isInit) moofOffsets.add(cursor)
                cursor += bytes.size
            }
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            for (i in streams.accessUnits.indices) {
                val au = streams.accessUnits[i]
                writer.writeSample(vt, au.data, Math.round(i / 30.0 * 1_000_000.0), au.isIdr)
            }
            writer.stop()
        }
        assertTrue(moofOffsets.size >= 3)
        val originalBytes = file.readBytes()
        val corruptOffset = moofOffsets[1].toInt()
        // Corrupt fragment 2's header size to invalid 3 (< 8) while fragment 3 follows intact.
        val corruptBytes = originalBytes.copyOf()
        corruptBytes[corruptOffset] = 0
        corruptBytes[corruptOffset + 1] = 0
        corruptBytes[corruptOffset + 2] = 0
        corruptBytes[corruptOffset + 3] = 3
        file.writeBytes(corruptBytes)

        FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            val inspection = FragmentedMp4TailRepair.inspect(ch)
            assertTrue(inspection is FragmentedMp4TailRepair.InspectResult.Malformed, "Expected Malformed, got $inspection")
            assertEquals(corruptOffset.toLong(), inspection.offset)
            assertFalse(FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch))
        }
        // File length and contents must be untouched (fragment 3 NOT discarded).
        assertEquals(corruptBytes.size.toLong(), file.length())
        assertTrue(corruptBytes.contentEquals(file.readBytes()))
    }

    @Test
    fun recoveredSidxAndDurationsIncludeBFrameCompositionOffsets(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val src = generateReorderedVideo(dir, hevc = false, seconds = 6)
        val crashFile = File(dir, "bframe_crash.mp4")

        openChannel(crashFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, src.sps, src.pps)
            val at = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            var vi = 0
            var ai = 0
            while (vi < src.packets.size || ai < src.audioFrames.size) {
                val vUs = if (vi < src.packets.size) src.packets[vi].ptsUs else Long.MAX_VALUE
                val aUs = if (ai < src.audioFrames.size) Math.round(ai * 1024.0 / 48_000.0 * 1_000_000.0) else Long.MAX_VALUE
                if (ai < src.audioFrames.size && aUs <= vUs) {
                    writer.writeSample(at, src.audioFrames[ai++], aUs, true)
                } else {
                    val pkt = src.packets[vi++]
                    writer.writeSample(vt, pkt.data, pkt.ptsUs, pkt.isKey)
                }
            }
            // Crash without stop().
            assertTrue(writer.flushedFragments >= 2)
        }

        // First video PTS in the raw crashed file is > 0 because of B-frame reorder delay.
        val (pExit, pOut) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "packet=pts_time", "-of", "csv=p=0", crashFile.path,
        )
        assertEquals(0, pExit, pOut)
        val firstVideoPtsSec = pOut.lines().map { it.trim() }.filter { it.isNotEmpty() }.minOf { it.toDouble() }
        assertTrue(firstVideoPtsSec > 0.02, "Expected B-frame reorder offset > 20 ms, got $firstVideoPtsSec")

        FileChannel.open(crashFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            for (patch in FragmentedMp4TailRepair.computeDurationPatches(ch)) {
                ch.position(patch.offset)
                val buf = ByteBuffer.wrap(patch.bytes)
                while (buf.hasRemaining()) ch.write(buf)
            }
        }
        val parsed = inspectMp4Boxes(crashFile.readBytes())
        val sidx = checkNotNull(parsed.sidx) { "Missing recovered sidx" }
        val sidxEptSec = sidx.earliestPts.toDouble() / sidx.timescale.toDouble()
        assertTrue(
            abs(sidxEptSec - firstVideoPtsSec) < 0.005,
            "Recovered sidx earliest_presentation_time ($sidxEptSec s) should match first video PTS ($firstVideoPtsSec s)",
        )
    }

    @Test
    fun noKeyframeHitsDurationAndByteCapsAndEndsDecodable(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 10)
        // Build a synthetic sequence with ONLY frame 0 as keyframe (no subsequent keyframes).
        // 1. Duration cap (8 s)
        val timeCapFile = File(dir, "no_keyframe_time_cap.mp4")
        openChannel(timeCapFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            assertFailsWith<FragmentBufferLimitException> {
                for (i in streams.accessUnits.indices) {
                    val au = streams.accessUnits[i]
                    // Mark only frame 0 as keyframe so writer cannot cut at 2 s.
                    writer.writeSample(vt, au.data, Math.round(i / 30.0 * 1_000_000.0), isKeyFrame = (i == 0))
                }
            }
            assertTrue(writer.hasPlayableOutput)
            assertEquals(1, writer.flushedFragments)
            writer.stop()
        }
        decodeStrictly(timeCapFile)
        val timeInfo = probe(timeCapFile)
        assertTrue(timeInfo.formatDurationSec in 7.5..8.5, "Expected ~8 s flushed before cap, got ${timeInfo.formatDurationSec}")

        // 2. Byte cap (use 64 KiB cap in test to prove byte-limit enforcement without allocating 32 MiB)
        val byteCapFile = File(dir, "no_keyframe_byte_cap.mp4")
        openChannel(byteCapFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false, maxPendingFragmentBytes = 64L * 1024L)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            assertFailsWith<FragmentBufferLimitException> {
                for (i in streams.accessUnits.indices) {
                    val au = streams.accessUnits[i]
                    writer.writeSample(vt, au.data, Math.round(i / 30.0 * 1_000_000.0), isKeyFrame = (i == 0))
                }
            }
            assertTrue(writer.hasPlayableOutput)
            writer.stop()
        }
        decodeStrictly(byteCapFile)
        assertTrue(probe(byteCapFile).streams["video"]!!.second >= 5)
    }

    @Test
    fun avLipSyncMarkersAlignAtStartAndEndForNormalAndRecovered(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        // Generate 6 s video (black frames with bright white flash at t=0.5s and t=5.0s, with B-frames)
        // and 6 s audio (silence with 1 kHz beep at exact same t=0.5s and t=5.0s).
        val srcMp4 = File(dir, "av_marker_src.mp4")
        val (genExit, genOut) = Ffmpeg.run(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i",
            "color=c=black:s=320x180:r=30:d=6,geq=lum='if(between(T,0.50,0.57)+between(T,5.00,5.07),240,16)':cb=128:cr=128",
            "-f", "lavfi", "-i",
            "aevalsrc='if(between(t,0.50,0.57)+between(t,5.00,5.07),0.8*sin(2*PI*1000*t),0)':s=48000:c=stereo:d=6",
            "-c:v", "libx264", "-profile:v", "main", "-pix_fmt", "yuv420p", "-g", "60", "-keyint_min", "60", "-sc_threshold", "0",
            "-bf", "2", "-x264-params", "aud=1:no-info=1", "-c:a", "aac", "-b:a", "128k", srcMp4.path,
        )
        assertEquals(0, genExit, "ffmpeg marker generation failed: $genOut")

        val h264File = File(dir, "marker.h264")
        val adtsFile = File(dir, "marker.aac")
        val (hExit, hOut) = Ffmpeg.run(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-i", srcMp4.path, "-c:v", "copy", "-bsf:v", "h264_mp4toannexb", "-f", "h264", h264File.path,
        )
        assertEquals(0, hExit, hOut)
        val (aExit, aOut) = Ffmpeg.run(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-i", srcMp4.path, "-c:a", "copy", "-f", "adts", adtsFile.path,
        )
        assertEquals(0, aExit, aOut)
        val (vPtsExit, vPtsOut) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "v:0",
            "-show_entries", "packet=pts_time,dts_time,flags", "-of", "csv=p=0", srcMp4.path,
        )
        assertEquals(0, vPtsExit, vPtsOut)
        val videoPackets = vPtsOut.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            val p = line.split(",")
            Triple(p[0].toDouble(), p[1].toDouble(), p[2].startsWith("K"))
        }
        val (aPtsExit, aPtsOut) = Ffmpeg.run(
            "ffprobe", "-v", "error", "-select_streams", "a:0",
            "-show_entries", "packet=pts_time", "-of", "csv=p=0", srcMp4.path,
        )
        assertEquals(0, aPtsExit, aPtsOut)
        val audioPtsList = aPtsOut.lines().map { it.trim().trimEnd(',') }.filter { it.isNotEmpty() }.map { it.toDouble() }
        val raw = io.github.mesmerize08.nexusirl.media.mux.testing.ElementaryStreams.from(
            h264File.readBytes(),
            adtsFile.readBytes(),
        )
        val pictureUnits = raw.accessUnits.filter { au ->
            io.github.mesmerize08.nexusirl.media.mux.nal.getNalUnits(au.data).any { nal ->
                (au.data[nal.dataOffset()].toInt() and 0x1F) in 1..5
            }
        }
        val sps = raw.sps
        val pps = raw.pps
        val audioPackets = raw.audioFrames.zip(audioPtsList).filter { it.second >= 0.0 }
        val nVideo = minOf(pictureUnits.size, videoPackets.size)

        fun writeRecording(target: File, callStop: Boolean) {
            openChannel(target).use { ch ->
                val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
                val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 320, 180, listOf(sps), listOf(pps))
                val at = writer.addAudioTrack(48_000, 2, aacConfig)
                writer.start()
                var vi = 0
                var ai = 0
                while (vi < nVideo || ai < audioPackets.size) {
                    val vDts = if (vi < nVideo) videoPackets[vi].second else Double.MAX_VALUE
                    val aPts = if (ai < audioPackets.size) audioPackets[ai].second else Double.MAX_VALUE
                    if (ai < audioPackets.size && aPts <= vDts) {
                        writer.writeSample(at, audioPackets[ai].first, Math.round(aPts * 1_000_000.0), true)
                        ai++
                    } else {
                        val (vPts, _, isKey) = videoPackets[vi]
                        writer.writeSample(vt, pictureUnits[vi].data, Math.round(vPts * 1_000_000.0), isKey)
                        vi++
                    }
                }
                if (callStop) writer.stop()
            }
        }

        // Measure flash-start times and beep-start times on the file's raw MP4 presentation clock (-copyts).
        fun measureMarkerOffsets(mp4: File): List<Pair<Double, Double>> {
            val (vfExit, vfOut) = Ffmpeg.run(
                "ffmpeg", "-hide_banner", "-copyts", "-i", mp4.path,
                "-vf", "signalstats,metadata=print:file=-", "-f", "null", "-",
            )
            assertEquals(0, vfExit, vfOut)
            val flashStarts = ArrayList<Double>()
            var curPts = 0.0
            var inFlash = false
            for (line in vfOut.lines()) {
                if (line.contains("pts_time:")) {
                    curPts = line.substringAfter("pts_time:").trim().toDoubleOrNull() ?: curPts
                } else if (line.startsWith("lavfi.signalstats.YAVG=")) {
                    val y = line.substringAfter("=").trim().toDouble()
                    if (y > 150.0 && !inFlash) {
                        flashStarts.add(curPts)
                        inFlash = true
                    } else if (y < 60.0) {
                        inFlash = false
                    }
                }
            }
            val pcmFile = File(dir, "${mp4.nameWithoutExtension}.pcm")
            val (afExit, afOut) = Ffmpeg.run(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-i", mp4.path, "-vn", "-ac", "1", "-ar", "48000", "-f", "s16le", pcmFile.path,
            )
            assertEquals(0, afExit, afOut)
            val (aStartExit, aStartOut) = Ffmpeg.run(
                "ffprobe", "-v", "error", "-select_streams", "a:0",
                "-show_entries", "stream=start_time", "-of", "default=noprint_wrappers=1:nokey=1", mp4.path,
            )
            assertEquals(0, aStartExit, aStartOut)
            val audioStartSec = aStartOut.trim().toDoubleOrNull() ?: 0.0
            val pcm = pcmFile.readBytes()
            val windowSamples = 240 // 5 ms
            val beepStarts = ArrayList<Double>()
            var inBeep = false
            var s = 0
            while ((s + windowSamples) * 2 <= pcm.size) {
                var sumSq = 0.0
                for (k in 0 until windowSamples) {
                    val idx = (s + k) * 2
                    val sample = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort().toDouble()
                    sumSq += sample * sample
                }
                val rms = kotlin.math.sqrt(sumSq / windowSamples)
                val tSec = audioStartSec + s / 48_000.0
                if (rms > 5000.0 && !inBeep) {
                    beepStarts.add(tSec)
                    inBeep = true
                } else if (rms < 1000.0) {
                    inBeep = false
                }
                s += windowSamples
            }
            assertEquals(flashStarts.size, beepStarts.size, "Marker count mismatch: flashes=$flashStarts beeps=$beepStarts")
            return flashStarts.zip(beepStarts)
        }

        // 1. Normal stop: both markers (start ~0.5 s and end ~5.0 s) must align within 45 ms.
        val normalFile = File(dir, "av_marker_normal.mp4")
        writeRecording(normalFile, callStop = true)
        decodeStrictly(normalFile)
        val normalPairs = measureMarkerOffsets(normalFile)
        assertEquals(2, normalPairs.size)
        for ((vSec, aSec) in normalPairs) {
            assertTrue(abs(aSec - vSec) < 0.045, "Normal A/V marker offset too large: video=$vSec audio=$aSec")
        }

        // 2. Crash-recovered (write 6 s + extra 2 s without stop so fragments covering 0..6 s are flushed, then repair).
        val recoveredFile = File(dir, "av_marker_recovered.mp4")
        openChannel(recoveredFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 320, 180, listOf(sps), listOf(pps))
            val at = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            var vi = 0
            var ai = 0
            while (vi < nVideo || ai < audioPackets.size) {
                val vDts = if (vi < nVideo) videoPackets[vi].second else Double.MAX_VALUE
                val aPts = if (ai < audioPackets.size) audioPackets[ai].second else Double.MAX_VALUE
                if (ai < audioPackets.size && aPts <= vDts) {
                    writer.writeSample(at, audioPackets[ai].first, Math.round(aPts * 1_000_000.0), true)
                    ai++
                } else {
                    val (vPts, _, isKey) = videoPackets[vi]
                    writer.writeSample(vt, pictureUnits[vi].data, Math.round(vPts * 1_000_000.0), isKey)
                    vi++
                }
            }
            // Push a keyframe at t=6.0s so the fragment covering 4..6s (with the 5.0s marker) flushes, then crash!
            writer.writeSample(vt, pictureUnits[0].data, 6_000_000L, true)
            writer.writeSample(vt, pictureUnits[1].data, 6_033_333L, false)
        }
        // Append partial truncated moof simulating mid-write crash, then run tail repair + duration/sidx patches.
        val truncatedMoof = byteArrayOf(
            0, 0, 1, 0, 'm'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte(), 'f'.code.toByte(),
            0, 0, 0, 16, 'm'.code.toByte(), 'f'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
        )
        recoveredFile.appendBytes(truncatedMoof)
        FileChannel.open(recoveredFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            assertTrue(FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch))
            for (patch in FragmentedMp4TailRepair.computeDurationPatches(ch)) {
                ch.position(patch.offset)
                val buf = ByteBuffer.wrap(patch.bytes)
                while (buf.hasRemaining()) ch.write(buf)
            }
        }
        decodeStrictly(recoveredFile)
        val recoveredPairs = measureMarkerOffsets(recoveredFile)
        assertEquals(2, recoveredPairs.size)
        for ((vSec, aSec) in recoveredPairs) {
            assertTrue(abs(aSec - vSec) < 0.045, "Recovered A/V marker offset too large: video=$vSec audio=$aSec")
        }
    }

    private data class ParsedSidx(val timescale: Long, val earliestPts: Long, val entries: List<Pair<Long, Long>>)

    private data class ParsedMp4Boxes(
        val mvhdDurationUs: Long,
        val tfdtTimes: List<Long>,
        val trunDurations: List<Long>,
        val tfraTimes: List<Long>,
        val sidx: ParsedSidx?,
        val sidxCount: Int,
    )

    private fun inspectMp4Boxes(bytes: ByteArray): ParsedMp4Boxes {
        var mvhdDur = 0L
        val tfdtTimes = ArrayList<Long>()
        val trunDurations = ArrayList<Long>()
        val tfraTimes = ArrayList<Long>()
        var parsedSidx: ParsedSidx? = null
        var sidxCount = 0

        fun readU32(off: Int): Long = ((bytes[off].toLong() and 0xFF) shl 24) or
            ((bytes[off + 1].toLong() and 0xFF) shl 16) or
            ((bytes[off + 2].toLong() and 0xFF) shl 8) or
            (bytes[off + 3].toLong() and 0xFF)

        fun readU64(off: Int): Long = (readU32(off) shl 32) or readU32(off + 4)

        fun walk(start: Int, end: Int) {
            var pos = start
            while (pos + 8 <= end) {
                val size32 = readU32(pos)
                val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
                val headerSize = if (size32 == 1L) 16 else 8
                val boxSize = if (size32 == 1L) readU64(pos + 8).toInt() else size32.toInt()
                if (boxSize < headerSize || pos + boxSize > end) break
                val payload = pos + headerSize
                val boxEnd = pos + boxSize
                when (type) {
                    "moov", "moof", "traf", "mfra" -> walk(payload, boxEnd)
                    "mvhd" -> if (bytes[payload].toInt() == 1) mvhdDur = readU64(payload + 24)
                    "tfdt" -> tfdtTimes.add(if (bytes[payload].toInt() == 1) readU64(payload + 4) else readU32(payload + 4))
                    "trun" -> {
                        val flags = ((bytes[payload + 1].toInt() and 0xFF) shl 16) or
                            ((bytes[payload + 2].toInt() and 0xFF) shl 8) or
                            (bytes[payload + 3].toInt() and 0xFF)
                        val count = readU32(payload + 4).toInt()
                        var idx = payload + 8
                        if (flags and 0x000001 != 0) idx += 4
                        if (flags and 0x000004 != 0) idx += 4
                        val hasDur = flags and 0x000100 != 0
                        val stride = (if (hasDur) 4 else 0) +
                            (if (flags and 0x000200 != 0) 4 else 0) +
                            (if (flags and 0x000400 != 0) 4 else 0) +
                            (if (flags and 0x000800 != 0) 4 else 0)
                        if (hasDur) {
                            repeat(count) {
                                trunDurations.add(readU32(idx))
                                idx += stride
                            }
                        }
                    }
                    "tfra" -> {
                        val version = bytes[payload].toInt() and 0xFF
                        val entryCount = readU32(payload + 12).toInt()
                        var idx = payload + 16
                        repeat(entryCount) {
                            val t = if (version == 1) readU64(idx) else readU32(idx)
                            tfraTimes.add(t)
                            idx += if (version == 1) 19 else 11
                        }
                    }
                    "sidx" -> {
                        sidxCount++
                        val version = bytes[payload].toInt() and 0xFF
                        val timescale = readU32(payload + 8)
                        val ept = if (version == 1) readU64(payload + 12) else readU32(payload + 12)
                        var idx = if (version == 1) payload + 28 else payload + 20
                        val refCount = ((bytes[idx + 2].toInt() and 0xFF) shl 8) or (bytes[idx + 3].toInt() and 0xFF)
                        idx += 4
                        val entries = ArrayList<Pair<Long, Long>>(refCount)
                        repeat(refCount) {
                            val refSize = readU32(idx) and 0x7FFF_FFFFL
                            val subDur = readU32(idx + 4)
                            entries.add(refSize to subDur)
                            idx += 12
                        }
                        parsedSidx = ParsedSidx(timescale, ept, entries)
                    }
                }
                pos = boxEnd
            }
        }
        walk(0, bytes.size)
        return ParsedMp4Boxes(mvhdDur, tfdtTimes, trunDurations, tfraTimes, parsedSidx, sidxCount)
    }

    /** Wraps a [FileChannel] to deliver at most 1 byte per write call (verifies short-write loops). */
    private class OneByteAtATimeChannel(private val delegate: FileChannel) : SeekableByteChannel {
        override fun write(src: ByteBuffer): Int {
            if (!src.hasRemaining()) return 0
            val savedLimit = src.limit()
            src.limit(src.position() + 1)
            val written = delegate.write(src)
            src.limit(savedLimit)
            return written
        }

        override fun read(dst: ByteBuffer): Int = delegate.read(dst)
        override fun position(): Long = delegate.position()
        override fun position(newPosition: Long): SeekableByteChannel {
            delegate.position(newPosition)
            return this
        }
        override fun size(): Long = delegate.size()
        override fun truncate(size: Long): SeekableByteChannel {
            delegate.truncate(size)
            return this
        }
        override fun isOpen(): Boolean = delegate.isOpen
        override fun close() = delegate.close()
    }

    /** Wraps a [FileChannel] and throws ENOSPC once writes would grow the file past [maxBytes]. */
    private class LimitedSeekableChannel(private val delegate: FileChannel, private val maxBytes: Long) : SeekableByteChannel {
        override fun write(src: ByteBuffer): Int {
            val pos = delegate.position()
            val remaining = src.remaining()
            // Allow in-place overwrites (like patching mehd inside existing bytes), block growth past maxBytes.
            if (pos + remaining > maxBytes && pos + remaining > delegate.size()) {
                val allowed = (maxBytes - pos).coerceAtLeast(0L).toInt()
                if (allowed > 0) {
                    val savedLimit = src.limit()
                    src.limit(src.position() + allowed)
                    delegate.write(src)
                    src.limit(savedLimit)
                }
                throw IOException("No space left on device")
            }
            return delegate.write(src)
        }

        override fun read(dst: ByteBuffer): Int = delegate.read(dst)

        override fun position(): Long = delegate.position()

        override fun position(newPosition: Long): SeekableByteChannel {
            delegate.position(newPosition)
            return this
        }

        override fun size(): Long = delegate.size()

        override fun truncate(size: Long): SeekableByteChannel {
            delegate.truncate(size)
            return this
        }

        override fun isOpen(): Boolean = delegate.isOpen

        override fun close() = delegate.close()
    }
}
