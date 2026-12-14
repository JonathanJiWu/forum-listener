package app.forumlistener.local

import app.forumlistener.data.api.ApiJson
import app.forumlistener.data.api.Checks
import app.forumlistener.data.api.Chapter
import app.forumlistener.data.api.Choice
import app.forumlistener.data.api.Cite
import app.forumlistener.data.api.CaptureResult
import app.forumlistener.data.api.Coverage
import app.forumlistener.data.api.Digest
import app.forumlistener.data.api.DigestOptions
import app.forumlistener.data.api.DigestRef
import app.forumlistener.data.api.DigestThread
import app.forumlistener.data.api.DigestVersion
import app.forumlistener.data.api.Episode
import app.forumlistener.data.api.EpisodeSummary
import app.forumlistener.data.api.Estimate
import app.forumlistener.data.api.FlaggedSentence
import app.forumlistener.data.api.Job
import app.forumlistener.data.api.JobTarget
import app.forumlistener.data.api.LibraryItem
import app.forumlistener.data.api.LogLine
import app.forumlistener.data.api.Paragraph
import app.forumlistener.data.api.PointQuote
import app.forumlistener.data.api.Post
import app.forumlistener.data.api.Script
import app.forumlistener.data.api.ScriptChapter
import app.forumlistener.data.api.ScriptSegment
import app.forumlistener.data.api.Snapshot
import app.forumlistener.data.api.SnapshotRef
import app.forumlistener.data.api.Source
import app.forumlistener.data.api.TimedSentence
import app.forumlistener.data.api.TranscriptChapter
import app.forumlistener.data.api.Voice
import app.forumlistener.digest.foldText
import app.forumlistener.digest.humanInt
import app.forumlistener.digest.pipeline.LENGTH_MINUTES
import app.forumlistener.digest.pipeline.SpeechState
import app.forumlistener.digest.pipeline.renderTally
import app.forumlistener.digest.pipeline.renderText
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.forumlistener.data.api.Flag as ApiFlag
import app.forumlistener.data.api.Point as ApiPoint
import app.forumlistener.data.api.Position as ApiPosition
import app.forumlistener.data.api.Section as ApiSection
import app.forumlistener.data.api.Sentence as ApiSentence
import app.forumlistener.digest.schema.Point as DPoint
import app.forumlistener.digest.schema.Script as DScript
import app.forumlistener.digest.schema.Section as DSection
import app.forumlistener.digest.schema.Sentence as DSentence
import app.forumlistener.digest.schema.SourceRef as DSource

/*
 * The server's presenters (listener/web/presenters.py and common.py), building the app's own API
 * models. The same rules, so a sentence, a citation number or a "who said it" label reads the
 * same as from a server.
 */

internal val KIND_LABELS = mapOf(
    "fact_claim" to "Fact", "opinion" to "View", "experience" to "Experience", "advice" to "Advice",
    "question" to "Question", "correction" to "Correction", "summary" to "Summary", "verdict" to "Verdict", "answer" to "Answer",
)
internal val RELATION_LABELS = mapOf(
    "variant" to "A variation", "dispute" to "Pushback", "support" to "Support", "correction" to "Correction", "answer" to "Answer", "main" to "",
)
private val SEVERITY_ORDER = mapOf("error" to 0, "warning" to 1, "info" to 2)
internal val SPEAKER_LABELS = mapOf("narrator" to "", "host_a" to "Host A", "host_b" to "Host B")

internal fun kindLabel(kind: String?): String =
    KIND_LABELS[kind.orEmpty()] ?: kind.orEmpty().replace("_", " ").lowercase().replaceFirstChar { it.uppercase() }

internal fun relationLabel(relation: String?): String =
    RELATION_LABELS[relation.orEmpty()] ?: relation.orEmpty().lowercase().replaceFirstChar { it.uppercase() }

