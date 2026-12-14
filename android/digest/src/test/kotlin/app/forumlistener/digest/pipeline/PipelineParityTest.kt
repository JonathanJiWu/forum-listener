package app.forumlistener.digest.pipeline

import app.forumlistener.digest.Parity
import app.forumlistener.digest.llm.ChecksOnlyEngine
import app.forumlistener.digest.schema.CostInfo
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.thread.ThreadSnapshot
import java.nio.file.Files
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * The pipeline gives what the Python pipeline gave, case by case (fixtures: tools/parity_pipeline.py): the same
 * requests (by prompt hash), the same digest and analysis, the same progress, log and cost events, the same cache
 * keys, and the same results from the editing helpers and the renderers. Only doc.created_at and
 * doc.verification.checked_at (the clock) are left out.
 */
class PipelineParityTest {
    @Before
    fun speakable() = RecordedSpeakable.install()

    @Test fun smoke() = check("smoke")

    @Test fun aita() = check("aita")

    @Test fun cmv() = check("cmv")

    @Test fun news() = check("news")

    @Test fun offlineInjection() = check("offline_injection")

    @Test fun offlineNonEnglish() = check("offline_non_english")

    @Test fun deleted() = check("deleted")

    @Test fun budget() = check("budget")

    @Test fun cancel() = check("cancel")

    @Test fun cached() = check("cached")

    @Test
    fun everyCaseIsTested() {
        val files = Parity.file("pipeline/cases").list().orEmpty().map { it.removeSuffix(".json") }.sorted()
        assertEquals(Case.NAMES.sorted(), files)
    }

    /** Several extraction calls at once give the same digest and analysis as one at a time. */
    @Test
    fun concurrentExtraction() {
        for (name in listOf("cmv", "news", "aita")) {
            val case = Case(name)
            val replay = ReplayEngine(case, ordered = false)
            val snapshot = case.snapshot()
            val (doc, analysis) = case.pipeline(replay, concurrency = 4).run(snapshot, case.options(), case.previous(snapshot))
            replay.assertNoFailure()
            assertEquals("$name: calls not made", emptyList<String>(), replay.unused("run"))
            Parity.assertJsonEquals(case.data.getValue("doc"), cleanDoc(doc), "$name.doc")
            Parity.assertJsonEquals(case.data.getValue("analysis"), encode(Analysis.serializer(), analysis), "$name.analysis")
        }
    }

    private fun check(name: String) {
        val case = Case(name)
        val snapshot = case.snapshot()
        val options = case.options()
        val previous = case.previous(snapshot)
        val replay = ReplayEngine(case)
        val events = Events(case.cancelAfter)
        val dir = if ("rerun" in case.data) Files.createTempDirectory("digest-cache").toFile() else null
        try {
            val cache = RecordingCache(dir)
            var result: Pair<DigestDoc, Analysis>? = null
            var error: Exception? = null
            try {
                result = case.pipeline(replay, cache, events.reporter(case.maxCostUsd)).run(snapshot, options, previous)
            } catch (e: Exception) {
                error = e
            }
            replay.assertNoFailure()

            val expectedError = case.data["error"] as? JsonObject
            if (expectedError != null) {
                if (error == null) fail("$name: expected ${expectedError.str("type")}, but the run finished")
                assertEquals("$name: error type", expectedError.str("type"), error!!.javaClass.simpleName)
                assertEquals("$name: error message", expectedError.str("message"), error.message)
            } else if (error != null) {
                throw error
            }
            Parity.assertJsonEquals(case.data.getValue("events"), events.json(), "$name.events")
            Parity.assertJsonEquals(case.data.getValue("cache"), JsonArray(cache.log.toList()), "$name.cache")
            assertEquals("$name: calls not made", emptyList<String>(), replay.unused("run"))
            val (doc, analysis) = result ?: return
            Parity.assertJsonEquals(case.data.getValue("doc"), cleanDoc(doc), "$name.doc")
            Parity.assertJsonEquals(case.data.getValue("analysis"), encode(Analysis.serializer(), analysis), "$name.analysis")

            (case.data["rerun"] as? JsonObject)?.let { rerun ->
                // A second run with the same file cache reuses everything.
                val again = Events()
                replay.phase = "rerun"
                cache.log.clear()
                val (doc2, _) = case.pipeline(replay, cache, again.reporter()).run(snapshot, options, previous)
                replay.assertNoFailure()
                Parity.assertJsonEquals(rerun.getValue("events"), again.json(), "$name.rerun.events")
                Parity.assertJsonEquals(rerun.getValue("cache"), JsonArray(cache.log.toList()), "$name.rerun.cache")
                Parity.assertJsonEquals(rerun.getValue("cost"), encode(CostInfo.serializer(), doc2.cost), "$name.rerun.cost")
                val same = cleanDoc(doc2).filterKeys { it != "cost" } == cleanDoc(doc).filterKeys { it != "cost" }
                assertEquals("$name: same doc on the rerun", rerun.getValue("same_doc_except_cost").jsonPrimitive.boolean, same)
            }
            (case.data["edits"] as? JsonObject)?.let { checkEdits(case, it, replay, snapshot, options, doc, analysis) }
        } finally {
            dir?.deleteRecursively()
        }
    }

