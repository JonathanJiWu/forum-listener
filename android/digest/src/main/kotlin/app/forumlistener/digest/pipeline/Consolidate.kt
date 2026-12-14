package app.forumlistener.digest.pipeline

import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.CFact
import app.forumlistener.digest.schema.CPosition
import app.forumlistener.digest.schema.CTheme
import app.forumlistener.digest.schema.CVariant
import app.forumlistener.digest.schema.ConsolidationOutput
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.Exchange
import app.forumlistener.digest.schema.Fact
import app.forumlistener.digest.schema.Participant
import app.forumlistener.digest.schema.Position
import app.forumlistener.digest.schema.Theme
import app.forumlistener.digest.schema.Variant
import app.forumlistener.digest.thread.Link
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

// Consolidate contributions into themes, positions and facts (reduce step) and validate in code
// (listener/pipeline/consolidate.py).

/** Contributions per consolidation call before merging in stages. */
const val GROUP_LIMIT = 450
val HIGH_STAKES_WORDS = listOf(
    "dose", "medication", "mg", "doctor", "symptom", "diagnos", "lawyer", "legal", "sue", "court",
    "tax", "invest", "loan", "mortgage", "insurance", "pregnan", "suicid", "overdose", "drug",
)

class ConsolidationIssues(
    val errors: MutableList<String> = mutableListOf(),
    var duplicates: Int = 0,
    var missingRequired: List<String> = emptyList(),
)

/** A group-level position flattened for the merge step (Python's dict; [toJson] has the same keys in order). */
data class MergeVariant(val statement: String, val contributionIds: List<String>)

data class MergePosition(
    val key: String,
    val theme: String,
    val label: String,
    val statement: String,
    val contributionIds: List<String>,
    val variants: List<MergeVariant>,
    val counters: List<String>,
    val novel: Boolean,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("key", JsonPrimitive(key))
        put("theme", JsonPrimitive(theme))
        put("label", JsonPrimitive(label))
        put("statement", JsonPrimitive(statement))
        put("contribution_ids", strings(contributionIds))
        put("variants", JsonArray(variants.map {
            buildJsonObject {
                put("statement", JsonPrimitive(it.statement))
                put("contribution_ids", strings(it.contributionIds))
            }
        }))
        put("counters", strings(counters))
        put("novel", JsonPrimitive(novel))
    }
}

data class MergeFact(
    val key: String,
    val statement: String,
    val status: String,
    val contributionIds: List<String>,
    val disputedBy: List<String>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("key", JsonPrimitive(key))
        put("statement", JsonPrimitive(statement))
        put("status", JsonPrimitive(status))
        put("contribution_ids", strings(contributionIds))
        put("disputed_by", strings(disputedBy))
    }
}

internal fun strings(items: Iterable<String>): JsonArray = JsonArray(items.map(::JsonPrimitive))

/** Split contributions into consolidation groups, keeping each chunk's contributions together. */
fun groupsFor(contributions: List<Contribution>, limit: Int = GROUP_LIMIT): List<List<Contribution>> {
    val groups = ArrayList<List<Contribution>>()
    var current = ArrayList<Contribution>()
    var lastChunk: String? = null
    for (c in contributions) {
        if (current.isNotEmpty() && current.size >= limit && c.chunk != lastChunk) {
            groups.add(current)
            current = ArrayList()
        }
        current.add(c)
        lastChunk = c.chunk
    }
    if (current.isNotEmpty()) groups.add(current)
    return groups
}

/** Top-k top-level comments by score plus all of OP's comments must be placed or marked noise. */
fun requiredCommentIds(snapshot: ThreadSnapshot, contributions: Map<String, Contribution>, k: Int = 10): Set<String> {
    val withContrib = contributions.values.filter { !it.generated }.mapTo(HashSet()) { it.commentId }
    val top = snapshot.comments.values.filter { it.depth == 0 && it.id in withContrib }.sortedBy { -(it.score ?: 0) }.take(k)
    val required = top.mapTo(LinkedHashSet()) { it.id }
    contributions.values.filter { it.isOp && !it.generated }.mapTo(required) { it.commentId }
    return required
}

