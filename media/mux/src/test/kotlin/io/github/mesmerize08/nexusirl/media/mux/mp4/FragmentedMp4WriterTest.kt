package io.github.mesmerize08.nexusirl.media.mux.mp4

import io.github.mesmerize08.nexusirl.media.mux.ByteReader
import io.github.mesmerize08.nexusirl.media.mux.testing.Ffmpeg
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.assertAll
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

    private fun generateReorderedVideo(dir: File, hevc: Boolean, seconds: Int = 6, gop: Int = 60): ReorderedVideo {
        val aac = File(dir, "src_bf.aac")
        val bsf = if (hevc) "hevc_mp4toannexb" else "h264_mp4toannexb"
        val fmt = if (hevc) "hevc" else "h264"
        val mp4Aud = File(dir, if (hevc) "src_hevc_bf_aud.mp4" else "src_avc_bf_aud.mp4")
        val audCodecArgs = if (hevc) {
            listOf("-c:v", "libx265", "-x265-params", "aud=1:bframes=2:keyint=$gop:min-keyint=$gop:scenecut=0:log-level=error")
        } else {
            listOf(
                "-c:v", "libx264", "-bf", "2", "-g", "$gop", "-keyint_min", "$gop", "-sc_threshold", "0",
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

        // Test 60 cut points: mid-moof and mid-mdat after every fragment, the rest at random offsets.
        val rng = Random(42)
        val firstFragmentEnd = fragmentEnds[0].toInt()
        val cutPoints = LinkedHashSet<Int>()
        for (end in fragmentEnds) {
            val e = end.toInt()
            if (e + 12 < fullBytes.size) cutPoints.add(e + 12)
            if (e + 200 < fullBytes.size) cutPoints.add(e + 200)
            if (e + 4096 < fullBytes.size) cutPoints.add(e + 4096)
        }
        while (cutPoints.size < 60) {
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

            // 2. For ALL 60 cuts (including cuts right inside a partial moof/trun), tail repair
            //    trims cleanly to the last complete fragment and passes strict ffmpeg decode.
            FileChannel.open(cutFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch)
            }
            val expectedTrimmedSize = if (cut >= fragmentEnds.last()) {
                // The 8-byte marker between the last fragment and the mfra is a whole box of its own.
                when {
                    cut == fullBytes.size -> fullBytes.size.toLong()
                    cut >= fragmentEnds.last() + 8L -> fragmentEnds.last() + 8L
                    else -> fragmentEnds.last()
                }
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
            val writer = FragmentedMp4Writer(ch, targetFragmentDurationUs = 2_000_000L, syncOnFlush = false)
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

        // First measure how big 2 fragments (~2 s) are.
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

        // File must have been rolled back cleanly to the exact end of fragment 2 (plus the empty box that
        // closes the index) and decode strictly.
        assertEquals(boundaries[1] + 8L, fullFile.length())
        decodeStrictly(fullFile)
        val info = probe(fullFile)
        assertTrue(info.streams["video"]!!.second >= 58, "Expected ~2s (~60 frames), got ${info.streams["video"]}")
        assertTrue(info.formatDurationSec >= 1.9, "Expected ~2s duration, got ${info.formatDurationSec}")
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
            // Expect tkhd+mdhd for both tracks (4) + mvhd (1) + mehd (1) + index end marker (1) + staged sidx (2) = 9 patches.
            assertEquals(9, patches.size)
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
        val stage1 = patches[patches.size - 2] // sidx body at slotOffset + 8
        val stage2 = patches[patches.size - 1] // the four type bytes at slotOffset + 4
        assertEquals(stage1.offset - 4L, stage2.offset)
        assertEquals("sidx", stage2.bytes.toString(Charsets.US_ASCII), "The switch must not touch the size of the slot")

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

        // 2. After Stage 1 is synced, interrupt Stage 2 at EVERY byte.
        val afterStage1 = baseBytes.copyOf()
        stage1.bytes.copyInto(afterStage1, destinationOffset = stage1.offset.toInt())
        for (cut in 0..stage2.bytes.size) {
            val copy = afterStage1.copyOf()
            stage2.bytes.copyInto(copy, destinationOffset = stage2.offset.toInt(), startIndex = 0, endIndex = cut)
            val probeFile = File(dir, "stage2_cut_$cut.mp4").apply { writeBytes(copy) }
            decodeStrictly(probeFile)
            val info = probe(probeFile)
            assertEquals(expectedVideo, info.streams["video"]?.second, "Video count lost at Stage 2 cut=$cut")
            assertEquals(expectedAudio, info.streams["audio"]?.second, "Audio count lost at Stage 2 cut=$cut")

            // The next start must find the slot in any of these states and finish the switch.
            FileChannel.open(probeFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                assertTrue(FragmentedMp4TailRepair.inspect(ch) is FragmentedMp4TailRepair.InspectResult.Complete)
                applyPatches(ch, FragmentedMp4TailRepair.computeDurationPatches(ch))
            }
            assertEquals(1, inspectMp4Boxes(probeFile.readBytes()).sidxCount, "Index not finished after Stage 2 cut=$cut")
            assertEquals(expectedVideo, probe(probeFile).streams["video"]?.second)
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
        // The caps are the last resort behind the time cut, so the time cut is set out of reach here.
        // 1. Duration cap (8 s)
        val timeCapFile = File(dir, "no_keyframe_time_cap.mp4")
        openChannel(timeCapFile).use { ch ->
            val writer = FragmentedMp4Writer(ch, targetFragmentDurationUs = 20_000_000L, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            assertFailsWith<FragmentBufferLimitException> {
                for (i in streams.accessUnits.indices) {
                    val au = streams.accessUnits[i]
                    // Mark only frame 0 as keyframe so the writer has no keyframe to cut at.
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

    private fun applyPatches(channel: FileChannel, patches: List<FragmentedMp4TailRepair.Patch>) {
        for (patch in patches) {
            channel.position(patch.offset)
            val buf = ByteBuffer.wrap(patch.bytes)
            while (buf.hasRemaining()) channel.write(buf)
        }
    }

    private data class ProbedPacket(val ptsSec: Double, val durationSec: Double, val pos: Long, val isKey: Boolean)

    private fun probeVideoPackets(file: File, vararg extraArgs: String): List<ProbedPacket> {
        val (exit, out) = Ffmpeg.run(
            "ffprobe", "-v", "error", *extraArgs, "-select_streams", "v:0",
            "-show_entries", "packet=pts_time,duration_time,pos,flags", "-of", "csv=p=0", file.path,
        )
        assertEquals(0, exit, out)
        return out.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            val parts = line.split(',')
            ProbedPacket(parts[0].toDouble(), parts[1].toDouble(), parts[2].toLong(), parts[3].contains('K'))
        }
    }

    private fun writeReordered(channel: FileChannel, src: ReorderedVideo, stop: Boolean): Int {
        val writer = FragmentedMp4Writer(channel, syncOnFlush = false)
        val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, src.sps, src.pps)
        val at = writer.addAudioTrack(48_000, 2, aacConfig)
        writer.start()
        var ai = 0
        for (pkt in src.packets) {
            while (ai < src.audioFrames.size && ai * 1024L * 1_000_000L / 48_000L <= pkt.ptsUs) {
                writer.writeSample(at, src.audioFrames[ai], ai * 1024L * 1_000_000L / 48_000L, true)
                ai++
            }
            writer.writeSample(vt, pkt.data, pkt.ptsUs, pkt.isKey)
        }
        if (stop) writer.stop()
        return writer.flushedFragments
    }

    private fun picturesFrom(file: File, sec: Double): List<String> {
        val (exit, out) = Ffmpeg.run(
            "ffmpeg", "-nostdin", "-v", "error", "-ss", "$sec", "-i", file.path, "-an", "-f", "framemd5", "-",
        )
        assertEquals(0, exit, out)
        val pictures = out.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringAfterLast(',').trim() }
        assertTrue(pictures.isNotEmpty(), "No picture at $sec in ${file.name}")
        return pictures
    }

    /** The index must add up to the real length and every entry must begin with a keyframe. */
    private fun assertTruthfulIndex(file: File, label: String): ParsedSidx {
        val packets = probeVideoPackets(file)
        val sidx = checkNotNull(inspectMp4Boxes(file.readBytes()).sidx) { "$label: missing sidx" }
        val scale = sidx.timescale.toDouble()
        val firstPts = packets.minOf { it.ptsSec }
        val lastEnd = packets.maxOf { it.ptsSec + it.durationSec }
        assertEquals(lastEnd - firstPts, sidx.entries.sumOf { it.second } / scale, 0.002, "$label: index length")
        var offset = sidx.firstReferenceOffset
        var startSec = sidx.earliestPts / scale
        for ((i, entry) in sidx.entries.withIndex()) {
            assertEquals(0x9000_0000L, sidx.sapFields[i], "$label: entry $i")
            val first = packets.filter { it.pos in offset until offset + entry.first }.minBy { it.pos }
            assertTrue(first.isKey, "$label: entry $i claims a keyframe but starts with $first")
            assertEquals(first.ptsSec, startSec, 0.002, "$label: start of entry $i")
            offset += entry.first
            startSec += entry.second / scale
        }
        // Seeking must give exactly the pictures that FFmpeg finds in the same video as an ordinary MP4.
        // Comparing against a list of packets is not enough: a player may seek well and then skip fragments.
        val plain = File(file.parentFile, "${file.nameWithoutExtension}_plain.mp4")
        val (exit, out) = Ffmpeg.run("ffmpeg", "-nostdin", "-v", "error", "-y", "-i", file.path, "-c", "copy", plain.path)
        assertEquals(0, exit, out)
        for (sec in listOf(0.9, 2.0, 2.9, 3.0, 3.1, 4.4, 5.9, 6.1, 7.4)) {
            assertEquals(picturesFrom(plain, sec), picturesFrom(file, sec), "$label: pictures after seeking to $sec")
        }
        return sidx
    }

    @Test
    fun missingFramesBetweenBFramesDoNotMoveThePictureAwayFromTheSound(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        // An even start, then a camera that leaves out up to nine frames at a time.
        val src = generateReorderedVideo(dir, hevc = false, seconds = 9, gop = 90)
        val gaps = longArrayOf(1, 1, 3, 1, 10, 1, 2, 1, 1, 5, 1)
        var timeUs = 0L
        val timeOf = src.packets.map { it.ptsUs }.sorted().withIndex().associate { (i, ptsUs) ->
            val own = timeUs
            timeUs += (if (i < 30) 1L else gaps[i % gaps.size]) * 33_333L
            ptsUs to own
        }
        val uneven = src.copy(packets = src.packets.map { it.copy(ptsUs = timeOf.getValue(it.ptsUs)) })
        val file = File(dir, "uneven.mp4")
        assertTrue(openChannel(file).use { writeReordered(it, uneven, stop = true) } > 9)

        decodeStrictly(file)
        val (exit, out) = Ffmpeg.run(
            "ffprobe",
            "-v",
            "error",
            "-show_entries",
            "packet=codec_type,pts_time,dts_time",
            "-of",
            "csv=p=0",
            file.path,
        )
        assertEquals(0, exit, out)
        val packets = out.lines().map { it.trim().split(',') }.filter { it.size >= 3 }
        val firstSoundSec = packets.first { it[0] == "audio" }[1].toDouble()
        val pictures = packets.filter { it[0] == "video" }
        assertEquals(uneven.packets.size, pictures.size)
        for ((i, picture) in pictures.withIndex()) {
            val ptsSec = picture[1].toDouble()
            assertTrue(picture[2].toDouble() <= ptsSec, "Picture $i is decoded after it is shown: $picture")
            // Sound starts at 0 in the source, so this is the distance between picture and sound.
            assertEquals(uneven.packets[i].ptsUs / 1_000_000.0, ptsSec - firstSoundSec, 0.002, "Picture $i against the sound")
        }
    }

    /** Writes numbered pictures and sound in the order given and checks what is in the file against it. */
    private inner class HeldCut(
        private val file: File,
        maxPendingBytes: Long = FragmentedMp4Writer.DEFAULT_MAX_PENDING_FRAGMENT_BYTES,
        private val codec: Mp4VideoCodec = Mp4VideoCodec.AVC,
    ) : AutoCloseable {
        private val channel = openChannel(file)
        private val picturesUs = ArrayList<Long>()
        private val soundUs = ArrayList<Long>()
        val writer = FragmentedMp4Writer(channel, syncOnFlush = false, maxPendingFragmentBytes = maxPendingBytes)
        private val video = if (codec == Mp4VideoCodec.AVC) {
            writer.addVideoTrack(codec, 640, 360, listOf(byteArrayOf(0x67, 0x42, 0x10, 0x1F)), listOf(byteArrayOf(0x68, 0x42)))
        } else {
            writer.addVideoTrack(
                codec,
                640,
                360,
                listOf(byteArrayOf(0x42, 0x01) + ByteArray(20) { 1 }),
                listOf(byteArrayOf(0x44, 0x01, 1)),
                listOf(byteArrayOf(0x40, 0x01, 1)),
            )
        }
        private val audio = writer.addAudioTrack(48_000, 2, aacConfig)

        init {
            writer.start()
        }

        fun picture(millis: Int, key: Boolean = false, bytes: Int = 10) {
            val type = when {
                codec == Mp4VideoCodec.AVC -> byteArrayOf(if (key) 0x65 else 0x41)
                // CRA: pictures after it may be shown before it.
                else -> byteArrayOf(if (key) 0x2A else 0x02, 0x01)
            }
            val data = byteArrayOf(0, 0, 0, 1) + type + ByteArray(bytes) { 0x55 } + sampleNumber(picturesUs.size)
            writer.writeSample(video, data, millis * 1_000L, key)
            picturesUs.add(millis * 1_000L)
        }

        /** All sound that starts before [millis] and is not written yet. */
        fun soundUntil(millis: Int, bytes: Int = 10) {
            while (soundUs.size * 1024L * 1_000L / 48L < millis * 1_000L) {
                val startUs = soundUs.size * 1024L * 1_000L / 48L
                writer.writeSample(audio, ByteArray(bytes) { 0x55 } + sampleNumber(soundUs.size), startUs, true)
                soundUs.add(startUs)
            }
        }

        fun samples() = readSamples(file.readBytes(), video)

        /** Everything is there once and in order, and no picture is moved against the sound. */
        fun assertTruthful(): List<ReadSample> {
            val pictures = samples()
            val sound = readSamples(file.readBytes(), audio)
            assertEquals(picturesUs.indices.toList(), pictures.map { it.id })
            assertEquals(soundUs.indices.toList(), sound.map { it.id })
            for (picture in pictures) {
                assertTrue(picture.dts <= picture.pts, "Decoded after it is shown: $picture")
            }
            for ((previous, next) in pictures.zipWithNext()) {
                assertTrue(next.dts > previous.dts, "Decode times do not rise: $previous, $next")
            }
            // Pictures have 90 ticks per ms; the first sound is at 0.
            val soundStartUs = sound.first().pts * 1_000L / 48L
            for (picture in pictures) {
                assertEquals(
                    picturesUs[picture.id].toDouble(),
                    picture.pts * 100.0 / 9.0 - soundStartUs,
                    30.0,
                    "Picture against the sound: $picture",
                )
            }
            for (sample in sound) {
                assertEquals(soundUs[sample.id].toDouble(), sample.pts * 1_000.0 / 48.0 - soundStartUs, 30.0, "Sound: $sample")
            }
            return pictures
        }

        override fun close() = channel.close()
    }

    @Test
    fun firstBFrameRightAfterACutIsNotDecodedAfterItIsShown(@TempDir dir: File) {
        HeldCut(File(dir, "reordering_at_the_cut.mp4")).use { recording ->
            // In order up to 960 ms. The next picture ends the fragment and is the first one that is
            // shown after a later one.
            for (millis in 0..960 step 40) {
                recording.soundUntil(millis)
                recording.picture(millis, key = millis == 0)
            }
            recording.soundUntil(1_400)
            recording.picture(1_400)
            for (millis in listOf(1_000, 1_480, 1_440, 1_560, 1_520)) {
                recording.soundUntil(millis)
                recording.picture(millis)
            }
            recording.writer.stop()
            val pictures = recording.assertTruthful()
            assertEquals(2, recording.writer.flushedFragments)
            assertEquals(25, pictures.indexOfFirst { it.fragment == 1 }, "The cut is not where the first picture is shown late")
        }
    }

    @Test
    fun pictureShownBeforeTheHevcKeyFrameInFrontOfItIsNotDecodedTooLate(@TempDir dir: File) {
        // Once as the first picture that is shown after a later one, once with B-frames from the start.
        val inOrder = (0..960 step 40).toList()
        val reordered = listOf(0) + (40..960 step 80).flatMap { listOf(it + 40, it) }
        for ((name, before) in listOf("in_order" to inOrder, "reordered" to reordered)) {
            HeldCut(File(dir, "$name.mp4"), codec = Mp4VideoCodec.HEVC).use { recording ->
                for (millis in before) {
                    recording.soundUntil(millis)
                    recording.picture(millis, key = millis == 0)
                }
                recording.soundUntil(1_400)
                recording.picture(1_400, key = true)
                for (millis in listOf(1_000, 1_480, 1_440, 1_560, 1_520)) {
                    recording.soundUntil(millis)
                    recording.picture(millis)
                }
                recording.writer.stop()
                val pictures = recording.assertTruthful()
                assertEquals(2, recording.writer.flushedFragments, name)
                assertEquals(
                    before.size,
                    pictures.indexOfFirst {
                        it.fragment == 1
                    },
                    "$name: the fragment does not start with the keyframe",
                )
            }
        }
    }

    @Test
    fun soundDoesNotForceOutAPictureThatALateOneMayPrecede(@TempDir dir: File) {
        // The sound runs on for 2 s before the next picture comes. That one is shown before the last picture, or after it.
        val inOrder = (0..960 step 40).toList()
        val reordered = listOf(0) + (40..960 step 80).flatMap { listOf(it + 40, it) }
        val shown = listOf(
            Triple("late", inOrder + 1_400, listOf(1_000, 1_480, 1_440)),
            Triple("in_order", inOrder + 1_400, listOf(1_440, 1_480)),
            Triple("late_before_the_cut", inOrder.filter { it <= 400 } + 600, listOf(440, 680, 640)),
            Triple("reordered", reordered + 1_080, listOf(1_000, 1_040, 1_160, 1_120)),
        )
        val checks = Mp4VideoCodec.entries.flatMap { codec ->
            shown.map { (name, before, after) ->
                {
                    HeldCut(File(dir, "${codec}_$name.mp4"), codec = codec).use { recording ->
                        for (millis in before) {
                            recording.picture(millis, key = millis == 0 || millis == 1_400 && codec == Mp4VideoCodec.HEVC)
                        }
                        recording.soundUntil(2_010)
                        after.forEach { recording.picture(it) }
                        recording.writer.stop()
                        val pictures = recording.assertTruthful()
                        if (name == "in_order") {
                            for ((picture, next) in pictures.zipWithNext()) {
                                assertEquals(next.pts - picture.pts, picture.duration, "$codec: hole after $picture")
                            }
                        }
                    }
                }
            }
        }
        assertAll(checks)
    }

    @Test
    fun aKeyframeRightAfterAHeldCutDoesNotDelayIt(@TempDir dir: File) {
        for (codec in Mp4VideoCodec.entries) {
            HeldCut(File(dir, "keyframe_after_$codec.mp4"), codec = codec).use { recording ->
                for (millis in 0..1_000 step 40) {
                    recording.soundUntil(millis)
                    recording.picture(millis, key = millis == 0)
                }
                recording.picture(1_040, key = true)
                assertEquals(1, recording.writer.flushedFragments, "$codec")
                // The keyframe begins a fragment of its own, so that players can seek to it.
                recording.writer.stop()
                val pictures = recording.assertTruthful()
                assertEquals(listOf(0, 25, 26), pictures.distinctBy { it.fragment }.map { it.id }, "$codec")
            }
        }
    }

    @Test
    fun aKeyframeEndsTheFragmentAsSoonAsALaterPictureArrives(@TempDir dir: File) {
        for (codec in Mp4VideoCodec.entries) {
            HeldCut(File(dir, "keyframe_$codec.mp4"), codec = codec).use { recording ->
                for (millis in 0..960 step 40) {
                    recording.picture(millis, key = millis == 0)
                }
                recording.picture(1_000, key = true)
                assertEquals(0, recording.writer.flushedFragments, "$codec")
                recording.picture(1_040)
                assertEquals(1, recording.writer.flushedFragments, "$codec")
            }
        }
    }

    @Test
    fun hevcKeyFramesWithoutBFramesLeaveNoHoleBetweenTheFragments(@TempDir dir: File) {
        HeldCut(File(dir, "hevc_in_order.mp4"), codec = Mp4VideoCodec.HEVC).use { recording ->
            for (millis in (0..2_960 step 40) + listOf(3_400, 3_440, 4_000, 4_400, 4_440, 5_000, 5_040)) {
                recording.soundUntil(millis)
                recording.picture(millis, key = millis % 1_000 == 0)
            }
            recording.writer.stop()
            val pictures = recording.assertTruthful()
            assertEquals(6, recording.writer.flushedFragments)
            for ((picture, next) in pictures.zipWithNext()) {
                assertEquals(picture.pts, picture.dts)
                assertEquals(next.pts - picture.pts, picture.duration, "Hole after $picture")
            }
        }
    }

    @Test
    fun cutsWithoutBFramesLeaveNoHoleBetweenTheFragments(@TempDir dir: File) {
        HeldCut(File(dir, "in_order.mp4")).use { recording ->
            // Even pictures, then a camera that leaves some out, also around the cuts.
            val times = (0..2_960 step 40) + listOf(3_400, 3_440, 3_640, 4_040, 4_440, 4_480, 5_600, 5_640, 5_680, 6_800)
            for (millis in times) {
                recording.soundUntil(millis)
                recording.picture(millis, key = millis == 0)
            }
            recording.writer.stop()
            val pictures = recording.assertTruthful()
            assertTrue(recording.writer.flushedFragments >= 5, "${recording.writer.flushedFragments} fragments")
            for ((picture, next) in pictures.zipWithNext()) {
                assertEquals(picture.pts, picture.dts)
                assertEquals(next.pts - picture.pts, picture.duration, "Hole after $picture")
            }
        }
    }

    @Test
    fun aHeldCutPutsAtMostOneMorePictureAtRisk(@TempDir dir: File) {
        for (codec in Mp4VideoCodec.entries) {
            HeldCut(File(dir, "at_risk_$codec.mp4"), codec = codec).use { recording ->
                for (millis in 0..6_000 step 40) {
                    recording.soundUntil(millis)
                    recording.picture(millis, key = millis == 0 || codec == Mp4VideoCodec.HEVC && millis % 1_000 == 0)
                    // What a crash would leave now.
                    val writtenUntil = recording.samples().lastOrNull()?.let { (it.pts + it.duration) / 90L } ?: 0L
                    assertTrue(millis - writtenUntil <= 1_000L, "$codec: at $millis ms the file ends at $writtenUntil ms")
                }
            }
        }
    }

    @Test
    fun everythingIsWrittenOnceWhateverComesWhileACutIsHeld(@TempDir dir: File) {
        // The cut waits at an ordinary picture, or at a keyframe with HEVC.
        fun check(
            name: String,
            maxPendingBytes: Long = FragmentedMp4Writer.DEFAULT_MAX_PENDING_FRAGMENT_BYTES,
            atHevcKeyFrame: Boolean = false,
            then: HeldCut.() -> Unit,
        ) {
            val codec = if (atHevcKeyFrame) Mp4VideoCodec.HEVC else Mp4VideoCodec.AVC
            HeldCut(File(dir, "$name.mp4"), maxPendingBytes, codec).use { recording ->
                for (millis in 0..1_000 step 40) {
                    recording.soundUntil(millis)
                    recording.picture(millis, key = millis == 0 || atHevcKeyFrame && millis == 1_000)
                }
                assertEquals(0, recording.writer.flushedFragments, "$name: the cut is not held")
                recording.then()
                recording.writer.stop()
                val pictures = recording.assertTruthful()
                for ((picture, next) in pictures.zipWithNext()) {
                    assertTrue(picture.dts + picture.duration <= next.dts, "$name: $picture overlaps $next")
                }
            }
        }
        check("stop") {}
        check("keyframe") {
            soundUntil(1_040)
            picture(1_040, key = true)
            assertEquals(1, writer.flushedFragments)
            picture(1_080)
            // The keyframe begins a fragment, however short that leaves the one before it.
            assertEquals(2, writer.flushedFragments)
        }
        check("next cut") {
            for (millis in listOf(2_000, 3_000, 4_000)) {
                soundUntil(millis)
                picture(millis)
            }
            assertEquals(3, writer.flushedFragments)
        }
        check("stalled video") {
            soundUntil(5_000)
            assertTrue(writer.flushedFragments >= 3, "${writer.flushedFragments} fragments")
            picture(5_000)
            picture(5_040)
        }
        check("sound over the limit", maxPendingBytes = 4_000L) {
            soundUntil(1_200, bytes = 320)
            assertEquals(1, writer.flushedFragments)
            picture(1_200)
            picture(1_160)
        }
        check("hevc stop", atHevcKeyFrame = true) {}
        check("hevc picture", atHevcKeyFrame = true) {
            picture(1_040)
            assertEquals(1, writer.flushedFragments)
        }
        check("hevc two keyframes", atHevcKeyFrame = true) {
            picture(1_040, key = true)
            assertEquals(1, writer.flushedFragments)
            soundUntil(2_000)
            picture(2_000, key = true)
            picture(2_040, key = true)
            assertEquals(2, writer.flushedFragments)
        }
        check("hevc stalled video", atHevcKeyFrame = true) {
            soundUntil(5_000)
            assertTrue(writer.flushedFragments >= 3, "${writer.flushedFragments} fragments")
            picture(5_000, key = true)
            picture(5_040)
        }
        check("hevc sound over the limit", maxPendingBytes = 4_000L, atHevcKeyFrame = true) {
            soundUntil(1_200, bytes = 320)
            assertEquals(1, writer.flushedFragments)
            picture(1_200)
            picture(1_160)
        }
    }

    @Test
    fun aPictureTooBigToHoldTheCutForDoesNotEndTheRecording(@TempDir dir: File) {
        for (codec in Mp4VideoCodec.entries) {
            HeldCut(File(dir, "big_picture_$codec.mp4"), maxPendingBytes = 4_000L, codec = codec).use { recording ->
                for (millis in 0..960 step 40) {
                    recording.soundUntil(millis)
                    recording.picture(millis, key = millis == 0)
                }
                recording.picture(1_000, key = codec == Mp4VideoCodec.HEVC, bytes = 3_500)
                assertEquals(1, recording.writer.flushedFragments)
                recording.picture(1_040)
                recording.writer.stop()
                recording.assertTruthful()
            }
        }
    }

    @Test
    fun fragmentsBetweenDistantKeyframesKeepATruthfulIndex(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        // Keyframes 3 s apart with B-frames: most fragments start in the middle of a GOP and
        // neighbouring fragments overlap in presentation time.
        val src = generateReorderedVideo(dir, hevc = false, seconds = 9, gop = 90)
        val stopped = File(dir, "long_gop_stopped.mp4")
        val fragments = openChannel(stopped).use { writeReordered(it, src, stop = true) }
        assertTrue(fragments in 9..11, "Expected about one fragment per second, got $fragments")

        decodeStrictly(stopped)
        val packets = probeVideoPackets(stopped)
        assertEquals(src.packets.size, packets.size)
        val base = packets[0].ptsSec - src.packets[0].ptsUs / 1_000_000.0
        for (i in packets.indices) {
            assertEquals(src.packets[i].ptsUs / 1_000_000.0 + base, packets[i].ptsSec, 0.002, "PTS of packet $i changed")
        }
        assertEquals(3, assertTruthfulIndex(stopped, "stopped").entries.size)

        // The same recording killed after its last whole fragment and repaired.
        val killed = File(dir, "long_gop_killed.mp4")
        openChannel(killed).use { ch ->
            assertTrue(writeReordered(ch, src, stop = false) >= 8)
            applyPatches(ch, FragmentedMp4TailRepair.computeDurationPatches(ch))
        }
        decodeStrictly(killed)
        assertEquals(3, assertTruthfulIndex(killed, "repaired").entries.size)
    }

    @Test
    fun indexCountsOverlappingGroupsOfPicturesOnce(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        // Camera frames do not come evenly. With B-frames the last picture of a group then ends after
        // the next keyframe starts, by its decode duration.
        val even = generateReorderedVideo(dir, hevc = false, seconds = 9, gop = 30)
        val src = even.copy(packets = even.packets.map { it.copy(ptsUs = it.ptsUs + if ((it.ptsUs / 33_000L) % 2L == 1L) 15_000L else 0L) })
        val stopped = File(dir, "uneven_stopped.mp4")
        openChannel(stopped).use { writeReordered(it, src, stop = true) }
        val packets = probeVideoPackets(stopped)
        val keys = packets.indices.filter { packets[it].isKey }
        assertTrue(
            keys.drop(1).any { k -> packets.take(k).maxOf { it.ptsSec + it.durationSec } > packets[k].ptsSec + 0.005 },
            "The test video must have overlapping groups",
        )
        assertTruthfulIndex(stopped, "stopped")

        val killed = File(dir, "uneven_killed.mp4")
        openChannel(killed).use { ch ->
            writeReordered(ch, src, stop = false)
            applyPatches(ch, FragmentedMp4TailRepair.computeDurationPatches(ch))
        }
        assertTruthfulIndex(killed, "repaired")
    }

    @Test
    fun recordingGoesOnInOneSecondFragmentsWithoutAnotherKeyframe(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val src = generateReorderedVideo(dir, hevc = false, seconds = 10, gop = 300)
        val file = File(dir, "single_keyframe.mp4")
        openChannel(file).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, src.sps, src.pps)
            writer.start()
            var lastFlushed = 0
            var flushedUpToUs = 0L
            var highestUs = 0L
            for (pkt in src.packets) {
                writer.writeSample(vt, pkt.data, pkt.ptsUs, pkt.isKey)
                if (writer.flushedFragments != lastFlushed) {
                    lastFlushed = writer.flushedFragments
                    flushedUpToUs = highestUs
                }
                highestUs = maxOf(highestUs, pkt.ptsUs)
                assertTrue(highestUs - flushedUpToUs <= 1_200_000L, "Unwritten footage grew to ${highestUs - flushedUpToUs} us")
            }
            writer.stop()
            assertTrue(writer.flushedFragments >= 9)
        }
        decodeStrictly(file)
        assertEquals(src.packets.size, probe(file).streams["video"]!!.second)
        assertEquals(1, assertTruthfulIndex(file, "single keyframe").entries.size)
    }

    @Test
    fun soundIsStillWrittenWhenVideoStalls(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 10)
        val file = File(dir, "video_stalls.mp4")
        openChannel(file).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            val at = writer.addAudioTrack(48_000, 2, aacConfig)
            writer.start()
            val fragmentsAtSecond = IntArray(11)
            streams.forEachInterleaved(
                video = { au, sec -> if (sec < 1.5) writer.writeSample(vt, au.data, Math.round(sec * 1_000_000.0), au.isIdr) },
                audio = { frame, sec ->
                    writer.writeSample(at, frame, Math.round(sec * 1_000_000.0), true)
                    fragmentsAtSecond[sec.toInt()] = writer.flushedFragments
                },
            )
            // No stop(): what is on disk now is what a crash would leave.
            assertTrue(fragmentsAtSecond[9] - fragmentsAtSecond[3] >= 5, fragmentsAtSecond.joinToString())
        }
        decodeStrictly(file)
        val info = probe(file)
        // The last two of the 45 wait for the pictures after them: a later one may be shown before the last.
        assertEquals(43, info.streams["video"]!!.second)
        assertTrue(info.formatDurationSec >= 8.5, "Sound lost: ${info.formatDurationSec}")
    }

    @Test
    fun wrongBoxSizeInTheMiddleIsNotTakenForACutOffEnd(@TempDir dir: File) {
        assumeTrue(Ffmpeg.available)
        val streams = Ffmpeg.generateElementaryStreams(dir, seconds = 6)
        val file = File(dir, "wrong_size.mp4")
        openChannel(file).use { ch ->
            val writer = FragmentedMp4Writer(ch, syncOnFlush = false)
            val vt = writer.addVideoTrack(Mp4VideoCodec.AVC, 640, 360, listOf(streams.sps), listOf(streams.pps))
            writer.start()
            for (i in streams.accessUnits.indices) {
                writer.writeSample(vt, streams.accessUnits[i].data, i * 1_000_000L / 30L, streams.accessUnits[i].isIdr)
            }
        }
        val good = file.readBytes()
        val offsets = HashMap<String, ArrayList<Int>>()
        var pos = 0
        while (pos + 8 <= good.size) {
            offsets.getOrPut(String(good, pos + 4, 4, Charsets.US_ASCII)) { ArrayList() }.add(pos)
            pos += ByteBuffer.wrap(good).getInt(pos)
        }
        val mdat = offsets.getValue("mdat")[1]
        val moof = offsets.getValue("moof")[1]
        val nextMoof = offsets.getValue("moof")[3]
        val cases = mapOf(
            "mdat past the end of the file" to (mdat to good.size),
            "mdat swallowing the next fragment" to (mdat to nextMoof - mdat),
            "moof past the end of the file" to (moof to good.size),
        )
        for ((label, change) in cases) {
            val bad = good.copyOf()
            ByteBuffer.wrap(bad).putInt(change.first, change.second)
            file.writeBytes(bad)
            FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                val result = FragmentedMp4TailRepair.inspect(ch)
                assertTrue(result is FragmentedMp4TailRepair.InspectResult.Malformed, "$label: $result")
                assertEquals(change.first.toLong(), result.offset, label)
                assertFalse(FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch), label)
            }
            assertTrue(bad.contentEquals(file.readBytes()), "$label: file was changed")
        }
    }

    @Test
    fun indexGroupsSoundWithTheKeyframeItBelongsTo() {
        fun video(start: Long, end: Long, key: Boolean) =
            IndexedFragment(100L, start, end, hasReferenceTrack = true, startsWithSyncSample = key)
        fun sound(start: Long, end: Long) = IndexedFragment(10L, start, end, hasReferenceTrack = false, startsWithSyncSample = false)

        val index = checkNotNull(
            FragmentIndex.build(
                listOf(
                    sound(0, 90),
                    sound(90, 200),
                    video(200, 303, key = true),
                    video(300, 403, key = false),
                    sound(400, 500),
                    video(500, 603, key = true),
                    video(600, 700, key = false),
                ),
            ),
        )
        assertEquals(0L, index.earliestPtsTicks)
        assertEquals(listOf(SegmentIndexEntry(230L, 500L), SegmentIndexEntry(200L, 200L)), index.entries)
        // Players take every entry for a keyframe, so a recording that starts without one gets no index.
        assertEquals(null, FragmentIndex.build(listOf(video(0, 100, key = false), video(100, 200, key = true))))
    }

    private data class ParsedSidx(
        val timescale: Long,
        val earliestPts: Long,
        val entries: List<Pair<Long, Long>>,
        /** File offset the first entry points to. */
        val firstReferenceOffset: Long,
        val sapFields: List<Long>,
    )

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
                        val firstOffset = if (version == 1) readU64(payload + 20) else readU32(payload + 16)
                        val entries = ArrayList<Pair<Long, Long>>(refCount)
                        val sapFields = ArrayList<Long>(refCount)
                        repeat(refCount) {
                            val refSize = readU32(idx) and 0x7FFF_FFFFL
                            val subDur = readU32(idx + 4)
                            entries.add(refSize to subDur)
                            sapFields.add(readU32(idx + 8))
                            idx += 12
                        }
                        parsedSidx = ParsedSidx(timescale, ept, entries, boxEnd + firstOffset, sapFields)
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