/** The preflight choices, with the labels both apps show (presenters.OPTION_CHOICES). */
internal val OPTION_CHOICES: Map<String, List<Choice>> = linkedMapOf(
    "length" to listOf("quick" to "Quick", "standard" to "Standard", "deep" to "Deep dive")
        .map { (key, label) -> Choice(key, label, "about ${LENGTH_MINUTES[key]} min") },
    "style" to listOf(Choice("narrator", "One narrator"), Choice("two_hosts", "Two hosts", "a conversation")),
    "names" to listOf(
        Choice("main", "Main participants", "others by role"),
        Choice("roles", "Never", "“a nurse”, “one commenter”"),
        Choice("always", "Always"),
    ),
    "coverage" to listOf(Choice("top", "Top-scoring"), Choice("all", "All captured")),
    "review_gate" to listOf(
        Choice("auto_hold", "Make the audio right away, unless a check fails"),
        Choice("always_review", "Let me review the digest first"),
    ),
)

/** Renders a digest's sentences and numbers its citations (common.DigestView). */
internal class DigestView(val doc: DigestDoc) {
    val numbers: LinkedHashMap<String, Int> = LinkedHashMap()
    private val speech = SpeechState()

    init {
        for ((_, s) in doc.allSentences(includeScript = false)) number(s)
        for ((_, s) in doc.allSentences()) number(s) // script-only citations go last
    }

    private fun number(s: DSentence) {
        for (cid in s.cites) if (cid in doc.sources && cid !in numbers) numbers[cid] = numbers.size + 1
    }

    fun spoken(s: DSentence): String = renderText(s, doc, "speech", speech)
    fun plain(s: DSentence): String = renderText(s, doc, "plain")
    fun cites(s: DSentence): List<Pair<String, Int>> = s.cites.mapNotNull { cid -> numbers[cid]?.let { cid to it } }
    fun worst(s: DSentence): String? = s.flags.map { it.severity }.minByOrNull { SEVERITY_ORDER[it] ?: 9 }

    /** The verbatim quote to show under a point, unless its sentences already quote it. */
    fun pointQuote(point: DPoint): DSource? {
        val src = point.quoteFrom?.let { doc.sources[it] } ?: return null
        val quote = src.quote
        if (quote.isNullOrEmpty()) return null
        val said = foldText(point.sentences.joinToString(" ") { plain(it) })
        val head = foldText(quote).let { it.substring(0, it.offsetByCodePoints(0, minOf(60, it.codePointCount(0, it.length)))) }
        return if (head.isNotEmpty() && head in said) null else src
    }

    fun who(authorKey: String): String {
        if (authorKey == "OP") return "OP"
        val author = doc.authors[authorKey]
        if (author == null || author.username == "" || author.username == "[deleted]") return "a deleted account"
        return "u/${author.username}"
    }

    val sources: List<Pair<Int, DSource>> get() = numbers.entries.sortedBy { it.value }.map { (cid, n) -> n to doc.sources.getValue(cid) }

    val flagged: List<Pair<String, DSentence>>
        get() = doc.allSentences().filter { (_, s) -> s.flags.any { it.severity != "info" } }.toList()
            .sortedBy { (_, s) -> SEVERITY_ORDER[worst(s) ?: "info"] ?: 9 }

    val tally: String get() = doc.verdictTally?.takeIf { it.isNotEmpty() }?.let { renderTally(it) }.orEmpty()

    fun locationLabel(location: String): String {
        if (location == "tldr") return "Summary"
        if (location.startsWith("script:")) {
            val chapter = location.substringAfter(':')
            doc.script?.chapters?.firstOrNull { it.id == chapter }?.let { return "Script · ${it.title}" }
            return "Script"
        }
        return doc.sections.firstOrNull { it.id == location }?.title ?: location
    }
}

internal fun sentencePayload(v: DigestView, s: DSentence, spoken: Boolean = false) = ApiSentence(
    id = s.id,
    text = if (spoken) v.spoken(s) else v.plain(s),
    raw = s.text,
    cites = v.cites(s).map { (cid, n) -> Cite(cid, n) },
    flags = s.flags.map { ApiFlag(it.code, it.severity, it.message, it.source) },
    severity = v.worst(s),
    edited = s.edited,
    generated = s.generated,
    signpost = s.signpost,
    verdict = s.verdict,
)