fun checkConsolidation(
    output: ConsolidationOutput,
    contributions: Map<String, Contribution>,
    snapshot: ThreadSnapshot,
    allowedIds: Set<String>? = null,
): ConsolidationIssues {
    val issues = ConsolidationIssues()
    val allowed = allowedIds ?: contributions.keys
    val placed = HashSet<String>()
    for (theme in output.themes) {
        for (pos in theme.positions) {
            for (cid in pos.contributionIds + pos.variants.flatMap { it.contributionIds }) {
                if (cid !in allowed) {
                    issues.errors.add("Position ${pos.key} cites unknown contribution ${pyRepr(cid)}.")
                } else if (cid in placed) {
                    issues.duplicates++
                }
                placed.add(cid)
            }
        }
    }
    val noise = output.noiseContributionIds.toSet()
    val placedComments = (placed + noise).mapNotNull { contributions[it]?.commentId }.toHashSet()
    for (fact in output.facts) fact.contributionIds.mapNotNullTo(placedComments) { contributions[it]?.commentId }
    val required = requiredCommentIds(snapshot, contributions.filterKeys { it in allowed })
    issues.missingRequired = (required - placedComments).sortedWith(PY_STRING_ORDER)
    return issues
}

/** Turn a validated consolidation output into an Analysis with stable ids. */
fun buildAnalysis(
    snapshot: ThreadSnapshot,
    engineName: String,
    output: ConsolidationOutput,
    contributions: Map<String, Contribution>,
    exchanges: List<Exchange>,
    agreements: List<Contribution>,
): Analysis {
    val analysis = Analysis(
        snapshotId = snapshot.id, engine = engineName, threadType = output.threadType,
        question = joinWords(output.question), contributions = LinkedHashMap(contributions),
        contentNotes = output.contentNotes.filter { pyStrip(it).isNotEmpty() }.take(5).toMutableList(),
    )
    val placed = HashSet<String>()
    val keyToPid = HashMap<String, String>()
    val pendingCounters = ArrayList<Pair<String, List<String>>>()
    var nPos = 0
    for ((tIndex0, ctheme) in output.themes.withIndex()) {
        val tIndex = tIndex0 + 1
        val theme = Theme(
            id = "T$tIndex", title = joinWords(ctheme.title).ifEmpty { "Theme $tIndex" },
            question = ctheme.question, positionIds = mutableListOf(),
        )
        for (cpos in ctheme.positions) {
            val members = claim(cpos.contributionIds, contributions, placed)
            val variants = ArrayList<Variant>()
            for (cvar in cpos.variants) {
                val vMembers = claim(cvar.contributionIds, contributions, placed)
                if (vMembers.isNotEmpty()) {
                    variants.add(Variant(id = "", statement = joinWords(cvar.statement), contributionIds = vMembers))
                }
            }
            if (members.isEmpty() && variants.isEmpty()) continue
            nPos++
            val pid = "P$nPos"
            for ((vIndex, variant) in variants.withIndex()) variant.id = "$pid.v${vIndex + 1}"
            keyToPid[cpos.key] = pid
            analysis.positions[pid] = Position(
                id = pid, themeId = theme.id, label = joinWords(cpos.label).ifEmpty { "Position $nPos" },
                statement = joinWords(cpos.statement), contributionIds = members, variants = variants,
                novel = cpos.novel,
            )
            pendingCounters.add(pid to cpos.counters)
            theme.positionIds.add(pid)
        }
        if (theme.positionIds.isNotEmpty()) analysis.themes.add(theme)
    }
    for ((pid, keys) in pendingCounters) {
        analysis.positions.getValue(pid).counters =
            keys.filter { it in keyToPid && keyToPid[it] != pid }.map { keyToPid.getValue(it) }.toMutableList()
    }
    // Counters are symmetric.
    for ((pid, pos) in analysis.positions) {
        var i = 0
        while (i < pos.counters.size) {
            val other = analysis.positions.getValue(pos.counters[i])
            if (pid !in other.counters) other.counters.add(pid)
            i++
        }
    }

    // "This."-style agreement replies join the position of the comment they agree with.
    val byComment = HashMap<String, String>()
    for ((pid, pos) in analysis.positions) {
        for (cid in pos.contributionIds + pos.variants.flatMap { it.contributionIds }) {
            byComment.putIfAbsent(contributions.getValue(cid).commentId, pid)
        }
    }
    for (agreement in agreements) {
        analysis.contributions[agreement.id] = agreement
        val pid = byComment[agreement.target]
        if (!pid.isNullOrEmpty()) {
            analysis.positions.getValue(pid).contributionIds.add(agreement.id)
            placed.add(agreement.id)
        }
    }

    for (cfact in output.facts) {
        val ids = LinkedHashSet(cfact.contributionIds).filter { it in contributions }
        if (ids.isEmpty()) continue
        val disputed = LinkedHashSet(cfact.disputedBy).filter { it in contributions && it !in ids }
        var status = cfact.status
        if (disputed.isNotEmpty() && status == "uncontested") status = "disputed"
        val domains = ids.flatMap { links(snapshot, contributions.getValue(it).commentId) }
            .map { it.domain }.toSet().sortedWith(PY_STRING_ORDER)
        val text = pyLower(cfact.statement + " " + ids.joinToString(" ") { contributions.getValue(it).summary })
        analysis.facts.add(
            Fact(
                id = "F${analysis.facts.size + 1}", statement = joinWords(cfact.statement),
                contributionIds = ids.toMutableList(), status = status, disputedBy = disputed.toMutableList(),
                sources = domains.toMutableList(), highStakes = HIGH_STAKES_WORDS.any { it in text },
            ),
        )
    }

    val knownAuthors = contributions.values.mapTo(HashSet()) { it.authorKey }
    for (cp in output.participants) {
        if (cp.authorKey !in knownAuthors) continue
        var ids = cp.contributionIds.filter { contributions[it]?.authorKey == cp.authorKey }
        if (ids.isEmpty()) ids = contributions.values.filter { it.authorKey == cp.authorKey }.map { it.id }.take(20)
        analysis.participants.add(
            Participant(
                authorKey = cp.authorKey, summary = joinWords(cp.summary), contributionIds = ids.toMutableList(),
                changedMind = cp.changedMind,
            ),
        )
    }
    val wanted = output.exchangeIds.toSet()
    analysis.exchanges = exchanges.filter { it.id in wanted }.ifEmpty {
        exchanges.filter { it.outcome == "conceded" || it.outcome == "resolved" }.take(5)
    }.toMutableList()
    analysis.noiseIds = output.noiseContributionIds.filter { it in contributions && it !in placed }.toMutableList()
    val noiseIds = analysis.noiseIds.toHashSet()
    val inFacts = analysis.facts.flatMap { it.contributionIds + it.disputedBy }.toHashSet()
    analysis.unassignedIds = contributions.keys.filter {
        it !in placed && it !in noiseIds && it !in inFacts && contributions.getValue(it).commentId != "post"
    }.toMutableList()
    analysis.opUpdateIds = contributions.values.filter { it.isUpdate }.map { it.id }.toMutableList()
    return analysis
}

