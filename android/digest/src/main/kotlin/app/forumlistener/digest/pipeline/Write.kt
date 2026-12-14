package app.forumlistener.digest.pipeline

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.W
import app.forumlistener.digest.iso
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.DigestOutput
import app.forumlistener.digest.schema.Flag
import app.forumlistener.digest.schema.Point
import app.forumlistener.digest.schema.PositionRef
import app.forumlistener.digest.schema.Script
import app.forumlistener.digest.schema.ScriptChapter
import app.forumlistener.digest.schema.ScriptOutput
import app.forumlistener.digest.schema.ScriptSegment
import app.forumlistener.digest.schema.Section
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.schema.SourceRef
import app.forumlistener.digest.schema.ThreadMeta
import app.forumlistener.digest.schema.WSection
import app.forumlistener.digest.schema.WSentence
import app.forumlistener.digest.thread.ThreadSnapshot
import app.forumlistener.digest.truncateWords
import app.forumlistener.digest.wordCount
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// Assemble the digest document and the listening script from the writer's output
// (listener/pipeline/write.py).

const val SOURCE_MEMBERS_PER_POSITION = 12

class IdGen(private val prefix: String, start: Int = 1) {
    var n: Int = start - 1
        private set

    operator fun invoke(): String {
        n++
        return "$prefix$n"
    }
}

/** options.model_dump(mode="json"). */
fun optionsJson(options: DigestOptions): JsonObject =
    DigestJson.encodeToJsonElement(DigestOptions.serializer(), options).jsonObject

fun docSkeleton(
    snapshot: ThreadSnapshot,
    analysis: Analysis,
    options: DigestOptions,
    engine: String,
    coverage: JsonObject,
): DigestDoc {
    val post = snapshot.post
    val doc = DigestDoc(
        snapshotId = snapshot.id,
        thread = ThreadMeta(
            postId = post.id, title = post.title, subreddit = post.subreddit, url = snapshot.url, author = post.author,
            createdUtc = post.createdUtc, capturedAt = snapshot.capturedAt, numComments = post.numComments,
            flair = post.flair, isSelf = post.isSelf, linkDomain = post.domain, nsfw = post.nsfw, locked = post.locked,
            archived = post.archived,
        ),
        options = optionsJson(options),
        engine = engine,
        threadType = analysis.threadType,
        question = analysis.question,
        coverage = coverage,
        verdictTally = analysis.verdictTally?.let { LinkedHashMap(it) },
        contentNotes = analysis.contentNotes.toMutableList(),
        createdAt = iso(),
    )
    for ((pid, pos) in analysis.positions) {
        if (pos.selected) {
            doc.positions[pid] = PositionRef(
                id = pid, label = pos.label, statement = pos.statement, phrase = pos.stats.phrase,
                countPhrase = pos.stats.countPhrase, authors = pos.stats.authors, minority = pos.minority,
                themeId = pos.themeId,
            )
        }
    }
    doc.authors = buildAuthorRefs(doc, snapshot, analysis)
    doc.coverageNote = coverageNote(doc)
    return doc
}

fun addSources(doc: DigestDoc, snapshot: ThreadSnapshot, analysis: Analysis, ids: List<String>) {
    for (cid in ids) {
        if (cid in doc.sources) continue
        val c = analysis.contributions[cid] ?: continue
        val text: String
        val url: String
        val score: Int?
        val created: Double?
        if (c.commentId == "post") {
            text = snapshot.post.text
            url = snapshot.url
            score = snapshot.post.score
            created = snapshot.post.createdUtc
        } else {
            val comment = snapshot.comments[c.commentId] ?: continue
            text = comment.text
            url = snapshot.commentUrl(c.commentId)
            score = comment.score
            created = comment.createdUtc
        }
        var evidence: String? = if (c.evidenceType != "none") c.evidenceType else null
        if (!evidence.isNullOrEmpty() && !c.evidenceDetail.isNullOrEmpty()) evidence = "$evidence: ${c.evidenceDetail}"
        doc.sources[cid] = SourceRef(
            id = cid, commentId = c.commentId, authorKey = c.authorKey, kind = c.kind, summary = c.summary,
            quote = c.quote, excerpt = truncateWords(text, 160), score = score, url = url, createdUtc = created,
            isOp = c.isOp, depth = c.depth, expertise = c.expertise, evidence = evidence,
        )
    }
}