    /** Python's run_edits: the renderers, then each editing helper on a copy of the digest. */
    private fun checkEdits(
        case: Case,
        expected: JsonObject,
        replay: ReplayEngine,
        snapshot: ThreadSnapshot,
        options: DigestOptions,
        doc: DigestDoc,
        analysis: Analysis,
    ) {
        val name = case.name
        Parity.assertJsonEquals(expected.getValue("render"), renderDump(doc), "$name.edits.render")
        if ("recheck" !in expected) return

        // An edited sentence, re-checked by code only (the server's recheck), then by the judge too.
        val doc1 = copyDoc(doc)
        val target = doc1.allSentences(includeScript = false).map { it.second }.first { it.cites.isNotEmpty() && !it.generated }
        target.text = target.text.trimEnd('.') + ", says u/edited_name, about 9999 of them."
        target.edited = true
        Pipeline(ChecksOnlyEngine()).recheck(doc1, analysis, snapshot, options)
        Parity.assertJsonEquals(
            expected.getValue("recheck"),
            JsonObject(mapOf("sentence" to JsonPrimitive(target.id), "text" to JsonPrimitive(target.text), "doc" to cleanDoc(doc1))),
            "$name.edits.recheck",
        )
        var events = Events()
        replay.phase = "recheck"
        Pipeline(replay, reporter = events.reporter()).recheck(doc1, analysis, snapshot, options, judgeIds = listOf(target.id))
        replay.assertNoFailure()
        Parity.assertJsonEquals(
            expected.getValue("recheck_judge"),
            JsonObject(mapOf("doc" to cleanDoc(doc1), "events" to events.json())),
            "$name.edits.recheck_judge",
        )

        // A section rewritten with an instruction, then a rebuilt script.
        val doc2 = copyDoc(doc)
        val sectionId = doc2.sections.firstOrNull { it.kind == "theme" }?.id ?: doc2.sections[0].id
        events = Events()
        replay.phase = "regenerate"
        val returned = Pipeline(replay, reporter = events.reporter())
            .regenerateSection(doc2, analysis, snapshot, options, sectionId, "  Make it shorter.  ")
        replay.assertNoFailure()
        assertTrue("regenerateSection returns the doc it changed", returned === doc2)
        Parity.assertJsonEquals(
            expected.getValue("regenerate"),
            JsonObject(
                mapOf(
                    "section" to JsonPrimitive(sectionId), "instruction" to JsonPrimitive("  Make it shorter.  "),
                    "doc" to cleanDoc(doc2), "events" to events.json(),
                ),
            ),
            "$name.edits.regenerate",
        )
        val unknown = try {
            Pipeline(replay).regenerateSection(doc2, analysis, snapshot, options, "s404")
            JsonNull
        } catch (e: NoSuchElementException) {
            JsonPrimitive("KeyError: '${e.message}'") // Python's KeyError(section_id)
        }
        Parity.assertJsonEquals(expected.getValue("regenerate_unknown"), unknown, "$name.edits.regenerate_unknown")
        events = Events()
        replay.phase = "rebuild"
        Pipeline(replay, reporter = events.reporter()).rebuildScript(doc2, analysis, snapshot, options)
        replay.assertNoFailure()
        Parity.assertJsonEquals(
            expected.getValue("rebuild"),
            JsonObject(mapOf("doc" to cleanDoc(doc2), "events" to events.json())),
            "$name.edits.rebuild",
        )
        for (phase in listOf("recheck", "regenerate", "rebuild")) {
            assertEquals("$name/$phase: calls not made", emptyList<String>(), replay.unused(phase))
        }

        // Sentences removed from everywhere a sentence can be.
        val doc3 = copyDoc(doc)
        val ids = mutableListOf<String>()
        doc3.tldr.firstOrNull()?.let { ids.add(it.id) }
        doc3.sections.firstOrNull { it.intro.isNotEmpty() }?.let { ids.add(it.intro[0].id) }
        doc3.sections.firstOrNull { it.points.isNotEmpty() }?.let { section -> ids += section.points[0].sentences.map { it.id } }
        doc3.sections.map { s -> s.points.flatMap { it.subPoints } }.firstOrNull { it.isNotEmpty() }?.let { ids.add(it[0].sentences[0].id) }
        doc3.script?.let { script ->
            ids += script.chapters.last().segments.last().sentences.map { it.id }
            ids.add(if (script.chapters.size > 2) script.chapters[1].segments[0].sentences[0].id else "v1")
        }
        ids += listOf("d404", ids.firstOrNull() ?: "d1")
        val results = ids.map { removeSentence(doc3, it) }
        Parity.assertJsonEquals(
            expected.getValue("remove"),
            JsonObject(
                mapOf(
                    "ids" to json(ids), "results" to json(results), "doc" to cleanDoc(doc3),
                    "found" to json(ids.map { findSentence(doc3, it) != null }),
                ),
            ),
            "$name.edits.remove",
        )
    }
}

