package app.forumlistener.digest.llm

import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.pipeline.SpeechState
import app.forumlistener.digest.pipeline.attr
import app.forumlistener.digest.pipeline.encodeComment
import app.forumlistener.digest.pipeline.encodeComments
import app.forumlistener.digest.pipeline.encodeContribution
import app.forumlistener.digest.pipeline.encodePost
import app.forumlistener.digest.pipeline.renderText
import app.forumlistener.digest.pipeline.safeText
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.Participant
import app.forumlistener.digest.schema.Section
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.sha256Hex
import app.forumlistener.digest.spokenDate
import app.forumlistener.digest.thread.ThreadSnapshot
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

// Prompt text for each stage, built from structured requests (listener/llm/prompts.py). Every request becomes a
// system prompt (the common rules + the stage's prompt file) and user content split into a stable prefix (the
// thread, cached) and the variable part. The text must stay byte-identical to the server's: the parity tests
// compare the hash of every prompt the Python pipeline sent.

val STAGE_PROMPT: Map<String, String> = mapOf(
    "extract" to "extract", "consolidate" to "consolidate", "merge" to "merge", "write" to "write",
    "section" to "write", "script" to "script", "judge" to "judge", "revise" to "revise",
)
const val MEMBERS_PER_POSITION = 10

private val systemPrompts = ConcurrentHashMap<String, String>()

fun loadPrompt(name: String): String = PROMPT_FILES[name] ?: throw NoSuchElementException("No prompt file named $name.")

fun systemPrompt(stage: String): String = systemPrompts.getOrPut(stage) {
    pyStrip(loadPrompt("common")) + "\n\n" + pyStrip(loadPrompt(STAGE_PROMPT.getValue(stage)))
}

fun promptVersion(stage: String): String = sha256Hex(systemPrompt(stage)).substring(0, 12)

fun threadBlock(snapshot: ThreadSnapshot): String = "<thread>\n${encodePost(snapshot)}\n</thread>"

private fun feedback(lines: List<String>): String {
    if (lines.isEmpty()) return ""
    val items = lines.take(30).joinToString("\n") { "- $it" }
    return "\n<validation_feedback>\nYour previous answer had these problems. Fix them:\n$items\n</validation_feedback>"
}

/** Python's str() of a JSON value, for the few numbers the prompts print from a dict. */
private fun pyStr(value: JsonElement?): String = when {
    value == null || value is JsonNull -> "None"
    value is JsonPrimitive && value.isString -> value.content
    value is JsonPrimitive && value.booleanOrNull != null -> if (value.booleanOrNull == true) "True" else "False"
    else -> value.toString()
}

// ------------------------------------------------------------------- extract
fun extractContent(req: ExtractRequest): Pair<String, String> {
    val chunk = req.chunk
    val parts = mutableListOf<String>()
    if (chunk.commentIds.isNotEmpty() || chunk.contextIds.isNotEmpty()) {
        parts.add("<chunk id=\"${chunk.id}\">\n${encodeComments(req.snapshot, chunk.commentIds, chunk.contextIds)}\n</chunk>")
    }
    var task: String
    if (chunk.commentIds.isNotEmpty()) {
        task = "Extract contributions from every comment in the chunk above (not from <context>)."
        if (chunk.includesPost) task += " Also extract contributions from the post itself, using comment_id \"post\"."
    } else {
        task = "Extract contributions from the post only, using comment_id \"post\". Include OP's question, the " +
            "key facts OP states about their situation, and any updates."
    }
    task += " The thread looks like a '${req.threadTypeHint}' thread."
    return threadBlock(req.snapshot) to (parts + task).joinToString("\n\n") + feedback(req.feedback)
}

