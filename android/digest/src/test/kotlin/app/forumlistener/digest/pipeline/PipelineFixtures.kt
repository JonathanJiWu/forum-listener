package app.forumlistener.digest.pipeline

import app.forumlistener.digest.ArtifactCache
import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.Parity
import app.forumlistener.digest.hashObj
import app.forumlistener.digest.llm.ConsolidateRequest
import app.forumlistener.digest.llm.Engine
import app.forumlistener.digest.llm.ExtractRequest
import app.forumlistener.digest.llm.JudgeRequest
import app.forumlistener.digest.llm.MergeRequest
import app.forumlistener.digest.llm.ReviseRequest
import app.forumlistener.digest.llm.ScriptRequest
import app.forumlistener.digest.llm.SectionRequest
import app.forumlistener.digest.llm.Usage
import app.forumlistener.digest.llm.WriteRequest
import app.forumlistener.digest.llm.consolidatePrompt
import app.forumlistener.digest.llm.extractContent
import app.forumlistener.digest.llm.judgeContent
import app.forumlistener.digest.llm.mergeContent
import app.forumlistener.digest.llm.pickSection
import app.forumlistener.digest.llm.reviseContent
import app.forumlistener.digest.llm.scriptContent
import app.forumlistener.digest.llm.sectionPrompt
import app.forumlistener.digest.llm.writeContent
import app.forumlistener.digest.schema.ConsolidationOutput
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.DigestOutput
import app.forumlistener.digest.schema.ExtractionOutput
import app.forumlistener.digest.schema.JudgeOutput
import app.forumlistener.digest.schema.ReviseOutput
import app.forumlistener.digest.schema.ScriptOutput
import app.forumlistener.digest.schema.WSection
import app.forumlistener.digest.sha256Hex
import app.forumlistener.digest.thread.ThreadSnapshot
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// The pipeline parity fixtures (tools/parity_pipeline.py) and the test doubles that replay them: an engine that
// answers with the recorded outputs, found by the hash of the prompt the Claude engine would send; a cache that
// logs what it is asked for; and a reporter that collects what it reports.

/** doc.created_at and doc.verification.checked_at, the only fields that change from run to run. */
internal const val CLOCK = "2024-01-01T00:00:00Z"

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

internal fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement = DigestJson.encodeToJsonElement(serializer, value)
internal fun <T> decode(serializer: KSerializer<T>, value: JsonElement): T = DigestJson.decodeFromJsonElement(serializer, value)

/** [value] (null, a JSON element, a string, number or boolean, or a list of those) as JSON. */
internal fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map(::json))
    else -> error("Can't write $value as JSON")
}

/** A JSON array of [items] (Python's lists and tuples). */
internal fun jsonOf(vararg items: Any?): JsonArray = JsonArray(items.map(::json))

/** A normalized golden thread, read afresh each time (Python's snapshot_of: a deep copy). */
internal fun loadSnapshot(thread: String): ThreadSnapshot =
    decode(ThreadSnapshot.serializer(), Parity.json("pipeline/snapshots/$thread.json"))

internal fun copyDoc(doc: DigestDoc): DigestDoc = decode(DigestDoc.serializer(), encode(DigestDoc.serializer(), doc))

/** The doc as the fixtures store it: the clock fields set to [CLOCK]. */
internal fun cleanDoc(doc: DigestDoc): JsonObject {
    val data = LinkedHashMap(encode(DigestDoc.serializer(), doc).jsonObject)
    data["created_at"] = JsonPrimitive(CLOCK)
    val verification = data["verification"]
    if (verification is JsonObject && verification.isNotEmpty()) {
        data["verification"] = JsonObject(LinkedHashMap(verification).apply { put("checked_at", JsonPrimitive(CLOCK)) })
    }
    return JsonObject(data)
}

