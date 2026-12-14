package app.forumlistener.local

import app.forumlistener.data.api.ApiJson
import app.forumlistener.data.api.Estimate
import app.forumlistener.digest.ArtifactCache
import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.llm.ChecksOnlyEngine
import app.forumlistener.digest.llm.ClaudeEngine
import app.forumlistener.digest.llm.Engine
import app.forumlistener.digest.llm.EngineError
import app.forumlistener.digest.llm.modelFor
import app.forumlistener.digest.pipeline.DigestOptions
import app.forumlistener.digest.pipeline.Pipeline
import app.forumlistener.digest.pipeline.Reporter
import app.forumlistener.digest.pipeline.estimateCost
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import app.forumlistener.digest.pipeline.removeSentence as pipelineRemoveSentence
import app.forumlistener.digest.pipeline.toMarkdown as pipelineMarkdown

/**
 * The digest engine as the phone uses it: digests are always written by Claude with the key
 * from Settings (there is no offline engine on the phone yet), economy mode is off (the batch
 * API can take hours), and the options and estimates have the server's JSON shapes.
 */
class LocalEngine(
    private val store: LocalStore,
    private val services: LocalServices,
    private val keys: ClaudeKeyStore,
    private val maxCostUsd: () -> Double,
    /** Tests point the engine at a mock server; null is Anthropic's API. */
    private val baseUrl: String? = null,
) {
    /** The engine name the API reports for new digests (config.engine_name()). */
    val name = "anthropic"

    fun cache() = ArtifactCache(store.artifactsDir)

    /** The engine that writes new digests, and rewrites sections of one Claude wrote. */
    fun claude(): Engine {
        val key = keys.get() ?: throw EngineError(
            if (keys.saved) "The Claude API key saved on this phone can't be read any more; add it again in Settings."
            else "Add your Claude API key in Settings first: this phone writes digests with Claude, billed to your key.",
        )
        return ClaudeEngine(key, baseUrl = baseUrl)
    }

    /** The engine for an existing digest (jobs._engine_for). */
    fun engineFor(doc: DigestDoc): Engine {
        if (doc.engine == "heuristic") {
            throw EngineError("This digest was made by the offline engine, which this phone doesn't have; make a new digest instead.")
        }
        return claude()
    }

    fun pipeline(engine: Engine, reporter: Reporter = Reporter()) = Pipeline(engine, cache(), reporter, CONCURRENCY)

    // ------------------------------------------------------------------- options
    /** Options from the preflight screen (common.options_from): missing fields get the defaults. Throws IllegalArgumentException. */
    fun optionsFrom(values: JsonObject): DigestOptions {
        fun get(key: String, default: String): String {
            val value = values[key]
            if (value == null || value is JsonNull) return default
            val text = (value as? JsonPrimitive)?.content ?: value.toString()
            return text.ifEmpty { default }
        }
        return DigestOptions(
            length = get("length", "standard"),
            style = get("style", "narrator"),
            names = get("names", "main"),
            coverage = get("coverage", "top"),
            maxComments = get("max_comments", "2000").trim().toIntOrNull() ?: 2000,
            focus = get("focus", "").ifEmpty { null },
            reviewGate = get("review_gate", "auto_hold"),
            economy = false,
            makeAudio = truthy(values["make_audio"]),
        )
    }

    /** Options saved earlier (the last digest's, or a digest's own); anything unreadable gives the defaults. */
    fun options(values: JsonObject): DigestOptions = try {
        DigestJson.decodeFromJsonElement(DigestOptions.serializer(), values).also { it.economy = false }
    } catch (e: Exception) {
        DigestOptions()
    }

    /** A digest's own options, as its jobs need them (they were checked when it was made). */
    fun docOptions(doc: DigestDoc): DigestOptions = DigestJson.decodeFromJsonElement(DigestOptions.serializer(), doc.options)

    /** The options as the app's API model. */
    fun apiOptions(o: DigestOptions) = app.forumlistener.data.api.DigestOptions(
        length = o.length, style = o.style, names = o.names, coverage = o.coverage, reviewGate = o.reviewGate,
        maxComments = o.maxComments, focus = o.focus, economy = false, makeAudio = o.makeAudio,
    )

    /** The options as stored with a job and a digest (model_dump(mode="json")). */
    fun optionsJson(o: DigestOptions): JsonObject = DigestJson.encodeToJsonElement(DigestOptions.serializer(), o).jsonObject

    // ------------------------------------------------------------------ estimate
    /** Time and cost before a digest is made (common.estimate), with this phone's voices for the audio time. */
    fun estimate(snapshot: ThreadSnapshot, options: DigestOptions): Estimate {
        val est = estimateCost(snapshot, options, model = modelFor("extract"), engineName = "claude").toMutableMap()
        val high = est["high_usd"].number()
        val limit = maxCostUsd()
        est["engine"] = JsonPrimitive("claude")
        est["over_limit"] = JsonPrimitive(limit > 0 && high > limit)
        val audio = if (options.makeAudio) options.targetMinutes * AUDIO_MINUTES_PER_MINUTE else 0.0
        val total = est["minutes"].number() + audio
        est["audio_minutes"] = JsonPrimitive(pyRound(audio, 1))
        est["total_label"] = JsonPrimitive(if (total < 1) "under a minute" else "about ${pyRoundInt(total)} min")
        return ApiJson.decodeFromJsonElement(Estimate.serializer(), JsonObject(est))
    }

    // ---------------------------------------------------------------- after edits
    /**
     * Runs the code checks (quotes, citations, names, numbers) again after an edit, with no model
     * calls. False when the analysis behind the digest is gone, so the checks were skipped.
     */
    fun recheck(doc: DigestDoc): Boolean {
        val analysis = Pipeline(ChecksOnlyEngine(), cache()).loadAnalysis(doc.analysisKey) ?: return false
        val snapshot = try {
            services.loadSnapshot(doc.snapshotId)
        } catch (e: Exception) {
            return false
        }
        val options = try {
            docOptions(doc)
        } catch (e: Exception) {
            return false
        }
        Pipeline(ChecksOnlyEngine()).recheck(doc, analysis, snapshot, options)
        return true
    }

    fun toMarkdown(doc: DigestDoc): String = pipelineMarkdown(doc)

    companion object {
        /** Claude calls in flight at once (the server's default). */
        const val CONCURRENCY = 4
        /** Minutes of work per minute of audio with the phone's voices (much faster than real time). */
        const val AUDIO_MINUTES_PER_MINUTE = 0.15

        fun removeSentence(doc: DigestDoc, sentenceId: String): Boolean = pipelineRemoveSentence(doc, sentenceId)

        private fun truthy(value: JsonElement?): Boolean {
            val p = value as? JsonPrimitive ?: return false
            if (p is JsonNull) return false
            if (!p.isString) p.content.toBooleanStrictOrNull()?.let { return it }
            return p.content.lowercase() in setOf("on", "true", "1", "yes")
        }

        private fun JsonElement?.number(): Double = (this as? JsonPrimitive)?.doubleOrNull ?: 0.0
    }
}