// ---------------------------------------------------------------- consolidate
fun consolidateContent(req: ConsolidateRequest, required: List<String>): Pair<String, String> {
    val group = req.group
    val groupAttr = if (!group.isNullOrEmpty()) " group=\"${attr(group)}\"" else ""
    val lines = mutableListOf("<contributions$groupAttr>")
    req.contributions.mapTo(lines, ::encodeContribution)
    lines.add("</contributions>")
    if (req.exchanges.isNotEmpty()) {
        lines.add("<exchanges>")
        for (ex in req.exchanges) {
            lines.add(
                "<x id=\"${attr(ex.id)}\" comments=\"${attr(ex.commentIds.joinToString(","))}\" " +
                    "participants=\"${attr(ex.participants.joinToString(","))}\" outcome=\"${ex.outcome}\">" +
                    "${safeText(ex.crux)}</x>",
            )
        }
        lines.add("</exchanges>")
    }
    if (required.isNotEmpty()) {
        lines.add(
            "<must_place comment_ids=\"${attr(required.joinToString(","))}\">The contributions from these comments " +
                "(top-voted and OP's) must be placed in a position, a fact or noise.</must_place>",
        )
    }
    lines.add("The thread looks like a '${req.threadTypeHint}' thread; correct this if it's wrong.")
    if (!req.focus.isNullOrEmpty()) {
        lines.add(
            "<listener_focus>${safeText(req.focus)}</listener_focus> Use the focus only to judge relevance; " +
                "never drop disagreement or minority views because of it.",
        )
    }
    if (!group.isNullOrEmpty()) lines.add("This is group $group of a large thread; the groups will be merged later.")
    return threadBlock(req.snapshot) to lines.joinToString("\n") + feedback(req.feedback)
}

fun mergeContent(req: MergeRequest): Pair<String, String> {
    val lines = mutableListOf("<group_positions>")
    for (p in req.positions) {
        lines.add(
            "<gp key=\"${attr(p.key)}\" theme=\"${attr(p.theme)}\" label=\"${attr(p.label)}\" " +
                "novel=\"${if (p.novel) "yes" else "no"}\" counters=\"${attr(p.counters.joinToString(","))}\" " +
                "members=\"${p.contributionIds.size}\">${safeText(p.statement)}</gp>",
        )
    }
    lines.add("</group_positions>\n<group_facts>")
    for (f in req.facts) {
        lines.add("<gf key=\"${attr(f.key)}\" status=\"${f.status}\">${safeText(f.statement)}</gf>")
    }
    lines.add("</group_facts>")
    lines.add("The thread looks like a '${req.threadTypeHint}' thread.")
    if (!req.focus.isNullOrEmpty()) lines.add("<listener_focus>${safeText(req.focus)}</listener_focus>")
    return threadBlock(req.snapshot) to lines.joinToString("\n")
}

// --------------------------------------------------------------------- write
private fun people(analysis: Analysis, doc: DigestDoc): String {
    val lines = mutableListOf("<people>")
    val roles = HashMap<String, Participant>()
    for (p in analysis.participants) roles[p.authorKey] = p
    val keys = analysis.contributions.values.mapTo(HashSet()) { it.authorKey }
    val order = compareBy<String>({ it != "OP" }, { it !in roles }).then(PY_STRING_ORDER)
    var shown = 0
    for (key in keys.sortedWith(order)) {
        val ref = doc.authors[key] ?: continue
        val participant = roles[key]
        if (participant == null && ref.descriptor.isNullOrEmpty() && key != "OP") continue
        val bits = mutableListOf("key=\"${attr(key)}\"")
        if (key == "OP") bits.add("role=\"original poster\"")
        if (participant != null && participant.roles.isNotEmpty()) {
            bits.add("roles=\"${attr(participant.roles.joinToString(","))}\"")
        }
        if (!ref.descriptor.isNullOrEmpty()) bits.add("expertise=\"${attr(ref.descriptor)}\"")
        if (participant != null && participant.changedMind) bits.add("changed_mind=\"yes\"")
        val summary = if (participant != null) safeText(participant.summary) else ""
        lines.add("<person ${bits.joinToString(" ")}>$summary</person>")
        shown += 1
        if (shown >= 40) break
    }
    lines.add("</people>")
    return lines.joinToString("\n")
}

private fun member(analysis: Analysis, cid: String): String {
    val c = analysis.contributions[cid] ?: throw NoSuchElementException(cid)
    val bits = mutableListOf("id=\"${attr(cid)}\"", "author=\"${attr(c.authorKey)}\"", "kind=\"${c.kind}\"")
    if (c.evidenceType != "none") {
        val detail = c.evidenceDetail
        bits.add("evidence=\"${attr(c.evidenceType + (if (!detail.isNullOrEmpty()) ": $detail" else ""))}\"")
    }
    if (c.tone != "sincere") bits.add("tone=\"${c.tone}\"")
    if (!c.expertise.isNullOrEmpty()) bits.add("expertise=\"${attr(c.expertise)}\"")
    if (!c.quote.isNullOrEmpty()) bits.add("verified_quote=\"${attr(c.quote)}\"")
    if (c.depth == 0 && c.commentId != "post") bits.add("top_level=\"yes\"")
    return "<member ${bits.joinToString(" ")}>${safeText(c.summary)}</member>"
}

