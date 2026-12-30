package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import io.github.mesmerize08.nexusirl.core.secrets.InMemorySecretStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsStoreAutoSceneSwitcherTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun iosSettingsWithAutoSceneSwitchersAndUnknownKeysRoundTripUnchangedThroughStore() {
        val switcherId = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val entryId = UUID.fromString("22222222-2222-4222-8222-222222222222")
        val sceneId = UUID.fromString("33333333-3333-4333-8333-333333333333")
        val iosJson = """
            {
              "scenes": [
                {"id": "$sceneId", "name": "Back", "cameraPosition": "Back"}
              ],
              "autoSceneSwitchers": {
                "switcherId": "$switcherId",
                "futureSwitchersFlag": true,
                "switchers": [
                  {
                    "id": "$switcherId",
                    "name": "Outdoor",
                    "shuffle": true,
                    "futureSwitcherMeta": "abc",
                    "scenes": [
                      {"id": "$entryId", "sceneId": "$sceneId", "time": 20, "futureEntryWeight": 3}
                    ]
                  }
                ]
              },
              "futureTopLevel": {"x": 1}
            }
        """.trimIndent()

        val store = SettingsStore(File(directory, "settings.json"), InMemorySecretStore())
        store.import(iosJson)

        assertEquals(switcherId, store.current.autoSceneSwitchers.switcherId)
        val switcher = store.current.autoSceneSwitchers.switchers.single()
        assertEquals("Outdoor", switcher.name)
        assertTrue(switcher.shuffle)
        assertEquals(20, switcher.scenes.single().time)

        val exported = store.exportJson(includeSecrets = false)
        assertContainsAll(
            SwiftJson.parseToJsonElement(iosJson),
            SwiftJson.parseToJsonElement(exported),
            "$",
        )
    }

    @Test
    fun oldFileWithoutAutoSceneSwitchersImportsCleanlyAndStaysOff() {
        val store = SettingsStore(File(directory, "settings.json"), InMemorySecretStore())
        store.import("""{"scenes":[{"name":"Back"}]}""")
        assertNull(store.current.autoSceneSwitchers.switcherId)
        assertTrue(store.current.autoSceneSwitchers.switchers.isEmpty())
    }

    @Test
    fun explicitNullSettingsAndUnknownDataSurvive() {
        val store = SettingsStore(File(directory, "settings.json"), InMemorySecretStore())
        store.import(
            """{"autoSceneSwitchers":{"switcherId":null,"future":17,"switchers":[{"name":"Loop","scenes":[{"sceneId":null,"extraData":true}]}]}}""",
        )
        val json = SwiftJson.parseToJsonElement(store.exportJson()) as JsonObject
        val switches = json.getValue("autoSceneSwitchers") as JsonObject
        assertTrue("future" in switches && "extraData" in switches.toString())
        assertTrue("switcherId" in switches && "sceneId" in switches.toString(), switches.toString())
    }

    private fun assertContainsAll(expected: JsonElement, actual: JsonElement, path: String) {
        when (expected) {
            is JsonObject -> {
                assertTrue(actual is JsonObject, "$path: expected object")
                for ((key, value) in expected) {
                    assertTrue(key in actual, "$path.$key missing")
                    assertContainsAll(value, actual[key]!!, "$path.$key")
                }
            }
            is JsonArray -> {
                assertTrue(actual is JsonArray, "$path: expected array")
                assertEquals(expected.size, actual.size, "$path: array size")
                for (i in expected.indices) {
                    assertContainsAll(expected[i], actual[i], "$path[$i]")
                }
            }
            else -> assertEquals(expected, actual, path)
        }
    }
}
