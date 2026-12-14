package app.forumlistener.digest.thread

import app.forumlistener.digest.Parity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

/** clean_markdown() and strip_spans() on the corpus of markdown.json (tools/parity_thread.py). */
class MarkdownParityTest {
    @Test
    fun sameAsPython() {
        val corpus = ThreadFixtures.json("markdown.json").jsonArray.map { it.jsonObject }
        val problems = ArrayList<String>()
        for (case in corpus) {
            val source = case.getValue("source").jsonPrimitive.content
            val where = reprStr(source)
            val clean = try {
                cleanMarkdown(source)
            } catch (e: Exception) {
                problems.add("$where: $e")
                continue
            }
            val actual = buildJsonObject {
                put("source", source)
                put("text", clean.text)
                put("quote_spans", spans(clean.quoteSpans))
                put("spoiler_spans", spans(clean.spoilerSpans))
                put("update_spans", spans(clean.updateSpans))
                put("links", JsonArray(clean.links.map { buildJsonObject { put("url", it.url); put("domain", it.domain); put("text", it.text) } }))
                put("has_code", clean.hasCode)
                put("has_table", clean.hasTable)
                put("stripped", stripSpans(clean.text, clean.updateSpans + clean.quoteSpans))
            }
            Parity.firstDifference(case, actual, where)?.let(problems::add)
        }
        ThreadFixtures.failures("markdown sources", corpus.size, problems)
    }

    private fun spans(spans: List<List<Int>>) = JsonArray(spans.map { span -> JsonArray(span.map(::JsonPrimitive)) })
}
