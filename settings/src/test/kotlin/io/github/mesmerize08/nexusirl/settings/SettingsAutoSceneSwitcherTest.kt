package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsAutoSceneSwitcherTest {
    @Test
    fun oldFileWithoutAutoSceneSwitchersLoadsOffByDefault() {
        val database = Database.fromJson("""{"scenes":[{"name":"Back"}]}""")
        assertNull(database.autoSceneSwitchers.switcherId)
        assertTrue(database.autoSceneSwitchers.switchers.isEmpty())
    }

    @Test
    fun defaultsMatchUpstream() {
        val database = Database.fromJson("""{"autoSceneSwitchers":{"switchers":[{"scenes":[{}]}]}}""")
        val switcher = database.autoSceneSwitchers.switchers.single()
        assertEquals("My switcher", switcher.name)
        assertFalse(switcher.shuffle)
        val entry = switcher.scenes.single()
        assertNull(entry.sceneId)
        assertEquals(15, entry.time)
        assertNull(database.autoSceneSwitchers.switcherId)
    }

    @Test
    fun iosFileWithSwitchersAndUnknownKeysRoundTripsUnchanged() {
        val switcherId = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val entry1Id = UUID.fromString("22222222-2222-4222-8222-222222222222")
        val entry2Id = UUID.fromString("33333333-3333-4333-8333-333333333333")
        val scene1Id = UUID.fromString("44444444-4444-4444-8444-444444444444")
        val iosJson = """
            {
              "scenes": [
                {"id": "$scene1Id", "name": "Back", "cameraPosition": "Back"}
              ],
              "autoSceneSwitchers": {
                "switcherId": "$switcherId",
                "iosSwitchersExtra": "kept-top",
                "switchers": [
                  {
                    "id": "$switcherId",
                    "name": "IRL Loop",
                    "shuffle": true,
                    "iosSwitcherExtra": {"nested": 42},
                    "scenes": [
                      {
                        "id": "$entry1Id",
                        "sceneId": "$scene1Id",
                        "time": 30,
                        "iosSceneEntryExtra": true
                      },
                      {
                        "id": "$entry2Id",
                        "time": 0,
                        "iosSecondEntryExtra": ["a", "b"]
                      }
                    ]
                  }
                ]
              },
              "iosRootExtra": "preserved"
            }
        """.trimIndent()

        val database = Database.fromJson(iosJson)
        assertEquals(switcherId, database.autoSceneSwitchers.switcherId)
        val switcher = database.autoSceneSwitchers.switchers.single()
        assertEquals("IRL Loop", switcher.name)
        assertTrue(switcher.shuffle)
        assertEquals(2, switcher.scenes.size)
        assertEquals(entry1Id, switcher.scenes[0].id)
        assertEquals(scene1Id, switcher.scenes[0].sceneId)
        assertEquals(30, switcher.scenes[0].time)
        assertEquals(entry2Id, switcher.scenes[1].id)
        assertNull(switcher.scenes[1].sceneId)
        assertEquals(0, switcher.scenes[1].time)

        val original = SwiftJson.parseToJsonElement(iosJson)
        val exported = SwiftJson.parseToJsonElement(database.toJson())
        assertContainsAll(original, exported, "$")

        // Verify explicit null is emitted for null sceneId and switcherId, matching Moblin's custom encoder.
        val exportedEntry2 = exported.jsonObject["autoSceneSwitchers"]!!
            .jsonObject["switchers"]!!.jsonArray[0]
            .jsonObject["scenes"]!!.jsonArray[1].jsonObject
        assertEquals(JsonNull, exportedEntry2["sceneId"])

        val offJson = SwiftJson.parseToJsonElement(Database.fromJson("""{"autoSceneSwitchers":{"switcherId":null}}""").toJson())
        assertEquals(JsonNull, offJson.jsonObject["autoSceneSwitchers"]!!.jsonObject["switcherId"])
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
