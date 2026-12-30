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

        // 3. Write a fragment with a 15-hour jump after fragment 1 and confirm ffprobe parses 64-bit tfdt cleanly.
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
            // Expect tkhd+mdhd for both tracks (4) + mvhd (1) + mehd (1) + sidx (1) = 7 patches.
            assertEquals(7, patches.size)
            for (patch in patches) {
                ch.position(patch.offset)
                val buf = ByteBuffer.wrap(patch.bytes)
                while (buf.hasRemaining()) ch.write(buf)
            }
        }

        decodeStrictly(crashFile)
        val info = probe(crashFile)
        assertTrue(info.formatDurationSec >= 3.8, "Expected recovered duration >= 3.8s, got ${info.formatDurationSec}")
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
