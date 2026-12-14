package app.forumlistener.digest.thread

import app.forumlistener.digest.hashObj
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** domain_of(), html.unescape() (and its entity table) and str.lower() (text.json, tools/parity_thread.py). */
class TextParityTest {
    private val vectors = ThreadFixtures.json("text.json").jsonObject

    private fun pairs(name: String, input: String, output: String, port: (String) -> String) {
        val items = vectors.getValue(name).jsonArray.map { it.jsonObject }
        val problems = ArrayList<String>()
        for (item in items) {
            val text = item.getValue(input).jsonPrimitive.content
            val expected = item.getValue(output).jsonPrimitive.content
            val actual = try {
                port(text)
            } catch (e: Exception) {
                e.toString()
            }
            if (actual != expected) problems.add("${reprStr(text)}: expected ${reprStr(expected)}, found ${reprStr(actual)}")
        }
        ThreadFixtures.failures(name, items.size, problems)
    }

    @Test
    fun domains() = pairs("domains", "url", "domain", ::domainOf)

    @Test
    fun unescape() = pairs("unescape", "source", "result", ::htmlUnescape)

    @Test
    fun lower() = pairs("lower", "text", "lower", ::pyLower)

    @Test
    fun entityTableIsPythons() {
        val expected = vectors.getValue("html5_entities").jsonObject
        assertEquals(expected.getValue("count").jsonPrimitive.int, HTML5_ENTITIES.size)
        val table = JsonObject(HTML5_ENTITIES.mapValues { JsonPrimitive(it.value) })
        assertEquals(expected.getValue("hash").jsonPrimitive.content, hashObj(table))
    }
}