private fun claim(ids: List<String>, contributions: Map<String, Contribution>, placed: MutableSet<String>): MutableList<String> {
    val out = ArrayList<String>()
    for (cid in LinkedHashSet(ids)) {
        if (cid in contributions && cid !in placed) {
            placed.add(cid)
            out.add(cid)
        }
    }
    return out
}

private fun links(snapshot: ThreadSnapshot, commentId: String): List<Link> {
    if (commentId == "post") return snapshot.post.links
    return snapshot.comments[commentId]?.links ?: emptyList()
}

/** Make sure OP, the most active and the most upvoted people are profiled. */
fun assignRoles(analysis: Analysis, snapshot: ThreadSnapshot) {
    val byAuthor = LinkedHashMap<String, MutableList<Contribution>>()
    for (c in analysis.contributions.values) {
        if (!c.generated) byAuthor.getOrPut(c.authorKey) { ArrayList() }.add(c)
    }
    val existing = HashMap<String, Participant>()
    for (p in analysis.participants) existing[p.authorKey] = p

    fun ensure(key: String, role: String) {
        val contribs = byAuthor[key] ?: return
        var participant = existing[key]
        if (participant == null) {
            val summary = contribs.take(3).joinToString(" ") { it.summary }
            participant = Participant(authorKey = key, summary = summary, contributionIds = contribs.map { it.id }.toMutableList())
            analysis.participants.add(participant)
            existing[key] = participant
        }
        if (role !in participant.roles) participant.roles.add(role)
    }

    ensure("OP", "op")
    fun distinctComments(key: String): Int = byAuthor.getValue(key).mapTo(HashSet()) { it.commentId }.size
    val active = byAuthor.keys.sortedWith(compareBy<String> { -distinctComments(it) }.then(PY_STRING_ORDER))
    for (key in active.take(2)) {
        if (distinctComments(key) >= 3) ensure(key, "most_active")
    }
    val upvoted = byAuthor.keys.sortedBy { key ->
        -byAuthor.getValue(key).filter { it.commentId != "post" }.sumOf { maxOf(0, it.score ?: 0) }
    }
    if (upvoted.isNotEmpty()) ensure(upvoted[0], "most_upvoted")
}