private fun quotePayload(v: DigestView, point: DPoint): PointQuote? {
    val src = v.pointQuote(point) ?: return null
    return PointQuote(src.id, v.numbers[src.id], src.quote, v.who(src.authorKey), src.url, src.score)
}

internal fun pointPayload(v: DigestView, point: DPoint): ApiPoint {
    val position = point.positionId?.let { v.doc.positions[it] }
    val showRelation = point.relation !in setOf("main", "answer")
    return ApiPoint(
        id = point.id,
        kind = point.kind,
        kindLabel = kindLabel(point.kind),
        relation = point.relation,
        relationLabel = if (showRelation) relationLabel(point.relation) else "",
        position = position?.let { ApiPosition(it.id, it.label, it.countPhrase, it.authors, it.minority) },
        sentences = point.sentences.map { sentencePayload(v, it) },
        quote = quotePayload(v, point),
        subPoints = point.subPoints.map { pointPayload(v, it) },
    )
}

internal fun sectionPayload(v: DigestView, section: DSection) = ApiSection(
    id = section.id,
    kind = section.kind,
    title = section.title,
    intro = section.intro.map { sentencePayload(v, it) },
    points = section.points.map { pointPayload(v, it) },
    statsLine = section.statsLine,
    confidence = section.confidence,
    locked = section.locked,
    hidden = section.hidden,
)

internal fun scriptPayload(v: DigestView, script: DScript?): Script? = script?.let {
    Script(
        style = it.style,
        stale = it.stale,
        wordCount = it.wordCount,
        targetWords = it.targetWords,
        minutes = pyRoundInt(it.wordCount / 150.0).toInt(),
        chapters = it.chapters.map { ch ->
            ScriptChapter(
                id = ch.id, title = ch.title, sectionIds = ch.sectionIds, generated = ch.generated,
                segments = ch.segments.map { seg ->
                    ScriptSegment(seg.id, seg.speaker, SPEAKER_LABELS[seg.speaker].orEmpty(), seg.sentences.map { s -> sentencePayload(v, s, spoken = true) })
                },
            )
        },
    )
}

internal fun sourcePayload(v: DigestView, n: Int, src: DSource) = Source(
    n = n, id = src.id, commentId = src.commentId, who = v.who(src.authorKey), authorKey = src.authorKey, isOp = src.isOp,
    kind = src.kind, kindLabel = kindLabel(src.kind), summary = src.summary, quote = src.quote, excerpt = src.excerpt,
    score = src.score, url = src.url, createdUtc = src.createdUtc, depth = src.depth, expertise = src.expertise, evidence = src.evidence,
)

internal fun checksPayload(v: DigestView): Checks? {
    val ver = v.doc.verification ?: return null
    return Checks(
        summary = ver.summary, judge = ver.judge, sentencesChecked = ver.sentencesChecked, errors = ver.errors,
        warnings = ver.warnings, unsupported = ver.unsupported, revised = ver.revised, dropped = ver.dropped,
        holdAudio = ver.holdAudio,
        wholeDigest = ver.wholeDigest.map { ApiFlag(it.code, it.severity, it.message) },
        flagged = v.flagged.map { (loc, s) ->
            FlaggedSentence(loc, v.locationLabel(loc), loc.startsWith("script:"), s.id, v.worst(s), v.plain(s), s.flags.map { it.message })
        },
    )
}

internal fun threadPayload(doc: DigestDoc) = doc.thread.let { t ->
    DigestThread(t.postId, t.title, t.subreddit, t.url, t.author, t.createdUtc, t.capturedAt, t.numComments, t.flair, t.nsfw, t.locked, t.archived)
}

internal fun optionsOf(json: JsonObject): DigestOptions =
    runCatching { ApiJson.decodeFromJsonElement(DigestOptions.serializer(), json) }.getOrDefault(DigestOptions())

