// Port of MoblinTests/Moblin/Media/HaishinKit/Codec/Video/AdaptiveResolutionSuite.swift @6c649424f
package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.test.Test
import kotlin.test.assertEquals

class UpstreamAdaptiveResolutionSuiteTest {
    private data class Step(val bitrate: Long, val time: Double)

    private data class SizeCase(
        val name: String,
        val bitrate: Long,
        val videoSize: VideoSize = VideoSize(1920, 1080),
        val adaptiveResolution: Boolean = true,
        val thresholdsFactor: Double = 1.0,
        val expected: VideoSize,
    )

    private data class ChangeCase(
        val name: String,
        val steps: List<Step>,
        val bitrate: Long,
        val time: Double,
        val adaptiveResolution: Boolean = true,
        val expected: VideoSize,
    )

    private fun makeAdaptiveResolution(steps: List<Step>): AdaptiveResolution {
        val adaptive = AdaptiveResolution()
        val thresholds = AdaptiveResolutionThresholds.fromFactor(1.0)
        for (step in steps) {
            adaptive.update(
                configuredSize = VideoSize(1920, 1080),
                bitrate = step.bitrate,
                enabled = true,
                thresholds = thresholds,
                presentationTimeSeconds = step.time,
            )
        }
        return adaptive
    }

    @Test
    fun sizeCases() {
        val cases = listOf(
            SizeCase("Just below 160p threshold", bitrate = 99_999, expected = VideoSize(284, 160)),
            SizeCase("At 160p threshold", bitrate = 100_000, expected = VideoSize(640, 360)),
            SizeCase("Just below 360p threshold", bitrate = 249_999, expected = VideoSize(640, 360)),
            SizeCase("At 360p threshold", bitrate = 250_000, expected = VideoSize(854, 480)),
            SizeCase("Just below 480p threshold", bitrate = 499_999, expected = VideoSize(854, 480)),
            SizeCase("At 480p threshold", bitrate = 500_000, expected = VideoSize(1280, 720)),
            SizeCase("Just below 720p threshold", bitrate = 749_999, expected = VideoSize(1280, 720)),
            SizeCase("At 720p threshold", bitrate = 750_000, expected = VideoSize(1920, 1080)),
            SizeCase(
                "4K just below 1080p threshold",
                bitrate = 1_499_999,
                videoSize = VideoSize(3840, 2160),
                expected = VideoSize(1920, 1080),
            ),
            SizeCase("4K at 1080p threshold", bitrate = 1_500_000, videoSize = VideoSize(3840, 2160), expected = VideoSize(3840, 2160)),
            SizeCase("Portrait", bitrate = 300_000, videoSize = VideoSize(1080, 1920), expected = VideoSize(480, 854)),
            SizeCase(
                "Never larger than 720p stream",
                bitrate = 1_000_000,
                videoSize = VideoSize(1280, 720),
                expected = VideoSize(1280, 720),
            ),
            SizeCase("Never larger than 360p stream", bitrate = 600_000, videoSize = VideoSize(640, 360), expected = VideoSize(640, 360)),
            SizeCase("Just below 160p threshold with factor 2", bitrate = 199_999, thresholdsFactor = 2.0, expected = VideoSize(284, 160)),
            SizeCase("At 160p threshold with factor 2", bitrate = 200_000, thresholdsFactor = 2.0, expected = VideoSize(640, 360)),
            SizeCase("Disabled", bitrate = 50_000, adaptiveResolution = false, expected = VideoSize(1920, 1080)),
        )
        for (testCase in cases) {
            val adaptive = AdaptiveResolution()
            val actual = adaptive.update(
                configuredSize = testCase.videoSize,
                bitrate = testCase.bitrate,
                enabled = testCase.adaptiveResolution,
                thresholds = AdaptiveResolutionThresholds.fromFactor(testCase.thresholdsFactor),
                presentationTimeSeconds = 0.0,
            )
            assertEquals(testCase.expected, actual, testCase.name)
        }
    }