/** Flatten group-level positions and facts into keyed items for the merge step. */
fun mergeInputs(partials: List<ConsolidationOutput>): Pair<List<MergePosition>, List<MergeFact>> {
    val positions = ArrayList<MergePosition>()
    val facts = ArrayList<MergeFact>()
    for ((g0, part) in partials.withIndex()) {
        val g = g0 + 1
        for (theme in part.themes) {
            for (pos in theme.positions) {
                positions.add(
                    MergePosition(
                        key = "g$g${pos.key}", theme = theme.title, label = pos.label, statement = pos.statement,
                        contributionIds = pos.contributionIds.toList(),
                        variants = pos.variants.map { MergeVariant(it.statement, it.contributionIds.toList()) },
                        counters = pos.counters.map { "g$g$it" }, novel = pos.novel,
                    ),
                )
            }
        }
        for ((n0, fact) in part.facts.withIndex()) {
            facts.add(
                MergeFact(
                    key = "g${g}f${n0 + 1}", statement = fact.statement, status = fact.status,
                    contributionIds = fact.contributionIds.toList(), disputedBy = fact.disputedBy.toList(),
                ),
            )
        }
    }
    return positions to facts
}

/** Replace group-level keys in a merge output with the underlying contribution ids. */
fun expandMerge(
    output: ConsolidationOutput,
    positions: List<MergePosition>,
    facts: List<MergeFact>,
    partials: List<ConsolidationOutput>,
): ConsolidationOutput {
    val posByKey = HashMap<String, MergePosition>()
    for (p in positions) posByKey[p.key] = p
    val factByKey = HashMap<String, MergeFact>()
    for (f in facts) factByKey[f.key] = f

    fun expandIds(ids: List<String>): MutableList<String> {
        val out = ArrayList<String>()
        for (i in ids) {
            val pos = posByKey[i]
            val fact = factByKey[i]
            when {
                pos != null -> out += pos.contributionIds
                fact != null -> out += fact.contributionIds
                else -> out.add(i)
            }
        }
        return out
    }

    val themes = ArrayList<CTheme>()
    for (theme in output.themes) {
        val newPositions = ArrayList<CPosition>()
        for (pos in theme.positions) {
            val variants = pos.variants.map { CVariant(it.statement, expandIds(it.contributionIds)) }.toMutableList()
            for (key in pos.contributionIds) {
                val src = posByKey[key] ?: continue // a merged group position brings its own variants along
                variants += src.variants.map { CVariant(it.statement, it.contributionIds.toMutableList()) }
            }
            newPositions.add(
                CPosition(
                    key = pos.key, label = pos.label, statement = pos.statement,
                    contributionIds = expandIds(pos.contributionIds), variants = variants,
                    counters = pos.counters.toMutableList(), novel = pos.novel,
                ),
            )
        }
        themes.add(CTheme(key = theme.key, title = theme.title, question = theme.question, positions = newPositions))
    }
    val newFacts = output.facts.map {
        CFact(statement = it.statement, contributionIds = expandIds(it.contributionIds), status = it.status,
            disputedBy = expandIds(it.disputedBy))
    }
    val seen = HashSet<String>()
    val mergedParticipants = partials.flatMap { it.participants }.filter { seen.add(it.authorKey) }
    val noise = partials.flatMap { it.noiseContributionIds } + output.noiseContributionIds
    val exchangeIds = LinkedHashSet(partials.flatMap { it.exchangeIds } + output.exchangeIds).toList()
    val notes = LinkedHashSet(partials.flatMap { it.contentNotes } + output.contentNotes).toList()
    return ConsolidationOutput(
        threadType = output.threadType, question = output.question, themes = themes,
        facts = newFacts.toMutableList(),
        participants = mergedParticipants.ifEmpty { output.participants }.toMutableList(),
        exchangeIds = exchangeIds.toMutableList(), noiseContributionIds = noise.toMutableList(),
        contentNotes = notes.toMutableList(),
    )
}