/** Everything the review screen needs, for one version of a digest. */
internal fun digestPayload(store: LocalStore, meta: DigestMeta, doc: DigestDoc): Digest {
    val v = DigestView(doc)
    val row = meta.row
    val latest = store.latestEpisode(row.id)
    val active = store.findActiveJob(digestId = row.id)
    val snapshot = store.getSnapshot(doc.snapshotId)
    val newer = snapshot?.let { s -> store.listSnapshots(s.threadId).firstOrNull { it.capturedAt > s.capturedAt } }
    return Digest(
        id = row.id,
        title = row.title,
        status = row.status,
        version = meta.version,
        currentVersion = row.currentVersion,
        readOnly = meta.version != row.currentVersion,
        createdAt = row.createdAt,
        updatedAt = row.updatedAt,
        snapshotId = doc.snapshotId,
        thread = threadPayload(doc),
        engine = doc.engine,
        aiWritten = doc.engine != "heuristic",
        threadType = doc.threadType,
        question = doc.question,
        coverageNote = doc.coverageNote,
        contentNotes = doc.contentNotes.toList(),
        options = optionsOf(doc.options),
        tldr = doc.tldr.map { sentencePayload(v, it) },
        tally = v.tally.ifEmpty { null },
        sections = doc.sections.map { sectionPayload(v, it) },
        script = scriptPayload(v, doc.script),
        sources = v.sources.map { (n, src) -> sourcePayload(v, n, src) },
        checks = checksPayload(v),
        costUsd = pyRound(doc.cost.usd, 4),
        newContributions = doc.newContributionIds.size,
        episode = latest?.let { episodeSummary(store, it) },
        episodeStale = latest != null && latest.digestVersion != row.currentVersion,
        activeJob = active?.let { jobPayload(store, it) },
        newerSnapshot = newer?.let { SnapshotRef(it.id, it.capturedAt, it.commentCount) },
        webPath = null, // there's no web app on the phone
    )
}

internal fun versionPayload(row: VersionRow, current: Int) =
    DigestVersion(row.version, row.editedBy, row.note, row.createdAt, row.version == current)

// ------------------------------------------------------------------------ episodes
internal fun episodeSummary(store: LocalStore, ep: EpisodeRow): EpisodeSummary {
    val playback = store.getPlayback(ep.id)
    return EpisodeSummary(
        id = ep.id, digestId = ep.digestId, digestVersion = ep.digestVersion, title = ep.title, durationS = ep.durationS,
        sizeBytes = ep.sizeBytes, mime = ep.mime.ifEmpty { "audio/mpeg" }, createdAt = ep.createdAt, inFeed = ep.inFeed,
        audioPath = "/api/v1/episodes/${ep.id}/audio",
        positionS = playback?.positionS ?: 0.0, finished = playback?.finished ?: false,
    )
}

private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.doubleOrNull

/** Chapters with their paragraphs (one per script segment) of timed sentences (common.transcript). */
internal fun transcript(timings: JsonObject): MutableList<TranscriptChapterBuilder> {
    val chapters = (timings["chapters"] as? JsonArray).orEmpty().map { c ->
        val o = c.jsonObject
        TranscriptChapterBuilder(o["id"].str(), o["title"].str().orEmpty(), o["start"].num() ?: 0.0, o["end"].num())
    }.toMutableList()
    val byId = chapters.associateByTo(HashMap()) { it.id }
    for (element in (timings["sentences"] as? JsonArray).orEmpty()) {
        val s = element.jsonObject
        val chapterId = s["chapter_id"].str()
        val chapter = byId[chapterId] ?: TranscriptChapterBuilder(chapterId, "", s["start"].num() ?: 0.0, s["end"].num()).also {
            byId[chapterId] = it
            chapters.add(it)
        }
        val segmentId = s["segment_id"].str()
        if (chapter.paragraphs.isEmpty() || chapter.paragraphs.last().segmentId != segmentId) {
            chapter.paragraphs.add(ParagraphBuilder(segmentId, s["speaker"].str()))
        }
        chapter.paragraphs.last().sentences.add(
            TimedSentence(
                id = s["id"].str(), text = s["text"].str().orEmpty(), start = s["start"].num() ?: 0.0, end = s["end"].num() ?: 0.0,
                chapterId = chapterId, segmentId = segmentId, speaker = s["speaker"].str(),
            ),
        )
    }
    return chapters
}

internal class TranscriptChapterBuilder(val id: String?, val title: String, val start: Double, val end: Double?) {
    val paragraphs = mutableListOf<ParagraphBuilder>()
}