fun positionSources(analysis: Analysis): List<String> {
    val ids = ArrayList<String>()
    for (pos in analysis.positions.values) {
        if (!pos.selected) continue
        val members = pos.contributionIds.mapNotNull { analysis.contributions[it] }
            .sortedWith(compareBy({ it.generated }, { -(it.score ?: 0) }))
        ids += members.take(SOURCE_MEMBERS_PER_POSITION).map { it.id }
        for (variant in pos.variants) ids += variant.contributionIds.take(4)
    }
    for (fact in analysis.facts) ids += fact.contributionIds.take(6) + fact.disputedBy.take(4)
    return ids
}

private fun sentenceOf(ws: WSentence, ids: IdGen, known: Set<String>): Sentence? {
    val text = joinWords(ws.text)
    if (text.isEmpty()) return null
    var cites = LinkedHashSet(ws.cites.filter { pyStrip(it).isNotEmpty() }.map(::pyStrip)).toList()
    val flags = ArrayList<Flag>()
    val unknown = cites.filter { it !in known }
    if (unknown.isNotEmpty()) {
        flags.add(Flag(code = "bad_citation", severity = "error", message = "Cites unknown source(s): ${unknown.take(5).joinToString(", ")}"))
        cites = cites.filter { it in known }
    }
    return Sentence(id = ids(), text = text, cites = cites.toMutableList(), signpost = ws.signpost, flags = flags)
}

private fun sentencesOf(items: List<WSentence>, ids: IdGen, known: Set<String>): MutableList<Sentence> =
    items.mapNotNull { sentenceOf(it, ids, known) }.toMutableList()

fun statsLine(
    sectionKind: String,
    positionIds: List<String>,
    analysis: Analysis,
    doc: DigestDoc,
    factIds: List<String>? = null,
): String? {
    val tally = doc.verdictTally
    if (sectionKind == "verdicts" && !tally.isNullOrEmpty()) {
        return tally.entries.sortedBy { -it.value }.filter { it.value != 0 }.joinToString(" · ") { "${it.key} ${it.value}" }
    }
    if (sectionKind == "facts" && !factIds.isNullOrEmpty()) {
        val facts = analysis.facts.filter { it.id in factIds }
        val disputed = facts.count { it.status != "uncontested" }
        return "${facts.size} claims" + if (disputed != 0) " · $disputed disputed or corrected" else ""
    }
    val positions = positionIds.mapNotNull { analysis.positions[it] }
    if (positions.isEmpty()) return null
    if (positions.size == 1) {
        val st = positions[0].stats
        var line = st.countPhrase
        if (st.phrase == "most of the top-voted replies") line += " · most top-voted replies"
        return line
    }
    val authors = positions.flatMap { it.contributionIds }.mapNotNull { analysis.contributions[it]?.authorKey }.toSet().size
    return "${positions.size} positions · $authors commenters"
}

