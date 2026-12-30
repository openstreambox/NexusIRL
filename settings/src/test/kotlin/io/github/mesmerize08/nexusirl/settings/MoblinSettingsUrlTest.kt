package io.github.mesmerize08.nexusirl.settings

import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoblinSettingsUrlTest {
    private val json = """
        {"streams":[{"name":"IRL","url":"srtla://example.com:5000?streamid=fakekey-aaaaaaaa","selected":true,
          "video":{"resolution":"1280x720","fps":60,"bitrate":8000000,"codec":"H.264/AVC","maxKeyFrameInterval":4},
          "audio":{"bitrate":160000},"srt":{"latency":2500,"adaptiveBitrateEnabled":false},
          "twitch":{"channelName":" someone ","channelId":"123"},"obs":{"webSocketUrl":"ws://10.0.0.2:4455","webSocketPassword":"x"}}],
         "remoteControl":{"password":"x"},"moblinCloud":{"enabled":true,"key":"k"}}
    """.trimIndent()

    private val existingRemote = SettingsRemoteControl(
        assistant = SettingsRemoteControlAssistant(enabled = true, port = 9999),
        streamer = SettingsRemoteControlStreamer(
            enabled = true,
            name = "MyPhone",
            url = "wss://old-hub.example.com/moblin",
            previewFps = 2f,
            allowSettingsImport = true,
        ),
        web = SettingsRemoteControlWeb(enabled = true, port = 8080, token = "fake-web-token-1111"),
        password = "fake-existing-pass-1111",
    )

    @Test
    fun parsesEncodedAndRawLinks() {
        val encoded = "moblin://?" + URLEncoder.encode(json, "UTF-8").replace("+", "%20")
        assertEquals(MoblinSettingsUrl.parse("moblin://?$json"), MoblinSettingsUrl.parse(encoded))
        assertEquals("IRL", MoblinSettingsUrl.parse(encoded).streams!!.single().name)
    }

    @Test
    fun rejectsBadLinksLikeUpstream() {
        fun message(link: String) =
            assertFailsWith<MoblinSettingsUrl.InvalidSettingsUrlException> { MoblinSettingsUrl.parse(link) }.message!!
        assertEquals("Custom URL query is missing", message("moblin://"))
        assertEquals("Custom URL path is not empty", message("moblin://foo?{}"))
        assertEquals("Not a moblin:// link", message("https://example.com/?{}"))
        assertTrue(message("moblin://?{not json").startsWith("Malformed settings"))
        assertEquals("A: SRT(LA) port number missing", message("""moblin://?{"streams":[{"name":"A","url":"srt://host"}]}"""))
        assertEquals("A: RTMP stream key missing", message("""moblin://?{"streams":[{"name":"A","url":"rtmp://host/"}]}"""))
        assertEquals("Negative SRT latency", message("""moblin://?{"streams":[{"name":"A","url":"srt://h:1","srt":{"latency":-1}}]}"""))
        assertEquals("A: RIST is not supported on Android yet", message("""moblin://?{"streams":[{"name":"A","url":"rist://h:1"}]}"""))
    }

    @Test
    fun appliesStreamsLikeUpstream() {
        val link = MoblinSettingsUrl.fromJson(json)
        val initial = Database(remoteControl = existingRemote).addStream(SettingsStream(name = "Old"))
        val database = link.apply(initial, replaceCollisions = false)
        assertEquals(listOf("Old", "IRL"), database.streams.map { it.name })
        val irl = database.selectedStream!!
        assertEquals("IRL", irl.name)
        assertEquals(StreamResolution.R1280X720, irl.resolution)
        assertEquals(60, irl.fps)
        assertEquals(8_000_000, irl.bitrate)
        assertEquals(StreamCodec.H264_AVC, irl.codec)
        assertEquals(4, irl.maxKeyFrameInterval)
        assertEquals(160_000, irl.audioBitrate)
        assertEquals(2500, irl.srt.latency)
        assertEquals(false, irl.srt.adaptiveBitrateEnabled)
        assertEquals("someone", irl.twitchChannelName)
        // Upstream turns on OBS remote control with the link's address and password.
        assertEquals(true, irl.obsWebSocketEnabled)
        assertEquals("ws://10.0.0.2:4455", irl.obsWebSocketUrl)
        assertEquals("x", irl.obsWebSocketPassword)
        // A password-only remoteControl block is incomplete and leaves existing remote control untouched.
        assertEquals(RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.INCOMPLETE), link.remoteControlImport)
        assertEquals(existingRemote, database.remoteControl)
        assertEquals(listOf("Moblin Cloud"), link.ignoredParts)
    }

    @Test
    fun importsFullRemoteControlLink() {
        val raw = """
            {"streams":[{"name":"Hub","url":"srt://192.168.1.10:4000"}],
             "quickButtons":{"disableAllButtons":true},
             "remoteControl":{"streamer":{"enabled":true,"url":" WSS://hub.example.com:8443/moblin "},"password":"fake-rc-pass-aaaa"}}
        """.trimIndent()
        val encoded = "moblin://?" + URLEncoder.encode(raw, "UTF-8").replace("+", "%20")
        val link = MoblinSettingsUrl.parse(encoded)
        assertEquals(
            RemoteControlLinkImport.Valid(
                MoblinSettingsUrlRemoteControlStreamer(
                    enabled = true,
                    url = "wss://hub.example.com:8443/moblin",
                    password = "fake-rc-pass-aaaa",
                ),
            ),
            link.remoteControlImport,
        )
        assertEquals(listOf("quick buttons"), link.ignoredParts)

        val initial = Database(remoteControl = existingRemote.copy(streamer = existingRemote.streamer.copy(allowSettingsImport = false)))
        // Default apply leaves existing remote control untouched until the user consents.
        val withoutConsent = link.apply(initial, replaceCollisions = false)
        assertEquals(listOf("Hub"), withoutConsent.streams.map { it.name })
        assertEquals(initial.remoteControl, withoutConsent.remoteControl)

        val applied = link.apply(initial, replaceCollisions = false, applyRemoteControl = true)
        assertEquals(listOf("Hub"), applied.streams.map { it.name })
        assertTrue(applied.remoteControl.streamer.enabled)
        assertEquals("wss://hub.example.com:8443/moblin", applied.remoteControl.streamer.url)
        assertEquals("fake-rc-pass-aaaa", applied.remoteControl.password)
        // Device-local and unrelated remote control settings stay untouched.
        assertFalse(applied.remoteControl.streamer.allowSettingsImport)
        assertEquals("MyPhone", applied.remoteControl.streamer.name)
        assertEquals(2f, applied.remoteControl.streamer.previewFps)
        assertEquals(existingRemote.assistant, applied.remoteControl.assistant)
        assertEquals(existingRemote.web, applied.remoteControl.web)

        // Turning remote control off with a complete block works too.
        val disableLink = MoblinSettingsUrl.fromJson(
            """{"remoteControl":{"streamer":{"enabled":false,"url":"ws://192.168.1.10:3000/moblin"},"password":"fake-rc-pass-bbbb"}}""",
        )
        val disabled = disableLink.apply(applied, replaceCollisions = false, applyRemoteControl = true)
        assertFalse(disabled.remoteControl.streamer.enabled)
        assertEquals("ws://192.168.1.10:3000/moblin", disabled.remoteControl.streamer.url)
        assertEquals("fake-rc-pass-bbbb", disabled.remoteControl.password)
    }

    @Test
    fun linkWithoutRemoteControlKeepsExisting() {
        val initial = Database(remoteControl = existingRemote)
        for (payload in listOf(
            """{"streams":[{"name":"OnlyStream","url":"srt://10.0.0.2:4000"}]}""",
            """{"streams":[{"name":"OnlyStream","url":"srt://10.0.0.2:4000"}],"remoteControl":null}""",
        )) {
            val link = MoblinSettingsUrl.fromJson(payload)
            assertEquals(RemoteControlLinkImport.Absent, link.remoteControlImport)
            val result = link.apply(initial, replaceCollisions = false)
            assertEquals(existingRemote, result.remoteControl)
            assertEquals(listOf("OnlyStream"), result.streams.map { it.name })
        }
    }

    @Test
    fun halfOrMalformedRemoteControlIsRejectedAndRestStillImports() {
        val initial = Database(remoteControl = existingRemote)
        val cases = listOf(
            """{}""" to RemoteControlLinkProblem.INCOMPLETE,
            """{"password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.INCOMPLETE,
            """{"streamer":{"enabled":true,"url":"wss://hub.example.com/moblin"}}""" to RemoteControlLinkProblem.INCOMPLETE,
            """{"streamer":{"enabled":true},"password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.INCOMPLETE,
            """{"streamer":{"url":"wss://hub.example.com/moblin"},"password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.INCOMPLETE,
            """{"streamer":{"enabled":true,"url":"   "},"password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.INCOMPLETE,
            """{"streamer":{"enabled":true,"url":"wss://hub.example.com/moblin"},"password":"   "}""" to
                RemoteControlLinkProblem.INCOMPLETE,
            """{"assistant":{"enabled":true,"port":2345},"password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.ASSISTANT_ONLY,
            """"not-an-object"""" to RemoteControlLinkProblem.MALFORMED,
            """{"streamer":"bad","password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.MALFORMED,
            """{"streamer":{"enabled":"true","url":"wss://hub.example.com/moblin"},"password":"fake-rc-pass-aaaa"}""" to
                RemoteControlLinkProblem.MALFORMED,
            """{"streamer":{"enabled":true,"url":12345},"password":"fake-rc-pass-aaaa"}""" to RemoteControlLinkProblem.MALFORMED,
            """{"streamer":{"enabled":true,"url":"wss://hub.example.com/moblin"},"password":12345}""" to
                RemoteControlLinkProblem.MALFORMED,
            """{"streamer":{"enabled":true,"url":"wss://hub.example.com/moblin"},""" +
                """"password":"{secret:00000000-0000-0000-0000-000000000001}"}""" to
                RemoteControlLinkProblem.MALFORMED,
        )
        for ((rcJson, expectedProblem) in cases) {
            val link = MoblinSettingsUrl.fromJson("""{"streams":[{"name":"S","url":"srt://h:4000"}],"remoteControl":$rcJson}""")
            val rc = link.remoteControlImport
            assertTrue(rc is RemoteControlLinkImport.Rejected, "expected rejected for $rcJson, got $rc")
            assertEquals(expectedProblem, rc.problem, "wrong problem for $rcJson")
            val result = link.apply(initial, replaceCollisions = false)
            assertEquals(existingRemote, result.remoteControl, "existing remote control must stay untouched for $rcJson")
            assertEquals(listOf("S"), result.streams.map { it.name }, "streams must still import for $rcJson")
        }
        val assistantOnly = MoblinSettingsUrl.fromJson(
            """{"remoteControl":{"assistant":{"enabled":true,"port":2345},"password":"fake-rc-pass-aaaa"}}""",
        )
        assertEquals(listOf("remote control assistant"), assistantOnly.ignoredParts)
    }

    @Test
    fun unknownKeysInRemoteControlAreIgnored() {
        val link = MoblinSettingsUrl.fromJson(
            """{"#":"log-marker","streams":[{"name":"Hub","url":"srt://10.0.0.2:4000"}],
               "remoteControl":{"unknownTop":123,"assistant":{"enabled":true,"port":2345},
                 "streamer":{"enabled":true,"url":"ws://192.168.1.10:3000/moblin",
                   "name":"Evil","nexusirlAllowSettingsImport":true,"extra":42},
                 "password":"fake-rc-pass-aaaa"}}""",
        )
        val rc = link.remoteControlImport
        assertTrue(rc is RemoteControlLinkImport.Valid)
        assertTrue(rc.hasIgnoredAssistant)
        assertEquals(listOf("remote control assistant"), link.ignoredParts)

        val initial = Database(
            remoteControl = existingRemote.copy(
                streamer = existingRemote.streamer.copy(allowSettingsImport = false),
            ),
        )
        val result = link.apply(initial, replaceCollisions = false, applyRemoteControl = true)
        assertTrue(result.remoteControl.streamer.enabled)
        assertEquals("ws://192.168.1.10:3000/moblin", result.remoteControl.streamer.url)
        assertEquals("fake-rc-pass-aaaa", result.remoteControl.password)
        assertFalse(result.remoteControl.streamer.allowSettingsImport)
        assertEquals("MyPhone", result.remoteControl.streamer.name)
        assertEquals(existingRemote.assistant, result.remoteControl.assistant)
    }

    @Test
    fun wrongRemoteControlAddressOrPortIsRejectedAndRestStillImports() {
        val initial = Database(remoteControl = existingRemote)
        val badUrls = listOf(
            "http://hub.example.com/moblin",
            "https://hub.example.com/moblin",
            "srt://hub.example.com:4000",
            "hub.example.com:2345",
            "ws://",
            "wss://",
            "ws:///moblin",
            "ws://:2345/moblin",
            "ws://192.168.1.10:0/moblin",
            "ws://192.168.1.10:-1/moblin",
            "ws://192.168.1.10:65536/moblin",
            "ws://192.168.1.10:99999999999/moblin",
            "ws://192.168.1.10:abc/moblin",
            "ws://192.168.1.10:/moblin",
            "ws://192.168.1.10:",
            "ws://999.999.999.999:2345/moblin",
            "ws://[::1/moblin",
            "ws://[]:2345/moblin",
            "ws://[::1]:0/moblin",
            "ws://[::1]:70000/moblin",
            "ws://[::1]extra/moblin",
            "wss://trusted.example.com@evil.example.net/moblin",
            "wss://hub.example.com/moblin#frag",
            "wss://bad host/moblin",
            "wss://hub.example.com\\\\evil/moblin",
            "wss://.example.com/moblin",
            "wss://hub.example.com/{secret:00000000-0000-0000-0000-000000000001}",
            "wss://hub.example.com/moblin%ZZ",
            "wss://hub.example.com/moblin%2",
            "wss://hub.example.com/moblin?x=%",
            "ws://[192.168.1.1]:2345/moblin",
        )
        for (badUrl in badUrls) {
            val link = MoblinSettingsUrl.fromJson(
                """{"streams":[{"name":"S","url":"srt://h:4000"}],
                   "remoteControl":{"streamer":{"enabled":true,"url":"$badUrl"},"password":"fake-rc-pass-aaaa"}}""",
            )
            assertEquals(
                RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.INVALID_URL),
                link.remoteControlImport,
                "expected INVALID_URL for $badUrl",
            )
            val result = link.apply(initial, replaceCollisions = false, applyRemoteControl = true)
            assertEquals(existingRemote, result.remoteControl, "existing remote control must stay untouched for $badUrl")
            assertEquals(listOf("S"), result.streams.map { it.name })
        }
        for (goodUrl in listOf(
            "wss://hub.example.com/moblin",
            "wss://hub.example.com:8443/moblin?k=1&v=%20",
            "WSS://[2001:db8::1]:4455/moblin",
            "ws://[::ffff:192.168.1.10]:2345/moblin",
            "ws://[0:0:0:0:0:ffff:192.168.1.10]:2345/moblin",
            "ws://192.168.1.10:3000/moblin",
            "ws://obs_pc.local:2345",
            "ws://[::1]:2345/moblin",
        )) {
            assertNull(StreamUrls.validateWebSocket(StreamUrls.cleanWebSocket(goodUrl)), "expected valid for $goodUrl")
        }
    }

    @Test
    fun passwordNeverAppearsInErrorsOrStringRepresentations() {
        val secret = "fake-supersecret-9999"
        val link = MoblinSettingsUrl.fromJson(
            """{"streams":[{"name":"Hub","url":"srt://h:4000?streamid=fake-stream-8888"}],
               "remoteControl":{"streamer":{"enabled":true,"url":"wss://hub.example.com/streamer/fake-bridge-7777"},
                 "password":"$secret"}}""",
        )
        assertFalse(secret in link.toString(), link.toString())
        assertFalse("fake-bridge-7777" in link.toString(), link.toString())
        assertFalse("fake-stream-8888" in link.toString(), link.toString())
        val valid = link.remoteControlImport as RemoteControlLinkImport.Valid
        assertFalse(secret in valid.streamer.toString(), valid.streamer.toString())
        assertFalse("fake-bridge-7777" in valid.streamer.toString(), valid.streamer.toString())

        // Intermediate applied Database and nested settings objects also hide passwords and URL suffixes.
        val applied = link.apply(Database(), replaceCollisions = false, applyRemoteControl = true)
        assertFalse(secret in applied.remoteControl.toString(), applied.remoteControl.toString())
        assertFalse("fake-bridge-7777" in applied.remoteControl.toString(), applied.remoteControl.toString())
        assertFalse("fake-bridge-7777" in applied.remoteControl.streamer.toString(), applied.remoteControl.streamer.toString())
        assertFalse(secret in applied.toString(), applied.toString())

        // Android 12L safe raw JSON link placing secrets after a literal '#'.
        val hashPrefixed = MoblinSettingsUrl.parse(
            """moblin://?{"#":1,"remoteControl":{"streamer":{"enabled":true,"url":"wss://hub.example.com/moblin"},""" +
                """"password":"$secret"}}""",
        )
        assertTrue(hashPrefixed.remoteControlImport is RemoteControlLinkImport.Valid)
        assertFalse(secret in hashPrefixed.toString(), hashPrefixed.toString())

        val brokenJsonMsg = assertFailsWith<MoblinSettingsUrl.InvalidSettingsUrlException> {
            MoblinSettingsUrl.parse("""moblin://?{"remoteControl":{"password":"$secret"""")
        }.message!!
        assertFalse(secret in brokenJsonMsg, brokenJsonMsg)

        val brokenEncodingMsg = assertFailsWith<MoblinSettingsUrl.InvalidSettingsUrlException> {
            MoblinSettingsUrl.parse("moblin://?%ZZ$secret")
        }.message!!
        assertFalse(secret in brokenEncodingMsg, brokenEncodingMsg)
    }

    /** Upstream requires both OBS fields; a link missing one still sets up the rest here. */
    @Test
    fun partialObsBlockStillImports() {
        val link = MoblinSettingsUrl.fromJson(
            """{"streams":[{"name":"A","url":"srt://h:1","obs":{"webSocketUrl":"ws://10.0.0.2:4455"}},""" +
                """{"name":"B","url":"srt://h:2","obs":{"webSocketPassword":"x"}}]}""",
        )
        val streams = link.apply(Database(), replaceCollisions = false).streams
        assertEquals(listOf("A", "B"), streams.map { it.name })
        assertEquals("ws://10.0.0.2:4455", streams[0].obsWebSocketUrl)
        assertEquals("", streams[0].obsWebSocketPassword)
        assertTrue(streams[0].obsWebSocketEnabled)
        // Without an address there is nothing to connect to: OBS remote control stays as it was.
        assertEquals(SettingsStream().obsWebSocketEnabled, streams[1].obsWebSocketEnabled)
        assertEquals("", streams[1].obsWebSocketPassword)
    }

    @Test
    fun outOfRangeValuesAreIgnored() {
        val link = MoblinSettingsUrl.fromJson(
            """{"streams":[{"name":"A","url":"srt://h:1",""" +
                """"video":{"fps":37,"bitrate":10,"maxKeyFrameInterval":99},"audio":{"bitrate":100000}}]}""",
        )
        val stream = link.apply(Database(), replaceCollisions = false).streams.single()
        val defaults = SettingsStream()
        assertEquals(defaults.fps, stream.fps)
        assertEquals(defaults.bitrate, stream.bitrate)
        assertEquals(defaults.maxKeyFrameInterval, stream.maxKeyFrameInterval)
        assertEquals(defaults.audioBitrate, stream.audioBitrate)
        assertTrue(stream.enabled, "the only stream is selected")
    }

    @Test
    fun nameCollisions() {
        val existing = Database().addStream(SettingsStream(name = "IRL", url = "srt://old:1"))
        val link = MoblinSettingsUrl.fromJson("""{"streams":[{"name":"IRL","url":"srt://new:2"}]}""")
        assertEquals(setOf("IRL"), link.collidingStreamNames(existing))

        val added = link.apply(existing, replaceCollisions = false)
        assertEquals(listOf("IRL", "IRL 1"), added.streams.map { it.name })

        val replaced = link.apply(existing, replaceCollisions = true)
        assertEquals(listOf("srt://new:2"), replaced.streams.map { it.url })
        assertEquals(existing.streams.single().id, replaced.streams.single().id)
    }

    @Test
    fun streamUrlValidation() {
        assertNull(StreamUrls.validate("rtmp://live.twitch.tv/app/key"))
        assertNull(StreamUrls.validate("rtmps://host:443/app/key"))
        assertNull(StreamUrls.validate("srt://host:4000?streamid=x"))
        assertEquals("Host missing", StreamUrls.validate("srt://:4000"))
        assertEquals("Unsupported scheme http", StreamUrls.validate("http://host/"))
        assertEquals("Host missing", StreamUrls.validate("host:4000"))
        assertEquals("srt://Host:1?a=b", StreamUrls.clean(" SRT://Host:1?a=b "))
    }
}