private fun topMembers(analysis: Analysis, ids: List<String>, limit: Int = MEMBERS_PER_POSITION): List<String> {
    val members = ids.mapNotNull { analysis.contributions[it] }.filter { !it.generated }
    return members.sortedWith(compareBy<Contribution> { -(it.score ?: 0) }.thenBy(PY_STRING_ORDER) { it.id })
        .take(limit).map { it.id }
}

fun writeMaterial(req: WriteRequest, outlineIds: List<String>? = null): String {
    val a = req.analysis
    val doc = req.doc
    val opts = req.options
    val t = doc.thread
    val lines = mutableListOf(
        "<meta subreddit=\"${attr(t.subreddit)}\" posted=\"${attr(spokenDate(t.createdUtc, withYear = true))}\" " +
            "captured=\"${attr(spokenDate(t.capturedAt, withYear = true))}\" thread_type=\"${a.threadType}\" " +
            "comments_covered=\"${doc.coverage["captured"]?.let(::pyStr) ?: "0"}\" " +
            "distinct_authors=\"${a.distinctAuthors}\"/>",
        "<question>${safeText(a.question)}</question>",
        people(a, doc),
    )
    val sections = req.outline.filter { outlineIds == null || it.id in outlineIds }
    val wantedPositions = sections.flatMapTo(HashSet()) { it.positionIds }
    val wantedFacts = sections.flatMapTo(HashSet()) { it.factIds }
    val wantedExchanges = sections.flatMapTo(HashSet()) { it.exchangeIds }
    lines.add("<positions>")
    for (pid in a.positions.keys.filter { it in wantedPositions }) {
        val pos = a.positions.getValue(pid)
        val theme = a.themes.firstOrNull { it.id == pos.themeId }
        lines.add(
            "<position id=\"$pid\" theme=\"${attr(theme?.title ?: "")}\" label=\"${attr(pos.label)}\" " +
                "support=\"${attr(pos.stats.phrase)}\" count=\"${attr(pos.stats.countPhrase)}\" " +
                "minority=\"${if (pos.minority) "yes" else "no"}\" op=\"${pos.stats.opEngagement}\" " +
                "counters=\"${attr(pos.counters.filter { it in wantedPositions }.joinToString(","))}\">",
        )
        lines.add("<statement>${safeText(pos.statement)}</statement>")
        for (cid in topMembers(a, pos.contributionIds)) lines.add(member(a, cid))
        for (variant in pos.variants) {
            lines.add("<variant id=\"${variant.id}\" statement=\"${attr(variant.statement)}\">")
            for (cid in topMembers(a, variant.contributionIds, 4)) lines.add(member(a, cid))
            lines.add("</variant>")
        }
        lines.add("</position>")
    }
    lines.add("</positions>")
    if (wantedFacts.isNotEmpty()) {
        lines.add("<facts>")
        for (fact in a.facts) {
            if (fact.id !in wantedFacts) continue
            lines.add(
                "<fact id=\"${fact.id}\" status=\"${fact.status}\" sources=\"${attr(fact.sources.joinToString(","))}\" " +
                    "high_stakes=\"${if (fact.highStakes) "yes" else "no"}\">",
            )
            lines.add("<statement>${safeText(fact.statement)}</statement>")
            for (cid in fact.contributionIds.take(5)) lines.add(member(a, cid))
            for (cid in fact.disputedBy.take(4)) {
                lines.add(member(a, cid).replaceFirst("<member ", "<disputed_by ").replace("</member>", "</disputed_by>"))
            }
            lines.add("</fact>")
        }
        lines.add("</facts>")
    }
    if (wantedExchanges.isNotEmpty()) {
        lines.add("<exchanges>")
        for (ex in a.exchanges) {
            if (ex.id !in wantedExchanges) continue
            val ids = ex.commentIds.map { "$it.1" }.filter { it in a.contributions }
            lines.add(
                "<exchange id=\"${ex.id}\" participants=\"${attr(ex.participants.joinToString(","))}\" " +
                    "outcome=\"${ex.outcome}\" contributions=\"${attr(ids.joinToString(","))}\">" +
                    "${safeText(ex.crux)}</exchange>",
            )
        }
        lines.add("</exchanges>")
    }
    val other = sections.flatMapTo(HashSet()) { it.contributionIds }.sortedWith(PY_STRING_ORDER)
    if (other.isNotEmpty()) {
        lines.add("<other_contributions>")
        other.filter { it in a.contributions }.mapTo(lines) { member(a, it) }
        lines.add("</other_contributions>")
    }
    val tally = doc.verdictTally
    if (!tally.isNullOrEmpty() && sections.any { it.kind == "verdicts" }) {
        lines.add(
            "<verdict_tally>" + tally.entries.filter { it.value != 0 }.joinToString(", ") { "${it.key} ${it.value}" } +
                " — write it with the {{tally}} placeholder.</verdict_tally>",
        )
    }
    lines.add("<outline>")
    for (s in sections) {
        val bits = mutableListOf("id=\"${s.id}\"", "kind=\"${s.kind}\"", "title=\"${attr(s.titleHint)}\"", "words=\"${s.words}\"")
        if (s.positionIds.isNotEmpty()) bits.add("positions=\"${s.positionIds.joinToString(",")}\"")
        if (s.factIds.isNotEmpty()) bits.add("facts=\"${s.factIds.joinToString(",")}\"")
        if (s.exchangeIds.isNotEmpty()) bits.add("exchanges=\"${s.exchangeIds.joinToString(",")}\"")
        if (s.contributionIds.isNotEmpty()) bits.add("contributions=\"${s.contributionIds.take(20).joinToString(",")}\"")
        lines.add("<section ${bits.joinToString(" ")}>${safeText(s.guidance)}</section>")
    }
    lines.add("</outline>")
    if (!opts.focus.isNullOrEmpty()) {
        lines.add(
            "<listener_focus>${safeText(opts.focus!!)}</listener_focus> Prioritize what's relevant to this " +
                "focus, without dropping disagreement or minority views.",
        )
    }
    lines.add("Length setting: ${opts.length} (about ${opts.targetMinutes} minutes when spoken).")
    return lines.joinToString("\n")
}