/** Turn one written section into a stored Section (null if it has no content). */
fun buildSection(
    ws: WSection,
    plan: OutlineSection,
    analysis: Analysis,
    doc: DigestDoc,
    sid: IdGen,
    pointPrefix: String? = null,
): Section? {
    val known = analysis.contributions.keys
    val pidGen = IdGen(pointPrefix?.ifEmpty { null } ?: "${plan.id}p")
    val points = ArrayList<Point>()
    for (wp in ws.points) {
        val sentences = sentencesOf(wp.sentences, sid, known)
        if (sentences.isEmpty()) continue
        val subs = ArrayList<Point>()
        for (wsub in wp.subPoints) {
            val subSentences = sentencesOf(wsub.sentences, sid, known)
            if (subSentences.isNotEmpty()) {
                subs.add(
                    Point(
                        id = pidGen(), kind = wsub.kind, relation = wsub.relation, sentences = subSentences,
                        quoteFrom = quoteRef(wsub.quoteFrom, analysis),
                    ),
                )
            }
        }
        val positionId = wp.positionId?.takeIf { it in analysis.positions }
        points.add(
            Point(
                id = pidGen(), kind = wp.kind, positionId = positionId, sentences = sentences,
                quoteFrom = quoteRef(wp.quoteFrom, analysis), subPoints = subs,
            ),
        )
    }
    val intro = sentencesOf(ws.intro, sid, known)
    if (points.isEmpty() && intro.isEmpty()) return null
    return Section(
        id = plan.id, kind = plan.kind, title = joinWords(ws.title).ifEmpty { plan.titleHint },
        intro = intro, points = points, positionIds = plan.positionIds.toMutableList(),
        statsLine = statsLine(plan.kind, plan.positionIds, analysis, doc, plan.factIds),
    )
}

fun assembleDigest(
    doc: DigestDoc,
    output: DigestOutput,
    outline: List<OutlineSection>,
    analysis: Analysis,
    snapshot: ThreadSnapshot,
) {
    val known = analysis.contributions.keys
    val sid = IdGen("d")
    doc.tldr = sentencesOf(output.tldr, sid, known)
    val byOutline = HashMap<String, OutlineSection>()
    for (sec in outline) byOutline[sec.id] = sec
    val used = HashSet<String>()
    val sections = ArrayList<Section>()
    for (ws in output.sections) {
        val plan = byOutline[ws.outlineId] ?: continue
        if (plan.id in used) continue
        used.add(plan.id)
        val section = buildSection(ws, plan, analysis, doc, sid)
        if (section != null) sections.add(section)
    }
    val order = HashMap<String, Int>()
    for ((n, sec) in outline.withIndex()) order[sec.id] = n
    sections.sortBy { order[it.id] ?: 999 }
    doc.sections = sections
    refreshSources(doc, snapshot, analysis)
}

fun refreshSources(doc: DigestDoc, snapshot: ThreadSnapshot, analysis: Analysis) {
    val cited = doc.allSentences().flatMap { it.second.cites }.toList()
    val quotes = doc.sections.flatMap { walkPoints(it.points) }.mapNotNull { it.quoteFrom?.ifEmpty { null } }
    addSources(doc, snapshot, analysis, cited + quotes + positionSources(analysis))
}

/**
 * The next free number for sentence ids with this prefix ("d" for digest, "v" for script). Python tests
 * the rest of the id with str.isdigit(), which also accepts digits like "²" that int() then rejects; here
 * only decimal digits count (ids are generated by code, so this never differs in practice).
 */
fun nextIdNumber(doc: DigestDoc, prefix: String): Int {
    var highest = 0
    for ((_, s) in doc.allSentences()) {
        if (s.id.startsWith(prefix)) {
            val rest = s.id.substring(prefix.length)
            if (pyIsDigits(rest)) highest = maxOf(highest, pyDigitsToInt(rest))
        }
    }
    return highest + 1
}

/** Swap in a regenerated section, keeping its place, title edits aside. Marks the script stale. */
fun replaceSection(
    doc: DigestDoc,
    ws: WSection,
    plan: OutlineSection,
    analysis: Analysis,
    snapshot: ThreadSnapshot,
): Section? {
    val sid = IdGen("d", start = nextIdNumber(doc, "d"))
    val oldIndex = doc.sections.indexOfFirst { it.id == plan.id }
    val stamp = sid.n + 1
    val section = buildSection(ws, plan, analysis, doc, sid, pointPrefix = "${plan.id}r${stamp}p") ?: return null
    if (oldIndex >= 0) {
        section.hidden = doc.sections[oldIndex].hidden
        doc.sections[oldIndex] = section
    } else {
        doc.sections.add(section)
    }
    doc.script?.stale = true
    refreshSources(doc, snapshot, analysis)
    return section
}

