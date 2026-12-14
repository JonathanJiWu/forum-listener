package app.forumlistener.digest.pipeline

import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.W
import app.forumlistener.digest.WB
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.humanInt
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.Position
import app.forumlistener.digest.schema.Theme
import app.forumlistener.digest.thread.Comment
import app.forumlistener.digest.thread.ThreadSnapshot

// Support statistics and quantifier phrases, computed by code, never estimated by the model
// (listener/pipeline/stats.py).

private val SMALL = listOf("no", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
val VERDICTS = listOf("NTA", "YTA", "ESH", "NAH", "INFO")
private val VERDICT_RE = Regex("$WB(NTA|YTA|ESH|NAH|INFO|YWBTA|YWNBTA)$WB")
private val VERDICT_MAP = mapOf("YWBTA" to "YTA", "YWNBTA" to "NTA")

// A verdict at the very start may be lowercase ("nta, my brother..."); elsewhere only capitals count,
// since "info" and "nah" are ordinary words.
private val LEADING_VERDICT_RE = Regex("^[^$W]{0,3}(NTA|YTA|ESH|NAH|INFO|YWBTA|YWNBTA)$WB", setOf(RegexOption.IGNORE_CASE))
private val FOCUS_WORD_RE = Regex("[a-z]{4,}")

/** The verdict a comment opens with ("NTA", "YTA", ...), mapped to the five standard ones. */
fun findVerdict(text: String?, window: Int = 160): String? {
    val t = text ?: ""
    val m = LEADING_VERDICT_RE.pyMatch(t) ?: VERDICT_RE.find(cpSlice(t, 0, window)) ?: return null
    val verdict = pyUpper(m.groupValues[1])
    return VERDICT_MAP[verdict] ?: verdict
}

/** Approximate, speakable counts: "seven", "about a dozen", "about 40", "about 1,200". */
fun countWords(n: Int): String = when {
    n < 0 -> SMALL.getOrNull(SMALL.size + n) ?: throw IndexOutOfBoundsException("list index out of range")
    n < 10 -> SMALL[n]
    n < 15 -> "about a dozen"
    n < 25 -> "about 20"
    n < 100 -> "about ${pyRoundInt(n / 5.0) * 5}"
    n < 1000 -> "about ${pyRoundInt(n / 10.0) * 10}"
    else -> "about ${humanInt(pyRoundInt(n / 100.0) * 100)}"
}

fun countPhrase(n: Int, noun: String = "commenter"): String = if (n == 1) "one $noun" else "${countWords(n)} ${noun}s"

/** A quantifier phrase for a position, from its distinct authors and share of the theme. */
fun supportPhrase(authors: Int, share: Double, pool: Int): String {
    if (pool >= 8 && authors >= 3) {
        if (share >= 0.85) return "nearly everyone who weighed in"
        if (share >= 0.65) return "most of the commenters who weighed in"
        if (share >= 0.5) return "about half of the commenters who weighed in"
        if (share >= 0.35) return "a sizable minority"
    }
    if (authors == 1) return "one commenter"
    if (authors == 2) return "two commenters"
    if (authors <= 4) return "a few commenters"
    if (authors <= 7) return "a handful of commenters"
    if (pool >= 8 && share < 0.2) return "a smaller group of ${countWords(authors)} commenters"
    return countPhrase(authors)
}

/**
 * math.log1p, as fdlibm computes it (StrictMath gives the same answer on every device). CPython uses the C library's,
 * which can be one ulp away (glibc on an FMA-capable CPU: 175 and 184 among 0..299, so the server's answer depends on
 * its CPU too). Weights are rounded to 3 decimals, which hides a one-ulp difference.
 */
internal fun pyLog1p(x: Double): Double = StrictMath.log1p(x)

/** Fill in stats, minority flags, theme shapes and weights for every position. */
fun computeStats(analysis: Analysis, snapshot: ThreadSnapshot) {
    val contributions = analysis.contributions
    val allAuthors = HashSet<String>()
    val membersByPosition = HashMap<String, List<String>>()
    for ((pid, pos) in analysis.positions) {
        val members = LinkedHashSet(pos.contributionIds + pos.variants.flatMap { it.contributionIds })
            .filter { it in contributions }
        membersByPosition[pid] = members
        members.mapTo(allAuthors) { contributions.getValue(it).authorKey }
    }
    val threadPool = allAuthors.size

    val topLevel = snapshot.comments.values
        .filter { it.depth == 0 && it.hasContent && !it.isBot }
        .sortedBy { -(it.score ?: 0) }
        .take(10)
    val topIds = topLevel.mapTo(HashSet()) { it.id }

    // OP's replies, to detect agreement or push-back on a position's comments.
    val opReplies = contributions.values.filter { it.isOp && it.commentId != "post" }

    for (theme in analysis.themes) {
        val themeAuthors = HashSet<String>()
        for (pid in theme.positionIds) {
            membersByPosition[pid].orEmpty().mapTo(themeAuthors) { contributions.getValue(it).authorKey }
        }
        val pool = themeAuthors.size
        theme.authors = pool
        val shares = ArrayList<Double>()
        for (pid in theme.positionIds) {
            val pos = analysis.positions.getValue(pid)
            val members = membersByPosition[pid].orEmpty()
            val authors = members.mapTo(HashSet()) { contributions.getValue(it).authorKey }
            val commentIds = members.mapTo(HashSet()) { contributions.getValue(it).commentId }
            val scores = commentIds.mapNotNull { snapshot.comments[it] }.map { maxOf(0, it.score ?: 0) }
            val st = pos.stats
            st.authors = authors.size
            st.comments = commentIds.size
            st.contributions = members.size
            st.totalScore = scores.sum()
            st.maxScore = scores.maxOrNull() ?: 0
            st.topLevelAuthors = members.map { contributions.getValue(it) }
                .filter { it.depth == 0 && it.commentId != "post" }
                .mapTo(HashSet()) { it.authorKey }.size
            st.themeShare = if (pool != 0) pyRound(authors.size.toDouble() / pool, 3) else 0.0
            st.threadShare = if (threadPool != 0) pyRound(authors.size.toDouble() / threadPool, 3) else 0.0
            if ("OP" in authors) {
                st.opEngagement = "op_position"
            } else {
                val relations = opReplies.filter { it.target in commentIds }.map { it.relation }
                st.opEngagement = when {
                    relations.any { it == "supports" || it == "answers" } -> "agreed"
                    relations.any { it == "opposes" || it == "corrects" || it == "qualifies" } -> "pushed_back"
                    "asks" in relations -> "asked"
                    else -> "none"
                }
            }
            val times = members.mapNotNull { contributions.getValue(it).createdUtc }.filter { it != 0.0 }
            st.earliestUtc = times.minWithOrNull { a, b -> pyCompare(a, b) }
            val topShare = commentIds.count { it in topIds }.toDouble() / maxOf(1, topIds.size)
            st.phrase = supportPhrase(st.authors, st.themeShare, pool)
            if (topShare >= 0.5 && st.authors >= 3) {
                st.phrase = if (st.themeShare >= 0.5) "most of the top-voted replies" else st.phrase
            }
            st.countPhrase = countPhrase(st.authors)
            st.weight = pyRound(
                2.0 * pyLog1p(st.authors.toDouble()) + 0.5 * pyLog1p(st.totalScore.toDouble()) + 0.3 * st.topLevelAuthors +
                    (if (st.opEngagement == "agreed" || st.opEngagement == "op_position") 0.5 else 0.0) +
                    (if (pos.novel) 1.0 else 0.0) + 1.5 * topShare,
                3,
            )
            shares.add(st.themeShare)
        }
        if (theme.positionIds.size <= 1) {
            theme.shape = "single"
        } else {
            val top = shares.maxOrNull() ?: 0.0
            theme.shape = if (top >= 0.85) "consensus" else if (top >= 0.65) "lopsided" else "split"
        }
        val topShare = shares.maxOrNull() ?: 0.0
        for (pid in theme.positionIds) {
            val pos = analysis.positions.getValue(pid)
            // Minority is relative: a small share next to a clearly bigger position in the same theme.
            val small = pos.stats.themeShare < 0.25 && topShare >= 2 * pos.stats.themeShare
            pos.minority = theme.positionIds.size > 1 && pool >= 4 &&
                (small || (pos.novel && pos.stats.authors <= 2 && topShare > pos.stats.themeShare))
        }
    }
    analysis.distinctAuthors = threadPool
}

private fun focusWords(text: String): Set<String> = FOCUS_WORD_RE.findAll(pyLower(text)).map { it.value }.toSet()

fun rankAndSelect(analysis: Analysis, budget: Int, minorityQuota: Int, focus: String? = null) {
    val focusWords = focusWords(focus ?: "")
    val positions = analysis.positions.values.toList()

    fun score(p: Position): Double {
        var boost = 0.0
        if (focusWords.isNotEmpty()) {
            val words = focusWords(p.statement + " " + p.label)
            boost = 1.5 * words.count { it in focusWords }
        }
        return p.stats.weight + boost
    }

    val ranked = positions.sortedWith(Comparator<Position> { a, b -> pyCompare(-score(a), -score(b)) }.then { a, b ->
        PY_STRING_ORDER.compare(a.id, b.id)
    })
    for ((index, pos) in ranked.withIndex()) {
        val n = index + 1
        pos.rank = n
        pos.selected = n <= budget
    }
    val extras = ranked.filter { !it.selected && (it.minority || it.novel) }
        .sortedWith(compareBy<Position> { !it.novel }.then { a, b -> pyCompare(-score(a), -score(b)) })
    for (pos in extras.take(minorityQuota)) pos.selected = true
    // Keep every position that is a counter to a selected top-3 position, so disagreement survives.
    for (pos in ranked.take(3)) {
        for (counter in pos.counters) {
            analysis.positions[counter]?.selected = true
        }
    }
    // Order themes by their best selected position.
    fun themeRank(themePositionIds: List<String>): Int =
        themePositionIds.map { analysis.positions.getValue(it) }.filter { it.selected }.minOfOrNull { it.rank } ?: 10_000
    analysis.themes.sortWith(compareBy<Theme> { themeRank(it.positionIds) }.then { a, b ->
        PY_STRING_ORDER.compare(a.id, b.id)
    })
    for (theme in analysis.themes) theme.positionIds.sortBy { analysis.positions.getValue(it).rank }
}

/** A verdict the author gave in a later EDIT or UPDATE ("Changing to NAH"); it replaces the first one. */
fun editedVerdict(comment: Comment): String? {
    var found: String? = null
    for (span in comment.updateSpans) {
        for (m in VERDICT_RE.findAll(cpSlice(comment.text, span[0], span[1]))) found = m.groupValues[1]
    }
    if (found.isNullOrEmpty()) return null
    return VERDICT_MAP[found] ?: found
}

/** Count top-level judgments ("NTA", "YTA", ...), one per distinct author. */
fun verdictTally(analysis: Analysis, snapshot: ThreadSnapshot): MutableMap<String, Int>? {
    val counted = LinkedHashMap<String, String>()
    val byComment = LinkedHashMap<String, MutableList<Contribution>>()
    for (c in analysis.contributions.values) byComment.getOrPut(c.commentId) { ArrayList() }.add(c)
    val topLevel = snapshot.comments.values.filter { it.depth == 0 && it.hasContent }.sortedBy { it.order }
    for (comment in topLevel) {
        if (comment.authorKey in counted || comment.isOp || comment.isBot) continue
        var verdict = editedVerdict(comment)
        if (verdict == null) {
            for (contrib in byComment[comment.id].orEmpty()) {
                var tag = pyStrip(pyUpper(contrib.stance ?: ""))
                tag = VERDICT_MAP[tag] ?: tag
                if (tag in VERDICTS) {
                    verdict = tag
                    break
                }
            }
        }
        if (verdict == null) verdict = findVerdict(comment.text)
        if (!verdict.isNullOrEmpty()) counted[comment.authorKey] = verdict
    }
    if (counted.isEmpty()) return null
    val tally = LinkedHashMap<String, Int>()
    for (v in VERDICTS) tally[v] = 0
    for (verdict in counted.values) tally[verdict] = tally.getValue(verdict) + 1
    return tally
}