internal class ParagraphBuilder(val segmentId: String?, val speaker: String?) {
    val sentences = mutableListOf<TimedSentence>()
}

/** The episode with its transcript; citations come from the digest version the episode was made from. */
internal fun episodePayload(store: LocalStore, ep: EpisodeRow, currentVersion: Int?, voiceLabel: (String) -> String): Episode {
    val chapters = transcript(store.episodeTimings(ep.id))
    val found = store.getDigest(ep.digestId, ep.digestVersion)
    var sources = emptyList<Source>()
    var cites: Map<String, List<Pair<String, Int>>> = emptyMap()
    var view: DigestView? = null
    if (found != null) {
        val doc = decodeDoc(found.second)
        val v = DigestView(doc)
        view = v
        cites = doc.allSentences().associate { (_, s) -> s.id to v.cites(s) }
    }
    val used = LinkedHashMap<String, Int>()
    val transcript = chapters.map { c ->
        TranscriptChapter(
            id = c.id, title = c.title, start = c.start, end = c.end,
            paragraphs = c.paragraphs.map { p ->
                Paragraph(
                    segmentId = p.segmentId, speaker = p.speaker, speakerLabel = SPEAKER_LABELS[p.speaker.orEmpty()].orEmpty(),
                    sentences = p.sentences.map { s ->
                        val pairs = cites[s.id].orEmpty()
                        pairs.forEach { (cid, n) -> used[cid] = n }
                        s.copy(cites = pairs.map { (cid, n) -> Cite(cid, n) })
                    },
                )
            },
        )
    }
    if (view != null) {
        sources = used.entries.sortedBy { it.value }.mapNotNull { (cid, n) -> view.doc.sources[cid]?.let { sourcePayload(view, n, it) } }
    }
    val summary = episodeSummary(store, ep)
    return Episode(
        id = summary.id, digestId = summary.digestId, digestVersion = summary.digestVersion, title = summary.title,
        durationS = summary.durationS, sizeBytes = summary.sizeBytes, mime = summary.mime, createdAt = summary.createdAt,
        inFeed = summary.inFeed, audioPath = summary.audioPath, positionS = summary.positionS, finished = summary.finished,
        description = ep.description,
        engine = ep.engine,
        voices = ep.voices.map { (speaker, voice) -> Voice(speaker, voice, voiceLabel(voice)) },
        loudnessLufs = ep.loudnessLufs,
        stale = currentVersion != null && ep.digestVersion != currentVersion,
        chapters = chapters.map { Chapter(it.id, it.title, it.start, it.end) },
        transcript = transcript,
        sources = sources,
        vttPath = null, // the transcript is in the episode itself
    )
}

// ------------------------------------------------------------------------- library
internal fun libraryItem(store: LocalStore, row: LibraryRow): LibraryItem {
    val d = row.digest
    return LibraryItem(
        id = d.id, title = d.title, subreddit = row.subreddit, status = d.status, threadId = d.threadId, threadUrl = row.threadUrl,
        snapshotId = d.snapshotId, capturedAt = row.capturedAt, commentCount = row.commentCount, currentVersion = d.currentVersion,
        createdAt = d.createdAt, updatedAt = d.updatedAt, episode = store.latestEpisode(d.id)?.let { episodeSummary(store, it) },
    )
}

