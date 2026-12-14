package app.forumlistener.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.forumlistener.digest.audio.EpisodeSpec
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The episode text the phone makes (title, description, and every sentence as shown and as spoken) is the
 * server's: listener/episode.py's output for the same digests, from tools/parity_episode.py.
 */
@RunWith(AndroidJUnit4::class)
class EpisodeParityTest {
    private fun specJson(spec: EpisodeSpec): JsonElement = buildJsonObject {
        put("title", spec.title)
        put("description", spec.description)
        put("chapters", buildJsonArray {
            for (chapter in spec.chapters) add(buildJsonObject {
                put("id", chapter.id)
                put("title", chapter.title)
                put("segments", buildJsonArray {
                    for (segment in chapter.segments) add(buildJsonObject {
                        put("id", segment.id)
                        put("speaker", segment.speaker)
                        put("sentences", buildJsonArray {
                            for (s in segment.sentences) add(buildJsonObject { put("id", s.id); put("text", s.text); put("speak", s.speak) })
                        })
                    })
                })
            })
        })
        put("voices", JsonObject(spec.voices.mapValues { JsonPrimitive(it.value) }))
        put("speed", spec.speed)
        put("chime", spec.chime)
        put("comment", spec.comment.orEmpty())
    }

    @Test
    fun `episode text matches the server's`() {
        val cases = Parity.json("episode/episodes.json")["cases"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, cases.size)
        for (case in cases) {
            val doc = decodeDoc(File(Parity.dir, case["doc"]!!.jsonPrimitive.content).readText())
            val voices = case["voices"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
            val speed = case["speed"]!!.jsonPrimitive.content.toDouble()
            val name = case["doc"]!!.jsonPrimitive.content
            assertEquals(name, case["title"]!!.jsonPrimitive.content, LocalJobRunner.episodeTitle(doc))
            assertEquals(name, case["description"]!!.jsonPrimitive.content, LocalJobRunner.episodeDescription(doc))
            val expected = case["spec"]!!.jsonObject.filterKeys { it !in setOf("lexicon", "artist", "album") }
            val actual = specJson(LocalJobRunner.episodeSpec(doc, voices, speed))
            assertEquals(name, Parity.normalized(JsonObject(expected)).toString(), Parity.normalized(actual).toString())
        }
    }

    @Test
    fun `sentences in the fixture are spoken`() {
        // A guard on the fixture itself: both digests have a script with sentences to compare.
        val cases = Parity.json("episode/episodes.json")["cases"]!!.jsonArray.map { it.jsonObject }
        for (case in cases) {
            val chapters = case["spec"]!!.jsonObject["chapters"] as JsonArray
            assertEquals(true, chapters.sumOf { c -> c.jsonObject["segments"]!!.jsonArray.sumOf { it.jsonObject["sentences"]!!.jsonArray.size } } > 10)
        }
    }
}
