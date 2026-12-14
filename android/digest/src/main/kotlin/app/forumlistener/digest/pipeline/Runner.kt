package app.forumlistener.digest.pipeline

import app.forumlistener.digest.ArtifactCache
import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.hashObj
import app.forumlistener.digest.humanInt
import app.forumlistener.digest.llm.BudgetExceeded
import app.forumlistener.digest.llm.ConsolidateRequest
import app.forumlistener.digest.llm.Engine
import app.forumlistener.digest.llm.EngineError
import app.forumlistener.digest.llm.ExtractRequest
import app.forumlistener.digest.llm.JudgeRequest
import app.forumlistener.digest.llm.MergeRequest
import app.forumlistener.digest.llm.Pricing
import app.forumlistener.digest.llm.ReviseRequest
import app.forumlistener.digest.llm.ScriptRequest
import app.forumlistener.digest.llm.SectionRequest
import app.forumlistener.digest.llm.Usage
import app.forumlistener.digest.llm.WriteRequest
import app.forumlistener.digest.pyFixed
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.AnalysisCoverage
import app.forumlistener.digest.schema.ConsolidationOutput
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.CostInfo
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.DigestOutput
import app.forumlistener.digest.schema.Exchange
import app.forumlistener.digest.schema.ExtractionOutput
import app.forumlistener.digest.schema.Flag
import app.forumlistener.digest.schema.JudgeOutput
import app.forumlistener.digest.schema.ReviseOutput
import app.forumlistener.digest.schema.ScriptOutput
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.shortDate
import app.forumlistener.digest.thread.ThreadSnapshot
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Run the digest pipeline (listener/pipeline/runner.py, PLAN §4):
// triage → extract (map, in parallel) → consolidate (reduce) → stats and ranking → outline → write → script →
// verify (checks, judge, one revise round).
//
// Every engine call goes through the artifact cache, keyed by everything that affects its output, so a resumed
// job skips finished work and a refreshed thread only re-reads the chunks that changed. Costs are tracked per
// stage and a job stops at the cost limit.

/** The analysis of a thread (the schema's model; the app imports it from here). */
typealias Analysis = app.forumlistener.digest.schema.Analysis

const val PIPELINE_VERSION = "2"
const val JUDGE_BATCH = 60

/** Share of the progress bar for each stage. */
val STAGES: List<Pair<String, Double>> = listOf(
    "triage" to 0.02, "extract" to 0.53, "consolidate" to 0.13, "write" to 0.14, "script" to 0.10, "verify" to 0.08,
)

/** The user cancelled the job. */
class Cancelled(message: String = "Cancelled.") : RuntimeException(message)

/** Progress, log lines, cost accounting and the cost limit for one job. The callbacks may run on worker threads. */
class Reporter(
    progress: (stage: String, overall: Double, message: String) -> Unit = { _, _, _ -> },
    log: (level: String, message: String, stage: String?) -> Unit = { _, _, _ -> },
    record: (stage: String, usage: Usage, cached: Boolean) -> Unit = { _, _, _ -> },
    val maxCostUsd: Double? = null,
    cancelled: () -> Boolean = { false },
) {
    private val progressFn = progress
    private val logFn = log
    private val recordFn = record
    private val cancelledFn = cancelled
    private val lock = Any()
    val cost: CostInfo = CostInfo()

    fun check() {
        if (cancelledFn()) throw Cancelled("Cancelled.")
    }

    fun stage(stage: String, fraction: Double = 0.0, message: String = "") {
        check()
        var done = 0.0
        var overall: Double? = null
        for ((name, weight) in STAGES) {
            if (name == stage) {
                val upper = if (fraction < 1.0) fraction else 1.0 // min(1.0, fraction)
                overall = done + weight * (if (upper > 0.0) upper else 0.0) // max(0.0, ...)
                break
            }
            done += weight
        }
        progressFn(stage, pyRound(overall ?: done, 4), message)
    }

    fun log(message: String, level: String = "info", stage: String? = null) {
        logFn(level, message, stage)
    }

    fun usage(stage: String, usage: Usage, cached: Boolean) {
        val over: Boolean
        val spent: Double
        synchronized(lock) {
            val info = cost
            if (cached) {
                info.cachedCalls += 1
            } else {
                info.calls += 1
                info.usd = pyRound(info.usd + usage.costUsd, 6)
                info.inputTokens += usage.inputTokens + usage.cacheReadTokens + usage.cacheWriteTokens
                info.outputTokens += usage.outputTokens
                info.byStage[stage] = pyRound((info.byStage[stage] ?: 0.0) + usage.costUsd, 6)
            }
            over = maxCostUsd != null && maxCostUsd > 0 && info.usd > maxCostUsd
            spent = info.usd
        }
        recordFn(stage, usage, cached)
        if (over) {
            throw BudgetExceeded(
                "This digest has cost \$${pyFixed(spent, 2)} so far, over the \$${pyFixed(maxCostUsd!!, 2)} " +
                    "limit. Raise the limit in Settings, or choose fewer comments.",
            )
        }
    }

    /** A copy of the running cost (model_copy(deep=True)). */
    fun costCopy(): CostInfo = synchronized(lock) { cost.copy(byStage = LinkedHashMap(cost.byStage)) }
}

