package app.forumlistener.digest.llm

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.pipeline.requiredCommentIds
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.ConsolidationOutput
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.DigestOutput
import app.forumlistener.digest.schema.ExtractionOutput
import app.forumlistener.digest.schema.JudgeOutput
import app.forumlistener.digest.schema.ReviseOutput
import app.forumlistener.digest.schema.ScriptOutput
import app.forumlistener.digest.schema.WSection
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.core.Timeout
import com.anthropic.helpers.BetaMessageAccumulator
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive
import com.anthropic.models.beta.messages.MessageCreateParams
import com.anthropic.models.models.ModelInfo
import com.anthropic.models.models.ModelListParams
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

// The Claude engine: structured-output calls through the Anthropic API (listener/llm/claude.py).
//
// - The model is looked up at runtime with the Models API (the newest Opus-tier model) unless the caller names
//   one. No model ids are hard-coded.
// - Every call streams, with structured outputs (output_config.format with the server's JSON schema), adaptive
//   thinking, a per-stage effort level, prompt caching on the stable prefix, and server-side fallbacks. No sampling
//   parameters, no prefill, no forced tool use.
// - Refusals are surfaced as RefusalError (after one retry on the model the API recommends); truncated outputs are
//   retried with a larger token budget, unusable ones once more.

const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
val EFFORT: Map<String, String> = mapOf(
    "extract" to "low", "consolidate" to "medium", "merge" to "medium", "write" to "high", "section" to "high",
    "script" to "medium", "judge" to "medium", "revise" to "medium",
)
val MAX_TOKENS: Map<String, Int> = mapOf(
    "extract" to 16_000, "consolidate" to 32_000, "merge" to 32_000, "write" to 32_000, "section" to 16_000,
    "script" to 32_000, "judge" to 16_000, "revise" to 16_000,
)
const val TOKEN_CEILING = 64_000

/**
 * The model to price [stage] with before the engine has looked one up: [override] when the user chose one,
 * else the Opus family the engine resolves to by default (the server's `settings.model_for(...)`, whose None
 * prices as Opus).
 */
@Suppress("UNUSED_PARAMETER") // one model for every stage on the phone; the server can set one per stage
fun modelFor(stage: String, override: String? = null): String = override?.takeIf { it.isNotEmpty() } ?: "opus"

/** The JSON schema a stage's output must follow, and how to read it. */
internal class OutputSchema<T>(val name: String, val text: String, val serializer: KSerializer<T>) {
    /** The schema as the SDK sends it. */
    val properties: Map<String, JsonValue> by lazy { tree.mapValues { (_, value) -> JsonValue.from(plain(value)) } }

    /** The schema for the light check of what comes back. */
    val tree: JsonObject by lazy { Json.parseToJsonElement(text).jsonObject }

    companion object {
        val EXTRACTION = OutputSchema("ExtractionOutput", OutputSchemas.EXTRACTION_OUTPUT, ExtractionOutput.serializer())
        val CONSOLIDATION = OutputSchema("ConsolidationOutput", OutputSchemas.CONSOLIDATION_OUTPUT, ConsolidationOutput.serializer())
        val DIGEST = OutputSchema("DigestOutput", OutputSchemas.DIGEST_OUTPUT, DigestOutput.serializer())
        val SCRIPT = OutputSchema("ScriptOutput", OutputSchemas.SCRIPT_OUTPUT, ScriptOutput.serializer())
        val JUDGE = OutputSchema("JudgeOutput", OutputSchemas.JUDGE_OUTPUT, JudgeOutput.serializer())
        val REVISE = OutputSchema("ReviseOutput", OutputSchemas.REVISE_OUTPUT, ReviseOutput.serializer())

        fun named(name: String): OutputSchema<*> = listOf(EXTRACTION, CONSOLIDATION, DIGEST, SCRIPT, JUDGE, REVISE)
            .firstOrNull { it.name == name } ?: throw NoSuchElementException(name)
    }
}

/** [value] as plain Java maps, lists and values, which the SDK's JsonValue takes. */
private fun plain(value: JsonElement): Any? = when (value) {
    is JsonNull -> null
    is JsonObject -> value.mapValuesTo(LinkedHashMap()) { plain(it.value) }
    is JsonArray -> value.map(::plain)
    is JsonPrimitive -> if (value.isString) value.content else value.booleanOrNull ?: value.longOrNull ?: value.doubleOrNull
}

/**
 * Structured output that doesn't follow the schema. kotlinx decoding checks types and required fields; this
 * adds the enum values (Pydantic's Literal types), so an answer the server would reject is rejected here too.
 */