/** One case of the fixtures: a pipeline run on a golden thread, with everything Python made of it. */
internal class Case(val name: String) {
    val data: JsonObject = Parity.json("pipeline/cases/$name.json").jsonObject
    val thread: String = data.str("thread")
    val spec: JsonObject = data.obj("engine")
    val calls: List<JsonObject> = data.getValue("calls").jsonArray.map { it.jsonObject }
    val maxCostUsd: Double? = (data["max_cost_usd"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.double
    val cancelAfter: Int? = (data["cancel_after"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int
    val chunkTokens: Pair<Int, Int>? = (data["chunk_tokens"] as? JsonArray)?.let { it[0].jsonPrimitive.int to it[1].jsonPrimitive.int }

    fun snapshot(): ThreadSnapshot = loadSnapshot(thread)

    fun options(): DigestOptions = decode(DigestOptions.serializer(), data.getValue("options"))

    /** The same thread captured earlier (Python's previous_of): the newest comments weren't there yet. */
    fun previous(snapshot: ThreadSnapshot): ThreadSnapshot? {
        val spec = data["previous"] as? JsonObject ?: return null
        val drop = spec.getValue("drop").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val prev = decode(ThreadSnapshot.serializer(), encode(ThreadSnapshot.serializer(), snapshot))
        prev.id = spec.str("id")
        prev.capturedAt = spec.str("captured_at")
        prev.comments = prev.comments.filterKeys { it !in drop }.toMutableMap()
        return prev
    }

    /** A pipeline like the one the fixtures were made with: one call at a time, the case's chunk sizes. */
    fun pipeline(engine: Engine, cache: ArtifactCache? = null, reporter: Reporter = Reporter(), concurrency: Int = 1) =
        Pipeline(engine, cache, reporter, concurrency).also { p ->
            chunkTokens?.let { (max, min) ->
                p.chunkMaxTokens = max
                p.chunkMinTokens = min
            }
        }

    companion object {
        val NAMES = listOf(
            "smoke", "aita", "cmv", "news", "offline_injection", "offline_non_english", "deleted", "budget", "cancel",
            "cached",
        )
    }
}

/**
 * An engine that answers with the outputs Python's recording engine gave, found by the SHA-256 of the prompt the
 * Claude engine builds for the request ([extractContent] and the rest, as `ClaudeEngine` sends them). A request
 * whose prompt differs from the one Python built, or that Python didn't make, fails loudly.
 *
 * [ordered]: the calls must come in the recorded order (one at a time, as the fixtures were made); otherwise any
 * order (several extraction calls at once).
 */
internal class ReplayEngine(private val case: Case, var phase: String = "run", private val ordered: Boolean = true) : Engine {
    private val spec = case.spec
    override val name: String = spec.str("name")
    override val deterministic: Boolean = spec.getValue("deterministic").jsonPrimitive.boolean
    override val supportsJudge: Boolean = spec.getValue("supports_judge").jsonPrimitive.boolean
    override val supportsBatch: Boolean = spec.getValue("supports_batch").jsonPrimitive.boolean
    override val consolidationGroupLimit: Int? = (spec["consolidation_group_limit"] as? JsonPrimitive)
        ?.takeIf { it !is JsonNull }?.int

    override fun identity(stage: String): JsonObject = spec.obj("identity").obj(stage)

    private val lock = Any()
    private val remaining = case.calls.toMutableList()
    val served: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())

    /** The first unexpected request (the pipeline may swallow or wrap what [serve] throws). */
    @Volatile
    var failure: AssertionError? = null

    private fun serve(stage: String, prompt: Pair<String, String>): JsonObject {
        val hash = sha256Hex(stage, prompt.first, prompt.second)
        synchronized(lock) {
            val index = if (ordered) {
                val next = remaining.indexOfFirst { it.str("phase") == phase }
                if (next >= 0 && remaining[next].str("stage") == stage && remaining[next].str("prompt") == hash) next else -1
            } else {
                remaining.indexOfFirst { it.str("phase") == phase && it.str("stage") == stage && it.str("prompt") == hash }
            }
            if (index < 0) {
                val expected = remaining.firstOrNull { it.str("phase") == phase }
                    ?.let { "the ${it.str("stage")} call \"${it.str("key")}\" (prompt ${it.str("prompt").take(12)})" }
                    ?: "no more calls"
                val sameStage = remaining.count { it.str("phase") == phase && it.str("stage") == stage }
                val message = "${case.name}/$phase: unexpected $stage request (prompt ${hash.take(12)}); " +
                    "Python made $expected next, and $sameStage more $stage call(s) in this phase.\n" +
                    "variable part of the prompt: ${prompt.second.take(600)}"
                val error = AssertionError(message)
                if (failure == null) failure = error
                throw error
            }
            val call = remaining.removeAt(index)
            served.add(call)
            return call
        }
    }

    private fun usage(call: JsonObject): Usage = decode(Usage.serializer(), call.getValue("usage"))

    private fun <T> answer(stage: String, prompt: Pair<String, String>, serializer: KSerializer<T>): Pair<T, Usage> {
        val call = serve(stage, prompt)
        return decode(serializer, call.getValue("output")) to usage(call)
    }

    private fun <T : Any> optional(stage: String, prompt: Pair<String, String>, serializer: KSerializer<T>): Pair<T?, Usage> {
        val call = serve(stage, prompt)
        val output = call.getValue("output")
        return (if (output is JsonNull) null else decode(serializer, output)) to usage(call)
    }

    /** The calls of [phase] that weren't made. */
    fun unused(phase: String): List<String> = synchronized(lock) {
        remaining.filter { it.str("phase") == phase }.map { "${it.str("stage")} \"${it.str("key")}\"" }
    }

    fun assertNoFailure() {
        failure?.let { throw it }
    }

    override fun extract(req: ExtractRequest): Pair<ExtractionOutput, Usage> =
        answer("extract", extractContent(req), ExtractionOutput.serializer())

    override fun consolidate(req: ConsolidateRequest): Pair<ConsolidationOutput, Usage> =
        answer("consolidate", consolidatePrompt(req), ConsolidationOutput.serializer())

    override fun merge(req: MergeRequest): Pair<ConsolidationOutput, Usage> =
        answer("merge", mergeContent(req), ConsolidationOutput.serializer())

    override fun writeDigest(req: WriteRequest): Pair<DigestOutput, Usage> =
        answer("write", writeContent(req), DigestOutput.serializer())

    override fun writeScript(req: ScriptRequest): Pair<ScriptOutput, Usage> =
        answer("script", scriptContent(req), ScriptOutput.serializer())

    override fun judge(req: JudgeRequest): Pair<JudgeOutput?, Usage> =
        optional("judge", judgeContent(req), JudgeOutput.serializer())

    override fun revise(req: ReviseRequest): Pair<ReviseOutput?, Usage> =
        optional("revise", reviseContent(req), ReviseOutput.serializer())

    override fun regenerateSection(req: SectionRequest): Pair<WSection, Usage> {
        val (output, usage) = answer("section", sectionPrompt(req), DigestOutput.serializer())
        return pickSection(output, req.outline.id) to usage
    }
}

/** An artifact cache that logs the keys it is asked for, and a hash of what is stored (Python's RecordingCache). */
internal class RecordingCache(dir: File?) : ArtifactCache(dir) {
    val log: MutableList<JsonElement> = Collections.synchronizedList(mutableListOf())

    override fun getJson(stage: String, key: String): JsonElement? {
        val value = super.getJson(stage, key)
        log.add(jsonOf("get", stage, key, value != null))
        return value
    }

    override fun putJson(stage: String, key: String, value: JsonElement) {
        log.add(jsonOf("put", stage, key, hashObj(value)))
        super.putJson(stage, key, value)
    }
}

/** What a reporter reports, in order (Python's Events); the cancel check says yes from the [cancelAfter]th time. */
internal class Events(private val cancelAfter: Int? = null) {
    val items: MutableList<JsonElement> = Collections.synchronizedList(mutableListOf())
    private val checks = AtomicInteger()

    fun reporter(maxCostUsd: Double? = null): Reporter = Reporter(
        progress = { stage, overall, message -> items.add(jsonOf("progress", stage, overall, message)) },
        log = { level, message, stage -> items.add(jsonOf("log", level, message, stage)) },
        record = { stage, usage, cached -> items.add(jsonOf("record", stage, encode(Usage.serializer(), usage), cached)) },
        maxCostUsd = maxCostUsd,
        cancelled = { cancelled() },
    )

    fun cancelled(): Boolean {
        val n = checks.incrementAndGet()
        return cancelAfter != null && n >= cancelAfter
    }

    fun json(): JsonArray = JsonArray(synchronized(items) { items.toList() })
}

/** How the server speaks usernames, as Python recorded it (the speech module isn't part of this port). */
internal object RecordedSpeakable {
    private val table: Map<String, String?> by lazy {
        Parity.json("pipeline/speakable.json").jsonObject.obj("speakable")
            .mapValues { (_, value) -> value.jsonPrimitive.contentOrNull }
    }

    fun install() {
        Speakable.username = { name ->
            if (name !in table) throw AssertionError("No spoken form of the username \"$name\" was recorded.")
            table[name]
        }
    }
}