// ---------------------------------------------------------------- helpers
fun coverageDict(snapshot: ThreadSnapshot, analysis: Analysis): JsonObject {
    val cov = snapshot.coverage
    val acov = analysis.coverage
    return buildJsonObject {
        put("captured", cov.captured)
        put("reported", cov.reported)
        put("with_content", cov.withContent)
        put("analyzed", acov.commentsSelected)
        put("skipped_budget", acov.commentsSkippedBudget)
        put("noise", acov.commentsNoise)
        put("failed", acov.commentsFailed)
        put("contributions", acov.contributions)
        put("deleted", cov.deleted)
        put("removed", cov.removed)
        put("bots", cov.bots)
        put("unexpanded_comments", cov.unexpandedComments)
        put("continue_threads", cov.continueThreads)
        put("partial", cov.partial)
        put("mode", cov.mode)
        put("distinct_authors", analysis.distinctAuthors)
        put("injections", snapshot.comments.values.count { it.state == "ok" && looksLikeInjection(it.text) })
    }
}

/** Contributions from comments that weren't in the previous capture, OP's first, then by score. */
fun whatsNewIds(snapshot: ThreadSnapshot, previous: ThreadSnapshot, analysis: Analysis): List<String> {
    val old = previous.comments.keys
    val new = analysis.contributions.values.filter {
        !it.generated && it.commentId != "post" && it.commentId !in old && !it.quote.isNullOrEmpty()
    }
    val order = compareBy<Contribution>({ !it.isOp }, { -(it.score ?: 0) }).thenBy(PY_STRING_ORDER) { it.id }
    return new.sortedWith(order).map { it.id }
}

private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement = DigestJson.encodeToJsonElement(serializer, value)

private fun materialHash(analysis: Analysis): String = hashObj(encode(Analysis.serializer(), analysis))

private fun pairs(flags: List<Flag>): JsonArray = JsonArray(
    flags.map { it.code to it.message }
        .sortedWith(compareBy(PY_STRING_ORDER) { p: Pair<String, String> -> p.first }.thenBy(PY_STRING_ORDER) { it.second })
        .map { (code, message) -> JsonArray(listOf(JsonPrimitive(code), JsonPrimitive(message))) },
)

private fun sentenceMaterial(sentences: List<Sentence>): JsonArray = JsonArray(
    sentences.map { s ->
        JsonArray(listOf(JsonPrimitive(s.id), JsonPrimitive(s.text), strings(s.cites), pairs(s.flags.filter { it.source == "check" })))
    },
)

private fun authorsMaterial(doc: DigestDoc): JsonObject =
    JsonObject(doc.authors.mapValues { (_, a) -> JsonArray(listOf(JsonPrimitive(a.main), JsonPrimitive(a.descriptor))) })

/** The sentences of a point and its sub-points, in order. */
private fun walk(point: app.forumlistener.digest.schema.Point): List<Sentence> = walkPoints(listOf(point)).flatMap { it.sentences }

private class NamedThreads(private val prefix: String) : ThreadFactory {
    private val count = AtomicInteger()
    override fun newThread(r: Runnable): Thread = Thread(r, "$prefix-${count.incrementAndGet()}").apply { isDaemon = true }
}

