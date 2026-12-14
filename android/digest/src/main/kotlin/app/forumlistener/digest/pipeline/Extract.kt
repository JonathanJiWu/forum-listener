package app.forumlistener.digest.pipeline

import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.S
import app.forumlistener.digest.W
import app.forumlistener.digest.WB
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.Exchange
import app.forumlistener.digest.schema.ExtractionOutput
import app.forumlistener.digest.thread.ThreadSnapshot
import app.forumlistener.digest.wordCount

// Extract contributions from each chunk (map step) and validate them in code (listener/pipeline/extract.py).

class ChunkResult(
    val chunkId: String,
    val contributions: MutableList<Contribution> = mutableListOf(),
    val exchanges: MutableList<Exchange> = mutableListOf(),
    var noise: List<String> = emptyList(),
    val errors: MutableList<String> = mutableListOf(),
    /** Extractable comments with no contribution and not noise. */
    var missing: List<String> = emptyList(),
    var quoteRepairs: Int = 0,
    var dropped: Int = 0,
)

fun maxContributions(words: Int): Int = when {
    words < 80 -> 1
    words < 200 -> 2
    words < 400 -> 3
    else -> 6
}

/** The question, the situation and any updates. */
const val POST_MIN_CONTRIBUTIONS = 4

// An OP comment that reports back ("Update: ...", "Updated the post", a delta) updates the thread.
private val OP_UPDATE_RE = Regex(
    "^[^$W]*(?:(?:final|quick|small|mini|another|last)[$S]+)?(?:update[sd]?|edit|eta|actualiz(?:o|ación))$WB" +
        "|^[^$W]*i[$S]+updated[$S]+(?:the|my)[$S]+post$WB|!delta$WB|Δ",
    setOf(RegexOption.IGNORE_CASE),
)

private class Source(
    val text: String,
    val quoteSpans: List<List<Int>>,
    val updateSpans: List<List<Int>>,
    val authorKey: String,
    val score: Int?,
    val depth: Int,
    val isOp: Boolean,
    val created: Double?,
)

private fun sourceOf(snapshot: ThreadSnapshot, commentId: String): Source {
    if (commentId == "post") {
        val post = snapshot.post
        return Source(post.text, post.quoteSpans, post.updateSpans, "OP", null, 0, true, post.createdUtc)
    }
    val c = snapshot.comments.getValue(commentId)
    return Source(c.text, c.quoteSpans, c.updateSpans, c.authorKey, c.score, c.depth, c.isOp, c.createdUtc)
}

/** Post quotes may come from the body, the title or the linked-page summary. */
fun postQuote(snapshot: ThreadSnapshot, quote: String): String? {
    val post = snapshot.post
    return findQuote(quote, post.text, post.quoteSpans)
        ?: findQuote(quote, post.title)
        ?: if (!post.linkSummary.isNullOrEmpty()) findQuote(quote, post.linkSummary) else null
}

fun validateExtraction(snapshot: ThreadSnapshot, chunk: Chunk, output: ExtractionOutput): ChunkResult {
    val result = ChunkResult(chunk.id)
    val allowed = chunk.commentIds.toHashSet()
    if (chunk.includesPost) allowed.add("post")
    val perComment = LinkedHashMap<String, Int>()
    for (item in output.contributions) {
        val cid = pyStrip(item.commentId)
        if (cid !in allowed) {
            if (cid in chunk.contextIds) {
                result.errors.add("Contribution for $cid came from a context-only comment.")
            } else {
                result.errors.add("Unknown comment id ${pyRepr(cid)}.")
            }
            result.dropped++
            continue
        }
        if (cid != "post" && !snapshot.comments.getValue(cid).hasContent) {
            result.errors.add("Comment $cid is ${snapshot.comments.getValue(cid).state}; it has no text to extract.")
            result.dropped++
            continue
        }
        val source = sourceOf(snapshot, cid)
        var limit = maxContributions(wordCount(source.text))
        if (cid == "post") limit = maxOf(limit, POST_MIN_CONTRIBUTIONS)
        if ((perComment[cid] ?: 0) >= limit) {
            result.dropped++
            continue
        }
        perComment[cid] = (perComment[cid] ?: 0) + 1
        var quote: String? = null
        val itemQuote = item.quote
        if (!itemQuote.isNullOrEmpty()) {
            quote = if (cid == "post") postQuote(snapshot, itemQuote) else findQuote(itemQuote, source.text, source.quoteSpans)
            if (quote == null) {
                result.errors.add(
                    "Quote for $cid is not an exact substring of that comment's own words: ${pyRepr(cpSlice(itemQuote, 0, 80))}.",
                )
            } else if (quote != pyStrip(itemQuote)) {
                result.quoteRepairs++
            }
        }
        var target = pyStrip(item.target.ifEmpty { "post" })
        if (target != "post" && target !in snapshot.comments) {
            target = if (cid != "post") snapshot.comments.getValue(cid).parentId?.ifEmpty { null } ?: "post" else "post"
        }
        var isUpdate = false
        if (source.updateSpans.isNotEmpty() && (cid == "post" || source.isOp)) {
            if (!quote.isNullOrEmpty()) {
                val start = pyFind(source.text, quote)
                isUpdate = source.updateSpans.any { it[0] <= start && start < it[1] }
            } else if (cid != "post") {
                isUpdate = true
            }
        }
        if (!isUpdate && source.isOp && cid != "post" && OP_UPDATE_RE.containsMatchIn(source.text)) isUpdate = true
        val summary = joinWords(item.summary)
        if (summary.isEmpty()) {
            result.dropped++
            continue
        }
        result.contributions.add(
            Contribution(
                id = "$cid.${perComment.getValue(cid)}",
                commentId = cid,
                authorKey = source.authorKey,
                kind = item.kind,
                summary = summary,
                target = target,
                relation = item.relation,
                evidenceType = item.evidence.type,
                evidenceDetail = item.evidence.detail,
                quote = quote,
                tone = item.tone,
                expertise = item.selfDescribedExpertise,
                confidence = item.confidence,
                stance = pyStrip(item.stance ?: "").ifEmpty { null },
                score = source.score,
                depth = source.depth,
                isOp = source.isOp,
                isUpdate = isUpdate,
                createdUtc = source.created,
                chunk = chunk.id,
            ),
        )
    }
    val knownAuthors = snapshot.comments.values.mapTo(HashSet()) { it.authorKey } + "OP"
    for ((index, ex) in output.exchanges.withIndex()) {
        val n = index + 1
        val ids = ex.commentIds.filter { it in snapshot.comments }
        if (ids.size < 2) continue
        val participants = ex.participants.filter { it in knownAuthors }.ifEmpty {
            ids.map { snapshot.comments.getValue(it).authorKey }.toSet().sortedWith(PY_STRING_ORDER)
        }
        result.exchanges.add(
            Exchange(
                id = "${chunk.id}x$n", commentIds = ids.toMutableList(), participants = participants.toMutableList(),
                crux = joinWords(ex.crux), outcome = ex.outcome,
            ),
        )
    }
    result.noise = output.noiseCommentIds.filter { it in allowed && it !in perComment }
    val covered = perComment.keys + result.noise
    result.missing = chunk.commentIds.filter { it !in covered }
    return result
}

/** Retry once when validation found real problems (not just quote repairs). */
fun needsRetry(result: ChunkResult, chunk: Chunk): Boolean {
    if (result.errors.isEmpty()) return false
    val total = maxOf(1, result.contributions.size + result.dropped)
    return result.errors.size >= 3 || result.errors.size.toDouble() / total >= 0.2
}