/** Python's render_dump: every sentence in every mode, placeholder strings, and the generated texts. */
internal fun renderDump(doc: DigestDoc): JsonObject {
    val shared = SpeechState()
    val sentences = doc.allSentences().map { (loc, s) ->
        jsonOf(
            loc, s.id, renderText(s, doc, "html"), renderText(s, doc, "markdown"), renderText(s, doc, "plain"),
            renderText(s, doc, "speech"), renderText(s, doc, "speech", shared),
        )
    }.toList()
    val keys = doc.authors.keys.filter { it != "OP" }.take(3) + listOf("OP", "NOBODY")
    val positions = doc.positions.keys.take(2) + "P999"
    val texts = keys.map { "{{who:$it}} said <it> & “more”." } +
        positions.map { "{{ support : $it }} agree; {{count:$it}} wrote." } +
        listOf(
            "The {{tally}}.", "{{tally}}", "Verdicts: {{tally}}", "{{who}} and {{support}} with no key.",
            "  Spaces   and\t\ttabs  ", "ends with: {{support:P1}} and {{who:OP}}", "x\n{{who:OP}}", "",
            "{{who:${keys[0]}}} then {{who:${keys[0]}}} again.",
        )
    val strings = texts.map { text ->
        val state = SpeechState()
        json(listOf(text) + listOf("html", "markdown", "plain", "speech").map { renderText(text, doc, it) } + renderText(text, doc, "speech", state))
    }
    return JsonObject(
        mapOf(
            "sentences" to JsonArray(sentences),
            "strings" to JsonArray(strings),
            "markdown" to JsonPrimitive(toMarkdown(doc)),
            "script" to JsonPrimitive(scriptToText(doc)),
            "speech_preview" to JsonPrimitive(speechPreview(doc)),
            "coverage_note" to JsonPrimitive(coverageNote(doc)),
            "intro" to json(introSentences(doc)),
            "outro" to json(outroSentences(doc)),
            "tally" to jsonOf(renderTally(doc.verdictTally), renderTally(doc.verdictTally, speech = true)),
        ),
    )
}