internal fun schemaProblem(value: JsonElement, schema: JsonObject, defs: JsonObject?, path: String = "$"): String? {
    (schema["\$ref"] as? JsonPrimitive)?.let { ref ->
        val target = defs?.get(ref.content.substringAfterLast('/')) as? JsonObject ?: return null
        return schemaProblem(value, target, defs, path)
    }
    (schema["anyOf"] as? JsonArray)?.let { options ->
        val problems = options.map { schemaProblem(value, it.jsonObject, defs, path) }
        return if (problems.any { it == null }) null else problems.first()
    }
    (schema["enum"] as? JsonArray)?.let { allowed ->
        if (value !in allowed) return "$path: $value is not one of $allowed"
    }
    val primitive = value as? JsonPrimitive
    when ((schema["type"] as? JsonPrimitive)?.content) {
        "object" -> {
            if (value !is JsonObject) return "$path should be an object"
            for (name in (schema["required"] as? JsonArray).orEmpty()) {
                if (name.jsonPrimitive.content !in value) return "$path.${name.jsonPrimitive.content} is missing"
            }
            val properties = schema["properties"] as? JsonObject ?: return null
            for ((name, sub) in properties) {
                val item = value[name] ?: continue
                schemaProblem(item, sub.jsonObject, defs, "$path.$name")?.let { return it }
            }
        }
        "array" -> {
            if (value !is JsonArray) return "$path should be a list"
            val items = schema["items"] as? JsonObject ?: return null
            value.forEachIndexed { i, item -> schemaProblem(item, items, defs, "$path[$i]")?.let { return it } }
        }
        "string" -> if (primitive == null || !primitive.isString) return "$path should be a string"
        "integer" -> {
            val number = primitive?.takeIf { !it.isString }?.doubleOrNull
            if (number == null || number != Math.floor(number) || number.isInfinite()) return "$path should be an integer"
        }
        "number" -> if (primitive == null || primitive.isString || primitive.doubleOrNull == null) return "$path should be a number"
        "boolean" -> if (primitive == null || primitive.isString || primitive.booleanOrNull == null) return "$path should be true or false"
        "null" -> if (value !is JsonNull) return "$path should be null"
    }
    return null
}

/** The newest Opus-tier model this key can use (falls back to the newest model). */
internal fun resolveDefaultModel(client: AnthropicClient): String {
    val models: List<ModelInfo> = try {
        client.models().list(ModelListParams.builder().limit(100L).build()).autoPager().toList()
    } catch (e: Exception) {
        throw EngineError("Couldn't list models with this API key: ${describe(e)}")
    }
    if (models.isEmpty()) throw EngineError("No models are available for this API key.")

    fun created(m: ModelInfo): Instant = try {
        m.createdAt().toInstant()
    } catch (e: Exception) {
        Instant.MIN
    }

    fun displayName(m: ModelInfo): String = try {
        m.displayName()
    } catch (e: Exception) {
        ""
    }

    val opus = models.filter { "opus" in "${it.id()} ${displayName(it)}".lowercase() }
    var best: ModelInfo? = null
    for (m in opus.ifEmpty { models }) {
        if (best == null || created(m) > created(best)) best = m // max(): the first of the newest
    }
    return best!!.id()
}

private fun describe(e: Throwable): String = e.message?.takeIf { it.isNotEmpty() } ?: e.javaClass.simpleName

/** The prompt of a consolidation call: [consolidateContent] with the comments it must cover, sorted. */
internal fun consolidatePrompt(req: ConsolidateRequest): Pair<String, String> {
    val contributions = LinkedHashMap<String, Contribution>()
    for (c in req.contributions) contributions[c.id] = c
    return consolidateContent(req, requiredCommentIds(req.snapshot, contributions).sortedWith(PY_STRING_ORDER))
}

/** The prompt of a section rewrite, with the section as it reads now. */
internal fun sectionPrompt(req: SectionRequest): Pair<String, String> {
    val section = req.doc.sections.firstOrNull { it.id == req.outline.id }
    return sectionContent(req, if (section != null) renderSectionText(req.doc, section) else "(empty)")
}

/** The rewritten section in what a section call returned: the one for [outlineId], else the first one. */
internal fun pickSection(output: DigestOutput, outlineId: String): WSection {
    output.sections.firstOrNull { it.outlineId == outlineId }?.let { return it }
    val first = output.sections.firstOrNull() ?: throw EngineError("The rewrite returned no section.")
    first.outlineId = outlineId
    return first
}

