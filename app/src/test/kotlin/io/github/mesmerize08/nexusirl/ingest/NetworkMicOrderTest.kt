package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import io.github.mesmerize08.nexusirl.settings.SettingsMics
import io.github.mesmerize08.nexusirl.stream.AppMic
import io.github.mesmerize08.nexusirl.stream.networkAppMics
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** From imported settings to the microphone in use, through the code the app runs. */
class NetworkMicOrderTest {
    // In the order the streams were added.
    private val oldest = mic("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11", "Helmet (RTMP)")
    private val middle = mic("11111111-2222-3333-4444-555555555555", "Drone (RTMP)")
    private val newest = mic("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE", "Handheld (RTMP)")
    private val connected = listOf(oldest, middle, newest)
    private val hardware = AppMic(id = "22:USB", name = "USB", priority = 40)

    private fun mic(uuid: String, name: String) = NetworkMic(UUID.fromString(uuid), "$uuid 0", name)

    /** A Moblin `mics` object with [mics] in its list, first choice first. */
    private fun imported(vararg mics: NetworkMic): SettingsMics {
        val list = mics.joinToString(",") {
            """{"name":"${it.name}","inputUid":"${it.id.substringBefore(' ')}","delay":0,"gainDb":0}"""
        }
        val phone = """{"name":"Front","inputUid":"Built-In Microphone","dataSourceID":2,"builtInOrientation":"Front"}"""
        return decode("""{"all":[$phone,$list],"autoSwitch":true,"defaultMic":""}""")
    }

    private fun decode(json: String) = SwiftJson.decodeFromString(SettingsMics.serializer(), json)

    private fun names(settings: SettingsMics, mics: List<NetworkMic> = connected) = networkAppMics(mics, settings).map { it.name }

    private fun inUse(settings: SettingsMics, mics: List<NetworkMic> = connected): AppMic? {
        val all = networkAppMics(mics, settings) + hardware
        return IngestMicSelector.choose(
            mics = all,
            id = { it.id },
            priority = { it.priority },
            isNetwork = { it.ingestStreamId != null },
            currentId = hardware.id,
            previousIds = setOf(hardware.id),
            defaultMicId = hardware.id,
            autoSwitch = true,
            sceneOverrideMicId = null,
            reason = IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED,
        ).selected
    }

    @Test
    fun withoutAListTheNewestStreamComesFirst() {
        assertEquals(listOf(newest.name, middle.name, oldest.name), names(SettingsMics()))
        assertEquals(newest.name, inUse(SettingsMics())?.name)
        assertEquals(middle.name, inUse(SettingsMics(), listOf(oldest, middle))?.name)
    }

    @Test
    fun anImportedListDecidesTheOrder() {
        val settings = imported(middle, oldest, newest)
        assertEquals(listOf(middle.name, oldest.name, newest.name), names(settings))
        assertEquals(middle.name, inUse(settings)?.name)
        assertEquals(oldest.name, inUse(settings, listOf(oldest, newest))?.name)
    }

    @Test
    fun micsMissingInTheListComeBeforeItNewestFirst() {
        val settings = imported(oldest)
        assertEquals(listOf(newest.name, middle.name, oldest.name), names(settings))
        assertEquals(listOf(newest.name, oldest.name, middle.name), names(imported(oldest, middle)))
        assertEquals(newest.name, inUse(settings)?.name)
    }

    @Test
    fun readingTheListLeavesItAsImported() {
        val json = """{"autoSwitch":true,"defaultMic":"","all":[{"name":"Helmet","inputUid":"${oldest.id.substringBefore(
            ' ',
        )}","delay":0.5}]}"""
        val settings = decode(json)
        inUse(settings)
        assertEquals(SwiftJson.parseToJsonElement(json), SwiftJson.encodeToJsonElement(SettingsMics.serializer(), settings))
    }

    @Test
    fun aDamagedListCountsAsNone() {
        for (all in listOf("null", "5", "{}", "[null,3,{},{\"inputUid\":[]}]")) {
            assertEquals(listOf(newest.name, middle.name, oldest.name), names(decode("""{"all":$all}""")), all)
        }
    }
}