// ----------------------------------------------------------------------- snapshots
/** The preflight screen: what was captured, how complete it is, and the options to pick. */
internal fun snapshotPayload(
    store: LocalStore,
    meta: SnapshotRow,
    snapshot: ThreadSnapshot,
    options: DigestOptions,
    estimate: Estimate,
    engine: String,
    maxCostUsd: Double,
): Snapshot {
    val post = snapshot.post
    val cov = snapshot.coverage
    val previous = store.previousSnapshot(meta.id)
    val digests = store.listDigests(threadId = meta.threadId).filter { it.digest.snapshotId == meta.id }
    val notes = mutableListOf<String>()
    if (cov.mode == "visible") notes += "This capture has only the comments that were visible on the page."
    if (cov.unexpandedComments > 0) {
        notes += "About ${humanInt(cov.unexpandedComments)} replies were not loaded (Reddit stopped returning them)."
    }
    if (cov.partial && cov.unexpandedComments == 0) notes += "The capture is incomplete."
    notes += snapshot.warnings.take(5)
    val text = post.text.orEmpty()
    return Snapshot(
        id = meta.id,
        threadId = meta.threadId,
        url = snapshot.url,
        capturedAt = snapshot.capturedAt,
        source = snapshot.source,
        post = Post(
            id = post.id, title = post.title, subreddit = post.subreddit, author = post.author, createdUtc = post.createdUtc,
            score = post.score, numComments = post.numComments, flair = post.flair, isSelf = post.isSelf, domain = post.domain,
            nsfw = post.nsfw, locked = post.locked, archived = post.archived,
            text = text.substring(0, text.offsetByCodePoints(0, minOf(2000, text.codePointCount(0, text.length)))),
        ),
        coverage = Coverage(
            captured = cov.captured, reported = cov.reported, withContent = cov.withContent, deleted = cov.deleted,
            removed = cov.removed, unexpandedComments = cov.unexpandedComments, mode = cov.mode, partial = cov.partial,
            focusCommentId = cov.focusCommentId,
        ),
        notes = notes,
        previous = previous?.let { SnapshotRef(it.id, it.capturedAt, it.commentCount) },
        digests = digests.map { DigestRef(it.digest.id, it.digest.createdAt, it.digest.status) },
        options = options,
        choices = OPTION_CHOICES,
        engine = engine,
        maxCostUsd = maxCostUsd,
        estimate = estimate,
        webPath = null,
    )
}

internal fun captureResultPayload(result: ImportResult) = CaptureResult(
    snapshotId = result.snapshotId, threadId = result.threadId, title = result.title, subreddit = result.subreddit,
    commentCount = result.commentCount, reportedCount = result.reportedCount, duplicate = result.duplicate,
    warnings = result.warnings, webPath = null,
)

// ---------------------------------------------------------------------------- jobs
internal fun jobTitle(store: LocalStore, job: JobRow): String {
    job.digestId?.let { id -> store.getDigestRow(id)?.let { return it.title } }
    job.snapshotId?.let { id -> store.getSnapshot(id)?.let { snap -> store.getThread(snap.threadId)?.let { return it.title } } }
    return ""
}

/** What a finished job produced (common.job_target); each screen turns it into a place to go. */
internal fun jobTarget(job: JobRow): JobTarget? {
    if (job.status != "done") return null
    val digestId = job.digestId ?: job.result["digest_id"].str()
    val episodeId = job.result["episode_id"].str()
    return when {
        digestId == null -> null
        job.kind == "audio" -> JobTarget("episode", digestId, episodeId)
        job.kind == "digest" -> JobTarget("digest", digestId, episodeId)
        job.kind == "section" -> JobTarget("section", digestId, sectionId = job.options["section_id"].str())
        job.kind == "script" -> JobTarget("script", digestId)
        else -> null
    }
}

internal fun jobPayload(store: LocalStore, job: JobRow, withTitle: Boolean = false) = Job(
    id = job.id,
    kind = job.kind,
    status = job.status,
    stage = job.stage,
    progress = job.progress,
    message = job.message,
    error = job.error,
    costUsd = job.costUsd,
    digestId = job.digestId ?: job.result["digest_id"].str(),
    result = job.result,
    finished = job.finished,
    target = jobTarget(job),
    redirect = null,
    title = if (withTitle) jobTitle(store, job) else null,
)

internal fun logPayload(row: LogRow) = LogLine(row.id, row.ts, row.level, row.stage, row.message)

// ---------------------------------------------------------------------------- misc
internal fun JsonObject.intAt(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.doubleAt(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.boolAt(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.strAt(key: String): String? = this[key].str()
internal fun JsonObject.listAt(key: String): List<JsonElement> = (this[key] as? JsonArray)?.jsonArray.orEmpty()
internal fun jsonOf(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to toJson(v) })

internal fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
    is Iterable<*> -> JsonArray(value.map { toJson(it) })
    else -> JsonPrimitive(value.toString())
}

internal fun JsonElement?.contentOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