/**
 * The Claude engine, with the user's API key. Calls block (they stream the answer, so a long one doesn't time out);
 * the pipeline runs several at once, which the SDK client allows.
 *
 * [modelOverride]: the model for every stage (the server's LISTENER_MODEL); null looks one up with the Models API.
 * [baseUrl]: another API address (tests use a mock server); null is Anthropic's API.
 */
class ClaudeEngine(apiKey: String, private val modelOverride: String? = null, baseUrl: String? = null) : Engine {
    override val name: String = "claude"
    override val supportsJudge: Boolean = true

    /** Economy mode (Message Batches) isn't offered on the phone: a batch can take hours. */
    override val supportsBatch: Boolean = false

    private val client: AnthropicClient
    private val lock = Any()
    private var defaultModel: String? = null

    init {
        if (apiKey.isBlank()) throw EngineError("No Claude API key was given.")
        client = AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .maxRetries(4)
            .timeout(LONG_CALLS)
            // The headers agreed with the app. With x-api-key set the SDK adds no "Authorization: Bearer" header, and a
            // client-level anthropic-version replaces the SDK's default (2026-10-21) instead of being sent twice.
            .putHeader("x-api-key", apiKey)
            .putHeader("anthropic-version", API_VERSION)
            .apply { baseUrl?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let(::baseUrl) }
            .build()
    }

    // ---------------------------------------------------------------- models
    fun model(stage: String): String {
        val explicit = modelOverride
        if (!explicit.isNullOrEmpty()) return explicit
        synchronized(lock) {
            return defaultModel ?: resolveDefaultModel(client).also { defaultModel = it }
        }
    }

    override fun identity(stage: String): JsonObject = JsonObject(
        linkedMapOf(
            "engine" to JsonPrimitive("claude"),
            "model" to JsonPrimitive(model(stage)),
            "effort" to JsonPrimitive(EFFORT.getValue(stage)),
            "prompt" to JsonPrimitive(promptVersion(stage)),
        ),
    )