    @Test
    fun changeCases() {
        val cases = listOf(
            ChangeCase(
                name = "Down during hold-off is immediate",
                steps = listOf(Step(1_000_000, 100.0)),
                bitrate = 300_000,
                time = 100.1,
                expected = VideoSize(854, 480),
            ),
            ChangeCase(
                name = "Down again during hold-off is immediate",
                steps = listOf(Step(1_000_000, 100.0), Step(300_000, 105.0)),
                bitrate = 200_000,
                time = 105.1,
                expected = VideoSize(640, 360),
            ),
            ChangeCase(
                name = "Up just before hold-off end is held",
                steps = listOf(Step(300_000, 100.0)),
                bitrate = 1_000_000,
                time = 102.9,
                expected = VideoSize(854, 480),
            ),
            ChangeCase(
                name = "Up at hold-off end",
                steps = listOf(Step(300_000, 100.0)),
                bitrate = 1_000_000,
                time = 103.0,
                expected = VideoSize(1920, 1080),
            ),
            ChangeCase(
                name = "Up just before hold-off end after down is held",
                steps = listOf(Step(1_000_000, 100.0), Step(300_000, 105.0)),
                bitrate = 1_000_000,
                time = 107.9,
                expected = VideoSize(854, 480),
            ),
            ChangeCase(
                name = "Up at hold-off end after down",
                steps = listOf(Step(1_000_000, 100.0), Step(300_000, 105.0)),
                bitrate = 1_000_000,
                time = 108.0,
                expected = VideoSize(1920, 1080),
            ),
            ChangeCase(
                name = "Dip restarts hold-off",
                steps = listOf(Step(300_000, 100.0), Step(1_000_000, 101.0), Step(300_000, 102.0)),
                bitrate = 1_000_000,
                time = 104.9,
                expected = VideoSize(854, 480),
            ),
            ChangeCase(
                name = "Up at hold-off end after dip",
                steps = listOf(Step(300_000, 100.0), Step(1_000_000, 101.0), Step(300_000, 102.0)),
                bitrate = 1_000_000,
                time = 105.0,
                expected = VideoSize(1920, 1080),
            ),
            ChangeCase(
                name = "Up just below threshold is held",
                steps = listOf(Step(300_000, 100.0)),
                bitrate = 499_999,
                time = 110.0,
                expected = VideoSize(854, 480),
            ),
            ChangeCase(
                name = "Up at threshold",
                steps = listOf(Step(300_000, 100.0)),
                bitrate = 500_000,
                time = 110.0,
                expected = VideoSize(1280, 720),
            ),
            ChangeCase(
                name = "Disabled during hold-off",
                steps = listOf(Step(300_000, 100.0)),
                bitrate = 300_000,
                time = 100.1,
                adaptiveResolution = false,
                expected = VideoSize(1920, 1080),
            ),
        )
        val thresholds = AdaptiveResolutionThresholds.fromFactor(1.0)
        for (testCase in cases) {
            val adaptive = makeAdaptiveResolution(testCase.steps)
            val actual = adaptive.update(
                configuredSize = VideoSize(1920, 1080),
                bitrate = testCase.bitrate,
                enabled = testCase.adaptiveResolution,
                thresholds = thresholds,
                presentationTimeSeconds = testCase.time,
            )
            assertEquals(testCase.expected, actual, testCase.name)
        }
    }

    @Test
    fun encoderSizeLimitsAlignAndFallBackToNextWorkingRung() {
        // Encoder with minimum height 240 and 16-pixel width alignment (e.g. strict hardware codec).
        val limits = EncoderSizeLimits(
            minWidth = 320,
            maxWidth = 1920,
            minHeight = 240,
            maxHeight = 1080,
            widthAlignment = 16,
            heightAlignment = 2,
        )
        val full = VideoSize(1920, 1080)
        // 160p (284x160) is below min size: falls back to 360p (640x360).
        assertEquals(VideoSize(640, 360), limits.resolve(VideoSize(284, 160), full, 30))
        // 480p (854x480): 854 is not a multiple of 16 -> aligned to 848x480 (854 / 16 = 53.375 -> 53 * 16 = 848).
        assertEquals(VideoSize(848, 480), limits.resolve(VideoSize(854, 480), full, 30))
        // Runtime rejection of 360p steps up to aligned 480p.
        assertEquals(
            VideoSize(848, 480),
            limits.resolve(VideoSize(284, 160), full, 30, rejected = setOf(VideoSize(640, 360))),
        )
    }

    @Test
    fun encoderSizeLimitsPortraitFallback() {
        val limits = EncoderSizeLimits(
            minWidth = 320,
            maxWidth = 1080,
            minHeight = 320,
            maxHeight = 1920,
            widthAlignment = 2,
            heightAlignment = 16,
        )
        val full = VideoSize(1080, 1920)
        // 160p portrait (160x284) is below 320x320 -> falls back to 360p portrait (360x640).
        assertEquals(VideoSize(360, 640), limits.resolve(VideoSize(160, 284), full, 30))
        // 480p portrait (480x854) -> height aligned to 16 -> 480x848.
        assertEquals(VideoSize(480, 848), limits.resolve(VideoSize(480, 854), full, 30))
    }

    @Test
    fun encoderSizeLimitsNeverReturnsRejectedSize() {
        val limits = EncoderSizeLimits(minWidth = 320, maxWidth = 1920, minHeight = 320, maxHeight = 1080)
        val full = VideoSize(1920, 1080)
        // Rejecting full size itself must return null rather than returning the rejected size.
        assertEquals(null, limits.resolve(full, full, 30, rejected = setOf(full)))
        // Rejecting every ladder rung returns null.
        val allRejected = setOf(
            VideoSize(640, 360),
            VideoSize(854, 480),
            VideoSize(1280, 720),
            full,
        )
        assertEquals(null, limits.resolve(VideoSize(284, 160), full, 30, rejected = allRejected))
    }

    @Test
    fun shortLabelMatchesUpstream() {
        assertEquals("4K", VideoSize(3840, 2160).shortLabel())
        assertEquals("4K", VideoSize(2160, 3840).shortLabel())
        assertEquals("1080p", VideoSize(1920, 1080).shortLabel())
        assertEquals("480p", VideoSize(480, 854).shortLabel())
        assertEquals("160p", VideoSize(284, 160).shortLabel())
    }
}