/** The points in pre-order: each point, then its sub-points. */
fun walkPoints(points: List<Point>): List<Point> {
    val out = ArrayList<Point>()
    fun visit(items: List<Point>) {
        for (p in items) {
            out.add(p)
            visit(p.subPoints)
        }
    }
    visit(points)
    return out
}

private fun quoteRef(cid: String?, analysis: Analysis): String? {
    if (cid.isNullOrEmpty()) return null
    val c = analysis.contributions[cid] ?: return null
    return if (!c.quote.isNullOrEmpty()) cid else null
}

fun generatedSentence(text: String, ids: IdGen): Sentence = Sentence(id = ids(), text = text, signpost = true, generated = true)

fun assembleScript(
    doc: DigestDoc,
    output: ScriptOutput,
    options: DigestOptions,
    analysis: Analysis,
    snapshot: ThreadSnapshot,
): Script {
    val known = analysis.contributions.keys
    val sid = IdGen("v")
    val defaultSpeaker = if (options.style == "narrator") "narrator" else "host_a"
    val chapters = mutableListOf(
        ScriptChapter(
            id = "ch0", title = "Introduction", generated = true,
            segments = mutableListOf(
                ScriptSegment(
                    id = "ch0g1", speaker = defaultSpeaker,
                    sentences = introSentences(doc).map { generatedSentence(it, sid) }.toMutableList(),
                ),
            ),
        ),
    )
    val sectionIds = doc.sections.mapTo(HashSet()) { it.id }
    for ((n0, sch) in output.chapters.withIndex()) {
        val n = n0 + 1
        val segments = ArrayList<ScriptSegment>()
        for ((m0, seg) in sch.segments.withIndex()) {
            val sentences = sentencesOf(seg.sentences, sid, known)
            if (sentences.isEmpty()) continue
            val speaker = if (options.style == "two_hosts" && (seg.speaker == "host_a" || seg.speaker == "host_b")) {
                seg.speaker
            } else {
                defaultSpeaker
            }
            segments.add(ScriptSegment(id = "ch${n}g${m0 + 1}", speaker = speaker, sentences = sentences))
        }
        if (segments.isNotEmpty()) {
            chapters.add(
                ScriptChapter(
                    id = "ch$n", title = joinWords(sch.title).ifEmpty { "Part $n" },
                    sectionIds = sch.sectionIds.filter { it in sectionIds }.toMutableList(), segments = segments,
                ),
            )
        }
    }
    val last = output.chapters.size + 1
    chapters.add(
        ScriptChapter(
            id = "ch$last", title = "Wrap-up", generated = true,
            segments = mutableListOf(
                ScriptSegment(
                    id = "ch${last}g1", speaker = defaultSpeaker,
                    sentences = outroSentences(doc).map { generatedSentence(it, sid) }.toMutableList(),
                ),
            ),
        ),
    )
    val script = Script(style = options.style, chapters = chapters, targetWords = options.targetWords)
    doc.script = script
    script.wordCount = scriptWordCount(doc)
    val cited = doc.allSentences().flatMap { it.second.cites }.toList()
    addSources(doc, snapshot, analysis, cited)
    return script
}

fun scriptWordCount(doc: DigestDoc): Int {
    val script = doc.script ?: return 0
    val state = SpeechState()
    var total = 0
    for (ch in script.chapters) {
        for (seg in ch.segments) {
            for (s in seg.sentences) total += wordCount(renderText(s, doc, "speech", state))
        }
    }
    return total
}

fun placeholderKeys(text: String): List<Pair<String, String?>> =
    PLACEHOLDER_RE.findAll(text).map { it.groupValues[1] to it.groups[2]?.value }.toList()

private val RAW_NAME_RE = Regex("(?<![$W/])/?u/[A-Za-z0-9_-]{3,}")

fun hasRawUsername(text: String): Boolean = RAW_NAME_RE.containsMatchIn(PLACEHOLDER_RE.replace(text, ""))