fun writeContent(req: WriteRequest): Pair<String, String> =
    threadBlock(req.snapshot) to writeMaterial(req) + "\n\nWrite the digest."

fun sectionContent(req: SectionRequest, current: String): Pair<String, String> {
    val wreq = WriteRequest(req.snapshot, req.analysis, listOf(req.outline), req.options, req.doc)
    val material = writeMaterial(wreq, listOf(req.outline.id))
    val text = "$material\n\n<current_section>\n${safeText(current)}\n</current_section>\n" +
        "<instruction>${safeText(req.instruction)}</instruction>\n" +
        "Rewrite only section ${req.outline.id} following the instruction, with the same rules. " +
        "Return the section in the `sections` list with an empty tldr."
    return threadBlock(req.snapshot) to text
}

// -------------------------------------------------------------------- script
private fun s(sentence: Sentence): String {
    val cites = sentence.cites.joinToString(",")
    val sign = if (sentence.signpost) " signpost=\"yes\"" else ""
    return "<s id=\"${sentence.id}\" cites=\"${attr(cites)}\"$sign>${safeText(sentence.text)}</s>"
}

fun digestXml(doc: DigestDoc): String {
    val lines = mutableListOf("<digest>", "<tldr>")
    doc.tldr.mapTo(lines, ::s)
    lines.add("</tldr>")
    for (section in doc.sections) {
        if (section.hidden) continue
        lines.add("<section id=\"${section.id}\" kind=\"${section.kind}\" title=\"${attr(section.title)}\">")
        section.intro.mapTo(lines, ::s)
        for (point in section.points) {
            val quoteFrom = point.quoteFrom
            val quoteAttr = if (!quoteFrom.isNullOrEmpty()) " quote_from=\"${attr(quoteFrom)}\"" else ""
            lines.add("<point kind=\"${point.kind}\"$quoteAttr>")
            point.sentences.mapTo(lines, ::s)
            for (sub in point.subPoints) {
                lines.add("<sub relation=\"${sub.relation}\" kind=\"${sub.kind}\">")
                sub.sentences.mapTo(lines, ::s)
                lines.add("</sub>")
            }
            lines.add("</point>")
        }
        lines.add("</section>")
    }
    lines.add("</digest>")
    return lines.joinToString("\n")
}

