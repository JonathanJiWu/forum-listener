package app.forumlistener.digest.llm

import app.forumlistener.digest.pipeline.Chunk
import app.forumlistener.digest.pipeline.DigestOptions
import app.forumlistener.digest.pipeline.MergeFact
import app.forumlistener.digest.pipeline.MergePosition
import app.forumlistener.digest.pipeline.OutlineSection
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.ConsolidationOutput
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.DigestOutput
import app.forumlistener.digest.schema.Exchange
import app.forumlistener.digest.schema.ExtractionOutput
import app.forumlistener.digest.schema.JudgeOutput
import app.forumlistener.digest.schema.ReviseOutput
import app.forumlistener.digest.schema.ScriptOutput
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.schema.WSection
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The analysis-engine interface shared by the Claude engine and the code-only engines (listener/llm/base.py).

/** An analysis call failed in a way the user should see. */
open class EngineError(message: String) : RuntimeException(message)

/** The model declined a step (stop reason "refusal"). */
class RefusalError(val stage: String, val category: String?, val explanation: String?) : EngineError(
    "The model declined the $stage step${if (category.isNullOrEmpty()) "" else " ($category)"}. " +
        (explanation?.ifEmpty { null } ?: "This can happen with threads about sensitive topics."),
)

/** The job went over its cost limit. */
class BudgetExceeded(message: String) : EngineError(message)

/** Tokens, cost and time of one engine call. The JSON (snake_case) is Python's asdict(usage). */
@Serializable
data class Usage(
    val model: String? = null,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val costUsd: Double = 0.0,
    val durationMs: Int = 0,
    val note: String? = null,
)

class ExtractRequest(
    val snapshot: ThreadSnapshot,
    val chunk: Chunk,
    val threadTypeHint: String,
    val feedback: List<String> = emptyList(),
)

class ConsolidateRequest(
    val snapshot: ThreadSnapshot,
    val contributions: List<Contribution>,
    val exchanges: List<Exchange>,
    val threadTypeHint: String,
    val focus: String? = null,
    val feedback: List<String> = emptyList(),
    /** "2/5" when consolidating one group of a large thread. */
    val group: String? = null,
)

class MergeRequest(
    val snapshot: ThreadSnapshot,
    val positions: List<MergePosition>,
    val facts: List<MergeFact>,
    val partials: List<ConsolidationOutput>,
    val threadTypeHint: String,
    val focus: String? = null,
)

class WriteRequest(
    val snapshot: ThreadSnapshot,
    val analysis: Analysis,
    val outline: List<OutlineSection>,
    val options: DigestOptions,
    val doc: DigestDoc,
)

class ScriptRequest(val doc: DigestDoc, val analysis: Analysis, val options: DigestOptions, val intro: List<String>)

class JudgeRequest(val doc: DigestDoc, val analysis: Analysis, val snapshot: ThreadSnapshot, val sentences: List<Sentence>)

class ReviseRequest(val doc: DigestDoc, val analysis: Analysis, val snapshot: ThreadSnapshot, val sentences: List<Sentence>)

class SectionRequest(
    val doc: DigestDoc,
    val analysis: Analysis,
    val snapshot: ThreadSnapshot,
    val outline: OutlineSection,
    val options: DigestOptions,
    val instruction: String,
)

/**
 * An analysis engine. Each call returns (output, usage). Calls may block (network); the pipeline runs
 * extraction calls on several threads at once, so implementations must be thread-safe.
 */
interface Engine {
    val name: String
    val supportsJudge: Boolean get() = false
    val supportsBatch: Boolean get() = false

    /** True: retrying with feedback can't change the output. */
    val deterministic: Boolean get() = false

    /** Contributions per consolidation call; null: no limit. */
    val consolidationGroupLimit: Int? get() = 450

    /** Everything about the engine that affects a stage's output (part of the cache key). */
    fun identity(stage: String): JsonObject = JsonObject(mapOf("engine" to JsonPrimitive(name)))

    fun extract(req: ExtractRequest): Pair<ExtractionOutput, Usage> = notImplemented("extract")

    /** [progress]: (done, total, message). */
    fun extractBatch(
        reqs: List<ExtractRequest>,
        progress: ((done: Int, total: Int, message: String) -> Unit)? = null,
    ): List<Pair<ExtractionOutput, Usage>> = reqs.map { extract(it) }

    fun consolidate(req: ConsolidateRequest): Pair<ConsolidationOutput, Usage> = notImplemented("consolidate")

    fun merge(req: MergeRequest): Pair<ConsolidationOutput, Usage> = notImplemented("merge")

    fun writeDigest(req: WriteRequest): Pair<DigestOutput, Usage> = notImplemented("write")

    fun writeScript(req: ScriptRequest): Pair<ScriptOutput, Usage> = notImplemented("script")

    fun judge(req: JudgeRequest): Pair<JudgeOutput?, Usage> = null to Usage(note = "judge skipped")

    fun revise(req: ReviseRequest): Pair<ReviseOutput?, Usage> = null to Usage(note = "revise skipped")

    fun regenerateSection(req: SectionRequest): Pair<WSection, Usage> = notImplemented("section")

    private fun notImplemented(stage: String): Nothing =
        throw UnsupportedOperationException("The $name engine can't do the $stage step.")
}

/**
 * The engine for re-checking a digest after an edit (the server's `services.recheck`, which uses the offline
 * engine): the pipeline only runs its code checks with it. It makes no model calls; every model step throws.
 */
class ChecksOnlyEngine : Engine {
    override val name: String = "checks"
    override val deterministic: Boolean = true
    override val consolidationGroupLimit: Int? = null
}