    // ------------------------------------------------------------------ core
    /** The request for one call (Python's params() plus the stream's beta header and fallbacks). */
    internal fun params(
        stage: String,
        stable: String,
        variable: String,
        schema: OutputSchema<*>,
        maxTokens: Int? = null,
        model: String? = null,
    ): MessageCreateParams {
        val ephemeral = BetaCacheControlEphemeral.builder().build()
        return MessageCreateParams.builder()
            .model(model ?: model(stage))
            .maxTokens((maxTokens ?: MAX_TOKENS.getValue(stage)).toLong())
            .systemOfBetaTextBlockParams(
                listOf(BetaTextBlockParam.builder().text(systemPrompt(stage)).cacheControl(ephemeral).build()),
            )
            .addUserMessageOfContentBlockParams(
                listOf(
                    BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(stable).cacheControl(ephemeral).build()),
                    BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(variable).build()),
                ),
            )
            .thinking(BetaThinkingConfigAdaptive.builder().build())
            .outputConfig(
                BetaOutputConfig.builder()
                    .effort(BetaOutputConfig.Effort.of(EFFORT.getValue(stage)))
                    .format(
                        BetaJsonOutputFormat.builder()
                            .schema(BetaJsonOutputFormat.Schema.builder().putAllAdditionalProperties(schema.properties).build())
                            .build(),
                    )
                    .build(),
            )
            .addBeta(FALLBACK_BETA)
            .fallbacksDefault()
            .build()
    }

    internal fun <T> call(stage: String, content: Pair<String, String>, schema: OutputSchema<T>): Pair<T, Usage> {
        val (stable, variable) = content
        var maxTokens = MAX_TOKENS.getValue(stage)
        var model = model(stage)
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            val params = params(stage, stable, variable, schema, maxTokens = maxTokens, model = model)
            val started = System.nanoTime()
            val message = try {
                stream(params)
            } catch (e: EngineError) {
                throw e
            } catch (e: Exception) {
                throw EngineError("The $stage call failed: ${describe(e)}").apply { initCause(e) }
            }
            val usage = usage(message, started)
            val stop = message.stopReason().map { it.asString() }.orElse(null)
            if (stop == "refusal") {
                val details = message.stopDetails().orElse(null)
                val recommended = details?.recommendedModel()?.orElse(null)
                if (!recommended.isNullOrEmpty() && recommended != model && attempt == 0) {
                    model = recommended
                    continue
                }
                throw RefusalError(stage, details?.category()?.map { it.asString() }?.orElse(null), details?.explanation()?.orElse(null))
            }
            if (stop == "max_tokens") {
                if (maxTokens >= TOKEN_CEILING) throw EngineError("The $stage output was too long even with $maxTokens tokens.")
                maxTokens = minOf(TOKEN_CEILING, maxTokens * 2)
                continue
            }
            try {
                return parse(message, schema) to usage
            } catch (e: IllegalArgumentException) {
                lastError = e
            }
        }
        throw EngineError("The $stage step returned unusable output: ${lastError?.let(::describe) ?: "None"}")
    }

    private fun stream(params: MessageCreateParams): BetaMessage {
        val accumulator = BetaMessageAccumulator.create()
        client.beta().messages().createStreaming(params).use { response ->
            response.stream().forEach { accumulator.accumulate(it) }
        }
        return accumulator.message()
    }

    private fun usage(message: BetaMessage, started: Long): Usage {
        val u = message.usage()
        val model = message.model().asString()
        val inp = u.inputTokens().toInt()
        val out = u.outputTokens().toInt()
        val cacheRead = u.cacheReadInputTokens().orElse(0L).toInt()
        val cacheWrite = u.cacheCreationInputTokens().orElse(0L).toInt()
        return Usage(
            model = model, inputTokens = inp, outputTokens = out, cacheReadTokens = cacheRead, cacheWriteTokens = cacheWrite,
            costUsd = Pricing.cost(model, inputTokens = inp, outputTokens = out, cacheRead = cacheRead, cacheWrite = cacheWrite),
            durationMs = ((System.nanoTime() - started) / 1_000_000).toInt(),
        )
    }

    // ---------------------------------------------------------------- stages
    override fun extract(req: ExtractRequest): Pair<ExtractionOutput, Usage> =
        call("extract", extractContent(req), OutputSchema.EXTRACTION)

    override fun consolidate(req: ConsolidateRequest): Pair<ConsolidationOutput, Usage> =
        call("consolidate", consolidatePrompt(req), OutputSchema.CONSOLIDATION)

    override fun merge(req: MergeRequest): Pair<ConsolidationOutput, Usage> =
        call("merge", mergeContent(req), OutputSchema.CONSOLIDATION)

    override fun writeDigest(req: WriteRequest): Pair<DigestOutput, Usage> = call("write", writeContent(req), OutputSchema.DIGEST)

    override fun writeScript(req: ScriptRequest): Pair<ScriptOutput, Usage> = call("script", scriptContent(req), OutputSchema.SCRIPT)

    override fun judge(req: JudgeRequest): Pair<JudgeOutput?, Usage> = call("judge", judgeContent(req), OutputSchema.JUDGE)

    override fun revise(req: ReviseRequest): Pair<ReviseOutput?, Usage> = call("revise", reviseContent(req), OutputSchema.REVISE)

    override fun regenerateSection(req: SectionRequest): Pair<WSection, Usage> {
        val (output, usage) = call("section", sectionPrompt(req), OutputSchema.DIGEST)
        return pickSection(output, req.outline.id) to usage
    }

    companion object {
        /**
         * The API version every request sends. The SDK (like the server's Python SDK) defaults to 2026-10-21; that
         * version only changes requests this engine never makes (sampling settings, documents in assistant turns,
         * citations in user turns, Admin API fields), so both answer these requests the same way.
         */
        internal const val API_VERSION = "2023-06-01"

        /**
         * Up to an hour for a whole call, at most ten minutes without a byte (the Python SDK's read timeout): a long
         * answer on a slow phone connection mustn't be cut off at the SDK's default ten-minute total.
         */
        internal val LONG_CALLS: Timeout = Timeout.builder()
            .read(Duration.ofMinutes(10))
            .request(Duration.ofHours(1))
            .build()

        /** The text blocks of [message] (thinking blocks are skipped), decoded and checked against [schema]. */
        internal fun <T> parse(message: BetaMessage, schema: OutputSchema<T>): T {
            val text = message.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString("")
            return parseText(text, schema)
        }

        internal fun <T> parseText(text: String, schema: OutputSchema<T>): T {
            if (pyStrip(text).isEmpty()) throw IllegalArgumentException("empty response")
            val tree = Json.parseToJsonElement(text)
            schemaProblem(tree, schema.tree, schema.tree["\$defs"] as? JsonObject)?.let { throw IllegalArgumentException(it) }
            return DigestJson.decodeFromJsonElement(schema.serializer, tree)
        }
    }
}