fun scriptContent(req: ScriptRequest): Pair<String, String> {
    val doc = req.doc
    val quotes = mutableListOf<String>()
    for (src in doc.sources.values) {
        val quote = src.quote
        if (!quote.isNullOrEmpty()) quotes.add("<q id=\"${src.id}\" author=\"${src.authorKey}\">${safeText(quote)}</q>")
    }
    val intro = req.intro.joinToString(" ")
    val words = maxOf(150, req.options.targetWords - 90)
    val text = (
        listOf(digestXml(doc), "<verified_quotes>") + quotes.take(80) + listOf(
            "</verified_quotes>",
            "<intro>${safeText(intro)}</intro>",
            "<style>${req.options.style}</style>",
            "<target_words>$words</target_words>",
            "Write the listening script.",
        )
        ).joinToString("\n")
    val head = "<thread subreddit=\"${attr(doc.thread.subreddit)}\">${safeText(doc.thread.title)}</thread>"
    return head to text
}

// --------------------------------------------------------------- judge/revise
private fun sourcesXml(cites: List<String>, analysis: Analysis, snapshot: ThreadSnapshot, seen: MutableSet<String>): List<String> {
    val lines = mutableListOf<String>()
    for (cid in cites) {
        val c = analysis.contributions[cid]
        if (c == null || cid in seen) continue
        seen.add(cid)
        lines.add(
            "<c id=\"${attr(cid)}\" author=\"${attr(c.authorKey)}\" kind=\"${c.kind}\" " +
                "tone=\"${c.tone}\">${safeText(c.summary)}</c>",
        )
        val key = "comment:" + c.commentId
        if (key in seen) continue
        seen.add(key)
        if (c.commentId == "post") {
            lines.add(
                "<post author=\"OP\">${safeText(snapshot.post.title)}\n${safeText(cpSlice(snapshot.post.text, 0, 3000))}" +
                    "</post>",
            )
        } else {
            val comment = snapshot.comments[c.commentId]
            if (comment != null) lines.add(encodeComment(snapshot, comment, maxChars = 2500))
        }
    }
    return lines
}

fun judgeContent(req: JudgeRequest): Pair<String, String> {
    val lines = mutableListOf("<sentences>")
    for (s in req.sentences) {
        lines.add("<item>\n<sentence id=\"${s.id}\">${safeText(s.text)}</sentence>\n<sources>")
        lines += sourcesXml(s.cites, req.analysis, req.snapshot, HashSet())
        lines.add("</sources>\n</item>")
    }
    lines.add("</sentences>\nLabel every sentence.")
    return threadBlock(req.snapshot) to lines.joinToString("\n")
}

fun reviseContent(req: ReviseRequest): Pair<String, String> {
    val lines = mutableListOf("<flagged>")
    for (s in req.sentences) {
        val problems = s.flags.filter { it.severity == "error" || it.severity == "warning" }
            .joinToString("; ") { "${it.code}: ${it.message}" }
        lines.add(
            "<item>\n<sentence id=\"${s.id}\" cites=\"${attr(s.cites.joinToString(","))}\">${safeText(s.text)}" +
                "</sentence>\n<problems>${safeText(problems)}</problems>\n<sources>",
        )
        // The cited sources plus others from the same positions, so the reviser can re-cite.
        val extra = mutableListOf<String>()
        val cited = s.cites.toSet()
        for (pos in req.analysis.positions.values) {
            if (pos.contributionIds.any { it in cited }) extra += topMembers(req.analysis, pos.contributionIds, 6)
        }
        lines += sourcesXml(LinkedHashSet(s.cites + extra).toList(), req.analysis, req.snapshot, HashSet())
        lines.add("</sources>\n</item>")
    }
    lines.add("</flagged>\nRevise or drop every flagged sentence.")
    return threadBlock(req.snapshot) to lines.joinToString("\n")
}

fun renderSectionText(doc: DigestDoc, section: Section): String {
    val state = SpeechState()
    val parts = section.intro.mapTo(mutableListOf()) { renderText(it, doc, "plain", state) }
    for (p in section.points) {
        p.sentences.mapTo(parts) { renderText(it, doc, "plain", state) }
        for (sub in p.subPoints) sub.sentences.mapTo(parts) { "  ↳ " + renderText(it, doc, "plain", state) }
    }
    return parts.joinToString("\n")
}