// ---------------------------------------------------------------- pipeline
class Pipeline(
    val engine: Engine,
    cache: ArtifactCache? = null,
    val reporter: Reporter = Reporter(),
    concurrency: Int = 4,
) {
    val cache: ArtifactCache = cache ?: ArtifactCache(null)
    val concurrency: Int = maxOf(1, concurrency)

    /** Chunk sizes for triage (the parity tests use small ones, as the Python tests do). */
    internal var chunkMaxTokens: Int = CHUNK_MAX_TOKENS
    internal var chunkMinTokens: Int = CHUNK_MIN_TOKENS

    // ------------------------------------------------------------ caching
    private fun key(stage: String, material: JsonElement): String =
        ArtifactCache.key(stage, JsonPrimitive(PIPELINE_VERSION), engine.identity(stage), material)

    private fun <T : Any> cached(
        stage: String,
        material: JsonElement,
        serializer: KSerializer<T>,
        call: () -> Pair<T?, Usage>,
    ): T? {
        val key = key(stage, material)
        val hit = cache.getJson(stage, key)
        if (hit != null) {
            val value = try {
                DigestJson.decodeFromJsonElement(serializer, hit)
            } catch (e: IllegalArgumentException) {
                null
            }
            if (value != null) {
                reporter.usage(stage, Usage(note = "cached"), cached = true)
                return value
            }
        }
        reporter.check()
        val (value, usage) = call()
        reporter.usage(stage, usage, cached = false)
        if (value != null) cache.putJson(stage, key, encode(serializer, value))
        return value
    }

    fun analysisKey(snapshot: ThreadSnapshot, options: DigestOptions): String = ArtifactCache.key(
        "analysis", JsonPrimitive(PIPELINE_VERSION), JsonPrimitive(snapshot.id), options.analysisKey(),
        JsonPrimitive(options.focus), engine.identity("extract"), engine.identity("consolidate"),
    )

    fun loadAnalysis(key: String?): Analysis? {
        val raw = if (!key.isNullOrEmpty()) cache.getJson("analysis", key) else null
        raw ?: return null
        return try {
            DigestJson.decodeFromJsonElement(Analysis.serializer(), raw)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    // ------------------------------------------------------------ analyze
    fun analyze(snapshot: ThreadSnapshot, options: DigestOptions): Analysis {
        val key = analysisKey(snapshot, options)
        val cachedAnalysis = loadAnalysis(key)
        if (cachedAnalysis != null) {
            reporter.stage("consolidate", 1.0, "Reusing the earlier analysis of this capture")
            return cachedAnalysis
        }
        val rep = reporter
        rep.stage("triage", 0.0, "Sorting comments")
        val tri = triage(snapshot, options.commentBudget, chunkMaxTokens, chunkMinTokens)
        rep.log(
            "${humanInt(tri.selected.size)} comments selected in ${tri.chunks.size} chunk(s); " +
                "${humanInt(tri.noise.size)} set aside as noise or agreement; " +
                "${humanInt(tri.skippedBudget.size)} left out by the comment budget.",
            stage = "triage",
        )
        val results = extractAll(snapshot, tri, options)

        val contributions = LinkedHashMap<String, Contribution>()
        val exchanges = mutableListOf<Exchange>()
        val failed = mutableListOf<String>()
        for (result in results) {
            for (c in result.contributions) contributions[c.id] = c
            exchanges += result.exchanges
            failed += result.missing
        }
        rep.stage("consolidate", 0.0, "Grouping similar points")
        val output = consolidate(snapshot, contributions.values.toList(), exchanges, tri, options)
        val analysis = buildAnalysis(snapshot, engine.name, output, contributions, exchanges, tri.agreements)
        assignRoles(analysis, snapshot)
        computeStats(analysis, snapshot)
        rankAndSelect(analysis, budget = options.positionBudget, minorityQuota = options.minorityQuota, focus = options.focus)
        if (analysis.threadType == "judgment") analysis.verdictTally = verdictTally(analysis, snapshot)
        val noise = HashSet(tri.noise.keys)
        for (r in results) noise.addAll(r.noise)
        analysis.coverage = AnalysisCoverage(
            commentsTotal = snapshot.comments.size, commentsSelected = tri.selected.size,
            commentsSkippedBudget = tri.skippedBudget.size, commentsNoise = noise.size,
            commentsExtracted = contributions.values.filter { it.commentId != "post" }.mapTo(HashSet()) { it.commentId }.size,
            commentsFailed = failed.size, chunks = tri.chunks.size,
            contributions = contributions.size + tri.agreements.size,
        )
        if (failed.isNotEmpty()) {
            analysis.warnings.add("${failed.size} comments couldn't be analyzed and are missing from the digest.")
        }
        if (analysis.unassignedIds.isNotEmpty()) {
            rep.log(
                "${analysis.unassignedIds.size} contributions weren't placed in any position.", stage = "consolidate",
                level = if (analysis.unassignedIds.size > 10) "warning" else "info",
            )
        }
        cache.putJson("analysis", key, encode(Analysis.serializer(), analysis))
        rep.stage("consolidate", 1.0, "Found ${analysis.positions.size} positions in ${analysis.themes.size} themes")
        return analysis
    }

    private fun chunkMaterial(snapshot: ThreadSnapshot, chunk: Chunk, hint: String): String {
        val parts = mutableListOf<JsonElement>(JsonPrimitive(hint), JsonPrimitive(chunk.includesPost))
        if (chunk.includesPost) parts.add(JsonPrimitive(encodePost(snapshot)))
        parts.add(JsonPrimitive(encodeComments(snapshot, chunk.commentIds, chunk.contextIds)))
        return hashObj(JsonArray(parts))
    }

    private fun extractAll(snapshot: ThreadSnapshot, tri: TriageResult, options: DigestOptions): List<ChunkResult> {
        val rep = reporter
        val hint = tri.threadTypeHint
        val chunks = tri.chunks
        val total = maxOf(1, chunks.size)
        val results = HashMap<String, ChunkResult>()
        val pending = mutableListOf<Pair<Chunk, String>>()
        for (chunk in chunks) {
            val key = key("extract", JsonPrimitive(chunkMaterial(snapshot, chunk, hint)))
            val hit = cache.getJson("extract", key)
            if (hit != null) {
                try {
                    results[chunk.id] = validateExtraction(snapshot, chunk, DigestJson.decodeFromJsonElement(ExtractionOutput.serializer(), hit))
                    rep.usage("extract", Usage(note = "cached"), cached = true)
                    continue
                } catch (e: IllegalArgumentException) {
                    // An unreadable cache entry: extract it again.
                }
            }
            pending.add(chunk to key)
        }
        val done = results.size
        rep.stage("extract", done.toDouble() / total, "Reading comments: $done of ${chunks.size} parts done")
        if (done != 0) rep.log("Reused $done of ${chunks.size} parts from an earlier run.", stage = "extract")

        fun finish(chunk: Chunk, key: String, first: ExtractionOutput, usage: Usage): ChunkResult {
            rep.usage("extract", usage, cached = false)
            var output = first
            var result = validateExtraction(snapshot, chunk, output)
            val manyMissing = result.missing.size > maxOf(2.0, 0.1 * chunk.commentIds.size)
            if (!engine.deterministic && (needsRetry(result, chunk) || manyMissing)) {
                val feedback = result.errors.take(20).toMutableList()
                if (result.missing.isNotEmpty()) {
                    feedback.add(
                        "These comments have no contribution and aren't listed as noise: " +
                            result.missing.take(60).joinToString(", "),
                    )
                }
                rep.log("Part ${chunk.id} had ${result.errors.size} problems; retrying once.", stage = "extract")
                rep.check()
                val (retryOutput, retryUsage) = engine.extract(ExtractRequest(snapshot, chunk, hint, feedback))
                rep.usage("extract", retryUsage, cached = false)
                val retry = validateExtraction(snapshot, chunk, retryOutput)
                if (retry.errors.size + retry.missing.size <= result.errors.size + result.missing.size) {
                    result = retry
                    output = retryOutput
                }
            }
            if (result.errors.isNotEmpty()) {
                rep.log("Part ${chunk.id}: ${result.errors.size} items failed validation and were dropped.", level = "warning", stage = "extract")
            }
            cache.putJson("extract", key, encode(ExtractionOutput.serializer(), output))
            return result
        }

        if (pending.isEmpty()) return chunks.map { results.getValue(it.id) }
        if (options.economy && engine.supportsBatch && pending.size > 1) {
            rep.log("Economy mode: sending ${pending.size} parts as one batch (slower, about half the price).", stage = "extract")
            val reqs = pending.map { (chunk, _) -> ExtractRequest(snapshot, chunk, hint) }
            val outputs = engine.extractBatch(reqs) { d, t, m -> rep.stage("extract", (done + d).toDouble() / total, "$m ($d of $t)") }
            for ((item, out) in pending.zip(outputs)) {
                val (chunk, key) = item
                results[chunk.id] = finish(chunk, key, out.first, out.second)
            }
            return chunks.map { results.getValue(it.id) }
        }

        val lock = Any()
        val stop = AtomicBoolean(false)
        var counter = done

        fun work(chunk: Chunk, key: String): Pair<String, ChunkResult> {
            if (stop.get()) throw Cancelled("Stopped.")
            rep.check()
            val (output, usage) = engine.extract(ExtractRequest(snapshot, chunk, hint))
            val result = finish(chunk, key, output, usage)
            val n = synchronized(lock) {
                counter += 1
                counter
            }
            rep.stage("extract", n.toDouble() / total, "Reading comments: $n of ${chunks.size} parts done")
            return chunk.id to result
        }

        val workers = if (engine.deterministic) 1 else minOf(concurrency, pending.size)
        if (workers == 1) {
            for ((chunk, key) in pending) {
                val (cid, result) = work(chunk, key)
                results[cid] = result
            }
        } else {
            val pool = Executors.newFixedThreadPool(workers, NamedThreads("extract"))
            val completion = ExecutorCompletionService<Pair<String, ChunkResult>>(pool)
            val futures = ArrayList<Future<Pair<String, ChunkResult>>>()
            try {
                for ((chunk, key) in pending) futures.add(completion.submit { work(chunk, key) })
                repeat(futures.size) {
                    val (cid, result) = try {
                        completion.take().get()
                    } catch (e: ExecutionException) {
                        throw e.cause ?: e
                    }
                    results[cid] = result
                }
            } catch (e: Throwable) {
                // Like leaving a ThreadPoolExecutor block in Python: no new work starts, and the calls already
                // running finish before the error goes up.
                stop.set(true)
                for (future in futures) future.cancel(false)
                throw e
            } finally {
                pool.shutdown()
                var interrupted = false
                while (true) {
                    try {
                        if (pool.awaitTermination(1, TimeUnit.MINUTES)) break
                    } catch (e: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        return chunks.map { results.getValue(it.id) }
    }

    private fun consolidate(
        snapshot: ThreadSnapshot,
        items: List<Contribution>,
        exchanges: List<Exchange>,
        tri: TriageResult,
        options: DigestOptions,
    ): ConsolidationOutput {
        val hint = tri.threadTypeHint
        val limit = engine.consolidationGroupLimit
        val groups = if (limit != null && limit != 0) groupsFor(items, limit) else listOf(items)
        if (groups.size <= 1) return consolidateGroup(snapshot, items, exchanges, hint, options, null)
        val partials = mutableListOf<ConsolidationOutput>()
        for ((index, group) in groups.withIndex()) {
            val n = index + 1
            reporter.stage("consolidate", 0.8 * (n - 1) / groups.size, "Grouping similar points: part $n of ${groups.size}")
            val commentIds = group.mapTo(HashSet()) { it.commentId }
            val groupExchanges = exchanges.filter { e -> e.commentIds.any { it in commentIds } }
            partials.add(consolidateGroup(snapshot, group, groupExchanges, hint, options, "$n/${groups.size}"))
        }
        val (positions, facts) = mergeInputs(partials)
        reporter.stage("consolidate", 0.85, "Merging the groups")
        val material = buildJsonObject {
            put("positions", JsonArray(positions.map { it.toJson() }))
            put("facts", JsonArray(facts.map { it.toJson() }))
            put("hint", hint)
            put("focus", options.focus)
            put("partials", JsonArray(partials.map { encode(ConsolidationOutput.serializer(), it) }))
        }
        val merged = cached("merge", material, ConsolidationOutput.serializer()) {
            engine.merge(MergeRequest(snapshot, positions, facts, partials, hint, options.focus))
        }
        return expandMerge(merged ?: throw EngineError("The merge step returned nothing."), positions, facts, partials)
    }

    private fun consolidateGroup(
        snapshot: ThreadSnapshot,
        group: List<Contribution>,
        exchanges: List<Exchange>,
        hint: String,
        options: DigestOptions,
        label: String?,
    ): ConsolidationOutput {
        val material = buildJsonObject {
            put("contributions", JsonArray(group.map { encode(Contribution.serializer(), it) }))
            put("exchanges", JsonArray(exchanges.map { encode(Exchange.serializer(), it) }))
            put("hint", hint)
            put("focus", options.focus)
            put("group", label)
        }
        val req = ConsolidateRequest(snapshot, group, exchanges, hint, options.focus, emptyList(), label)
        val output = cached("consolidate", material, ConsolidationOutput.serializer()) { engine.consolidate(req) }
            ?: throw EngineError("The consolidate step returned nothing.")
        if (engine.deterministic) return output
        val byId = LinkedHashMap<String, Contribution>()
        for (c in group) byId[c.id] = c
        val issues = checkConsolidation(output, byId, snapshot, allowedIds = byId.keys.toSet())
        if (issues.errors.isEmpty() && issues.missingRequired.isEmpty()) return output
        val feedback = issues.errors.take(20).toMutableList()
        if (issues.missingRequired.isNotEmpty()) {
            val missing = issues.missingRequired.toSet()
            val ids = group.filter { it.commentId in missing }.map { it.id }
            feedback.add("Place these contributions in a position, a fact, or the noise list: " + ids.take(60).joinToString(", "))
        }
        reporter.log(
            "Consolidation had ${issues.errors.size + issues.missingRequired.size} problems; retrying once.",
            stage = "consolidate",
        )
        val retryReq = ConsolidateRequest(snapshot, group, exchanges, hint, options.focus, feedback, label)
        val retryMaterial = JsonObject(material + ("feedback" to strings(feedback)))
        val retry = cached("consolidate", retryMaterial, ConsolidationOutput.serializer()) { engine.consolidate(retryReq) }
            ?: throw EngineError("The consolidate step returned nothing.")
        val retryIssues = checkConsolidation(retry, byId, snapshot, allowedIds = byId.keys.toSet())
        val before = issues.errors.size + issues.missingRequired.size
        val after = retryIssues.errors.size + retryIssues.missingRequired.size
        return if (after <= before) retry else output
    }

    // -------------------------------------------------------------- write
    fun write(
        snapshot: ThreadSnapshot,
        analysis: Analysis,
        options: DigestOptions,
        previous: ThreadSnapshot? = null,
        analysisKey: String = "",
    ): DigestDoc {
        val rep = reporter
        rep.stage("write", 0.0, "Writing the digest")
        val newIds = if (previous != null) whatsNewIds(snapshot, previous, analysis) else emptyList()
        val outline = buildOutline(analysis, options, newContributionIds = newIds)
        val doc = docSkeleton(snapshot, analysis, options, engine.name, coverage = coverageDict(snapshot, analysis))
        doc.analysisKey = analysisKey
        doc.newContributionIds = newIds.take(12).toMutableList()
        if (previous != null) doc.previousSnapshotId = previous.id
        val material = buildJsonObject {
            put("analysis", materialHash(analysis))
            put("outline", JsonArray(outline.map { it.toJson() }))
            put("options", options.writingKey())
            put("snapshot", snapshot.id)
            put("authors", authorsMaterial(doc))
        }
        val output = cached("write", material, DigestOutput.serializer()) {
            engine.writeDigest(WriteRequest(snapshot, analysis, outline, options, doc))
        } ?: throw EngineError("The write step returned nothing.")
        assembleDigest(doc, output, outline, analysis, snapshot)
        if (previous != null) {
            val added = (snapshot.comments.keys - previous.comments.keys).size
            for (section in doc.sections) {
                if (section.kind == "whats_new") {
                    section.statsLine = "${humanInt(added)} new comments since ${shortDate(previous.capturedAt)}"
                }
            }
        }
        rep.stage("script", 0.0, "Writing the listening script")
        buildScript(doc, analysis, snapshot, options)
        rep.stage("verify", 0.0, "Checking every sentence against its sources")
        verify(doc, analysis, snapshot, options)
        doc.cost = reporter.costCopy()
        rep.stage("verify", 1.0, doc.verification?.summary ?: "Checked")
        return doc
    }

    fun run(snapshot: ThreadSnapshot, options: DigestOptions, previous: ThreadSnapshot? = null): Pair<DigestDoc, Analysis> {
        val analysis = analyze(snapshot, options)
        val doc = write(snapshot, analysis, options, previous = previous, analysisKey = analysisKey(snapshot, options))
        return doc to analysis
    }

    fun buildScript(doc: DigestDoc, analysis: Analysis, snapshot: ThreadSnapshot, options: DigestOptions) {
        val intro = introSentences(doc)
        val material = buildJsonObject {
            put(
                "digest",
                JsonArray(
                    doc.allSentences(includeScript = false).map { (loc, s) ->
                        JsonArray(listOf(JsonPrimitive(loc), JsonPrimitive(s.id), JsonPrimitive(s.text), strings(s.cites), JsonPrimitive(s.signpost)))
                    }.toList(),
                ),
            )
            put(
                "sections",
                JsonArray(doc.sections.map { JsonArray(listOf(JsonPrimitive(it.id), JsonPrimitive(it.kind), JsonPrimitive(it.title), JsonPrimitive(it.hidden))) }),
            )
            put("options", options.writingKey())
            put("intro", strings(intro))
            put("authors", authorsMaterial(doc))
        }
        val output = cached("script", material, ScriptOutput.serializer()) {
            engine.writeScript(ScriptRequest(doc, analysis, options, intro))
        } ?: throw EngineError("The script step returned nothing.")
        assembleScript(doc, output, options, analysis, snapshot)
    }

    // ------------------------------------------------------------- verify
    fun verify(doc: DigestDoc, analysis: Analysis, snapshot: ThreadSnapshot, options: DigestOptions, judge: Boolean = true) {
        runChecks(doc, analysis, snapshot)
        var judgeNote = if (engine.deterministic) "skipped (offline mode)" else "skipped"
        var revised = 0
        var dropped = 0
        if (judge && engine.supportsJudge) {
            val targets = doc.allSentences().map { it.second }.filter { !it.generated && !it.signpost && !it.edited }.toList()
            val flagged = judge(doc, analysis, snapshot, targets)
            judgeNote = "${targets.size} sentences reviewed, $flagged flagged"
        }
        val toFix = doc.allSentences().map { it.second }.filter { needsRevision(it) }.toList()
        if (toFix.isNotEmpty() && engine.deterministic) {
            // Rules can't rewrite a sentence, so drop the ones that failed a hard check.
            for (s in toFix) {
                if (s.flags.any { it.severity == "error" } && removeSentence(doc, s.id)) dropped += 1
            }
        } else if (toFix.isNotEmpty()) {
            val (r, d, rewritten) = revise(doc, analysis, snapshot, toFix)
            revised = r
            dropped = d
            runChecks(doc, analysis, snapshot)
            if (rewritten.isNotEmpty() && judge && engine.supportsJudge) judge(doc, analysis, snapshot, rewritten)
        }
        finishVerification(doc, analysis, options, judgeNote = judgeNote, revised = revised, dropped = dropped)
    }

    fun finishVerification(
        doc: DigestDoc,
        analysis: Analysis,
        options: DigestOptions,
        judgeNote: String? = null,
        revised: Int? = null,
        dropped: Int? = null,
    ) {
        val previous = doc.verification
        val whole = wholeDigestChecks(doc, analysis)
        sectionConfidence(doc)
        doc.verification = summarize(
            doc,
            judge = judgeNote?.takeIf { it.isNotEmpty() } ?: (previous?.judge ?: "skipped"),
            checked = doc.allSentences().count(),
            revised = revised ?: (previous?.revised ?: 0),
            dropped = dropped ?: (previous?.dropped ?: 0),
            whole = whole,
            reviewGate = options.reviewGate,
        )
    }

    private fun judge(doc: DigestDoc, analysis: Analysis, snapshot: ThreadSnapshot, sentences: List<Sentence>): Int {
        val verdicts = LinkedHashMap<String, Pair<String, String>>()
        val analysisHash = materialHash(analysis)
        for (start in sentences.indices step JUDGE_BATCH) {
            val batch = sentences.subList(start, minOf(start + JUDGE_BATCH, sentences.size)).toList()
            val material = buildJsonObject {
                put("sentences", sentenceMaterial(batch))
                put("snapshot", snapshot.id)
                put("analysis", analysisHash)
                put("authors", strings(doc.authors.keys.sortedWith(PY_STRING_ORDER)))
            }
            val output = cached("judge", material, JudgeOutput.serializer()) {
                engine.judge(JudgeRequest(doc, analysis, snapshot, batch))
            } ?: continue
            val ids = batch.mapTo(HashSet()) { it.id }
            for (verdict in output.verdicts) {
                if (verdict.sentenceId in ids) verdicts[verdict.sentenceId] = verdict.label to verdict.reason
            }
        }
        return applyJudge(doc, verdicts)
    }

    private fun revise(
        doc: DigestDoc,
        analysis: Analysis,
        snapshot: ThreadSnapshot,
        sentences: List<Sentence>,
    ): Triple<Int, Int, List<Sentence>> {
        val material = buildJsonObject {
            put(
                "sentences",
                JsonArray(sentences.map { s -> JsonArray(listOf(JsonPrimitive(s.id), JsonPrimitive(s.text), strings(s.cites), pairs(s.flags))) }),
            )
            put("snapshot", snapshot.id)
            put("analysis", materialHash(analysis))
        }
        val output = cached("revise", material, ReviseOutput.serializer()) {
            engine.revise(ReviseRequest(doc, analysis, snapshot, sentences))
        } ?: return Triple(0, 0, emptyList())
        val known = analysis.contributions.keys
        val wanted = sentences.mapTo(HashSet()) { it.id }
        var revised = 0
        var dropped = 0
        val rewritten = mutableListOf<Sentence>()
        for (item in output.sentences) {
            if (item.sentenceId !in wanted) continue
            val target = findSentence(doc, item.sentenceId) ?: continue
            val text = joinWords(item.text)
            if (item.action == "drop" || text.isEmpty()) {
                if (removeSentence(doc, item.sentenceId)) dropped += 1
                continue
            }
            target.text = text
            val cites = LinkedHashSet(item.cites).filter { it in known }
            target.cites = if (cites.isNotEmpty()) cites.toMutableList() else target.cites
            target.flags = target.flags.filter { it.source == "user" }.toMutableList()
            target.verdict = null
            revised += 1
            rewritten.add(target)
        }
        return Triple(revised, dropped, rewritten)
    }

    // ------------------------------------------------------- editing helpers
    /** Re-runs the code checks after an edit; optionally has the judge look at specific sentences. */
    fun recheck(
        doc: DigestDoc,
        analysis: Analysis,
        snapshot: ThreadSnapshot,
        options: DigestOptions,
        judgeIds: List<String>? = null,
    ) {
        runChecks(doc, analysis, snapshot)
        var note: String? = null
        if (!judgeIds.isNullOrEmpty() && engine.supportsJudge) {
            val ids = judgeIds.toSet()
            val targets = doc.allSentences().map { it.second }.filter { it.id in ids && !it.generated }.toList()
            val flagged = judge(doc, analysis, snapshot, targets)
            note = "re-checked ${targets.size} edited sentences, $flagged flagged"
        }
        finishVerification(doc, analysis, options, judgeNote = note)
    }

    /** Rewrites one section of the outline. Throws [NoSuchElementException] for a section the outline doesn't have. */
    fun regenerateSection(
        doc: DigestDoc,
        analysis: Analysis,
        snapshot: ThreadSnapshot,
        options: DigestOptions,
        sectionId: String,
        instruction: String = "",
    ): DigestDoc {
        val outline = buildOutline(analysis, options, newContributionIds = doc.newContributionIds)
        val plan = outline.firstOrNull { it.id == sectionId } ?: throw NoSuchElementException(sectionId)
        reporter.stage("write", 0.0, "Rewriting “${plan.titleHint}”")
        val (ws, usage) = engine.regenerateSection(SectionRequest(doc, analysis, snapshot, plan, options, pyStrip(instruction)))
        reporter.usage("section", usage, cached = false)
        val section = replaceSection(doc, ws, plan, analysis, snapshot)
            ?: throw EngineError("The rewrite came back empty; the section was left as it was.")
        val newIds = section.intro.map { it.id } + section.points.flatMap { p -> walk(p).map { it.id } }
        recheck(doc, analysis, snapshot, options, judgeIds = newIds)
        doc.cost = addCost(doc.cost, reporter.costCopy())
        return doc
    }

    fun rebuildScript(doc: DigestDoc, analysis: Analysis, snapshot: ThreadSnapshot, options: DigestOptions): DigestDoc {
        reporter.stage("script", 0.0, "Rewriting the listening script")
        buildScript(doc, analysis, snapshot, options)
        reporter.stage("verify", 0.0, "Checking the new script")
        verify(doc, analysis, snapshot, options)
        doc.cost = addCost(doc.cost, reporter.costCopy())
        return doc
    }
}

fun addCost(base: CostInfo, extra: CostInfo): CostInfo {
    val out = base.copy(byStage = LinkedHashMap(base.byStage))
    out.usd = pyRound(out.usd + extra.usd, 6)
    out.inputTokens += extra.inputTokens
    out.outputTokens += extra.outputTokens
    out.calls += extra.calls
    out.cachedCalls += extra.cachedCalls
    for ((stage, usd) in extra.byStage) out.byStage[stage] = pyRound((out.byStage[stage] ?: 0.0) + usd, 6)
    return out
}

// ---------------------------------------------------------------- estimates
/**
 * A rough preflight estimate of tokens, cost and time for a digest. Only engineName "heuristic" (the server's
 * offline engine) changes the result; any other name prices the Claude engine.
 */
fun estimateCost(
    snapshot: ThreadSnapshot,
    options: DigestOptions,
    model: String? = null,
    engineName: String = "anthropic",
): JsonObject {
    val tri = triage(snapshot, options.commentBudget)
    val postTokens = estimateTokens(encodePost(snapshot))
    val system = 2500 // system prompt + instructions per call
    val extractIn = tri.chunks.sumOf { it.tokens + system + (if (it.includesPost) postTokens else 0) }
    val extractOut = 90 * tri.selected.size + 400 * tri.chunks.size
    val contributions = (1.3 * tri.selected.size).toInt()
    var consolidateIn = system + 75 * contributions + postTokens
    var consolidateOut = 30 * contributions + 2500
    val groups = maxOf(1, -Math.floorDiv(-contributions, GROUP_LIMIT))
    if (groups > 1) {
        consolidateIn += Math.floorDiv(150 * contributions, 5)
        consolidateOut += 4000
    }
    val words = options.targetWords
    val writeIn = system + 12_000 + 40 * minOf(contributions, 400)
    val writeOut = (words * 2.4).toInt() + 6000
    val scriptIn = system + (words * 3.2).toInt() + 4000
    val scriptOut = (words * 2.0).toInt() + 3000
    val judgeIn = system + words * 4 + 15_000
    val judgeOut = 3500
    val reviseIn = 12_000
    val reviseOut = 2500
    val inp = extractIn + consolidateIn + writeIn + scriptIn + judgeIn + reviseIn
    val out = extractOut + consolidateOut + writeOut + scriptOut + judgeOut + reviseOut
    val usd = if (engineName == "heuristic") {
        0.0
    } else {
        var extractUsd = Pricing.estimate(model, inputTokens = extractIn, outputTokens = extractOut, cachedFraction = 0.1)
        if (options.economy) extractUsd *= Pricing.BATCH_FACTOR
        val rest = Pricing.estimate(model, inputTokens = inp - extractIn, outputTokens = out - extractOut, cachedFraction = 0.15)
        pyRound(extractUsd + rest, 2)
    }
    val minutes = if (engineName != "heuristic") 1 + tri.chunks.size * 0.6 / 4 + 2.5 else 0.2
    // Economy mode waits for a batch: max(minutes, 15), which is Python's int 15 when the floor wins.
    val minutesValue = if (options.economy && engineName != "heuristic" && minutes < 15) {
        JsonPrimitive(15)
    } else {
        JsonPrimitive(pyRound(minutes, 1))
    }
    return buildJsonObject {
        put("usd", usd)
        put("input_tokens", inp)
        put("output_tokens", out)
        put("chunks", tri.chunks.size)
        put("comments_selected", tri.selected.size)
        put("comments_noise", tri.noise.size)
        put("comments_skipped", tri.skippedBudget.size)
        put("thread_type", tri.threadTypeHint)
        put("minutes", minutesValue)
        put("low_usd", pyRound(usd * 0.6, 2))
        put("high_usd", pyRound(usd * 1.6, 2))
    }
}
