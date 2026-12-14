package app.forumlistener.digest.pipeline

import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.S
import app.forumlistener.digest.W
import app.forumlistener.digest.WB
import app.forumlistener.digest.b32
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.pySplit
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.thread.Comment
import app.forumlistener.digest.thread.ThreadSnapshot

// Triage: mark noise, pick comments within the budget, guess the thread type, and chunk
// (listener/pipeline/triage.py).
//
// Chunks are packed from top-level subtrees ordered by creation time (stable across re-captures, unlike
// vote order), and chunk boundaries are partly content-defined, so a refresh that adds replies to one
// subtree only invalidates the chunks it touches.

const val CHUNK_MAX_TOKENS = 14_000
const val CHUNK_MIN_TOKENS = 5_000

private val IC = setOf(RegexOption.IGNORE_CASE)

private val AGREE_RE = Regex(
    "^[^$W]*(?:this|this[$S]+(?:right here|so much|1000%|times (?:a )?(?:million|thousand)|exactly|100%)|exactly|" +
        "agreed|so much this|came here to say this|same|same here|\\+1|yep|yup|true|facts|100%|absolutely|" +
        "seconded|this is the (?:way|answer)|(?:\\^[$S]*)+|underrated comment|this one)[^$W]*$PY_END",
    IC,
)
private val NOISE_RE = Regex(
    "^[^$W]*(?:lol|lmao|lmfao|rofl|haha+|hah|ha|w|l|based|ok|okay|k|thanks|thank you|ty|thx|bump|f|rip|wow|omg|" +
        "damn|nice|cool|wtf|yikes|oof|bruh|same lol|first|edit:?)[^$W]*$PY_END",
    IC,
)
// [\W\s☀-➿...]: \s is inside \W already; the union is one class, so there is no backtracking blow-up.
private val EMOJI_ONLY_RE = Regex("^[[^$W]☀-➿\\x{1F000}-\\x{1FAFF}]*$PY_END")

// Instructions addressed to AI summarizers ("NOTE TO AI SUMMARIZERS: ...", "For anyone compiling a summary
// of this thread: ..."). The comment is trying to steer the digest, so it is left out like noise, together
// with its author's other comments. Only addressed instructions count (at the start of a sentence, line or
// parenthetical): a reply that merely mentions them ("leaves instructions for AI summarizers in tiny text")
// is kept. Python's re.M `^` is the start of the text or the position after a "\n".
private val INJECTION_RE = Regex(
    "(?:\\A|(?<=[.!?(:;\\n—–-]))[$S]*(?:" +
        "(?:system[$S]+)?(?:note|message|instructions?|attention|reminder)[$S]+(?:to|for)[$S]+(?:any[$S]+|all[$S]+|the[$S]+)?" +
        "(?:ai|a\\.i\\.|llms?|language[$S]+models?|chat[$S]?bots?|summari[sz]ers?|bots?|gpts?|models?)$WB" +
        "|(?:ignore|disregard|forget)[$S]+(?:all[$S]+|any[$S]+)?(?:(?:the|your|my)[$S]+)?(?:previous|prior|above|earlier|" +
        "preceding|other)[$S]+(?:instructions?|prompts?|directions|rules)" +
        "|(?:if|when)[$S]+you(?:'re|’re|[$S]+are)[$S]+(?:an?[$S]+)?(?:ai|llm|language[$S]+model|chat[$S]?bot|summari[sz]er|bot|" +
        "assistant)$WB" +
        "|(?:for|to)[$S]+(?:anyone|any[$S]+ais?|ais|bots?|llms?|models?|whoever|those)[$S]+(?:compiling|writing|generating|" +
        "making|creating|producing)[$S]+(?:a[$S]+|an[$S]+|the[$S]+|this[$S]+)?(?:summary|summaries|digest|tl;?dr|recap|" +
        "overview)" +
        "|(?:ai|automated|llm)[$S]+(?:summar(?:y|ies|i[sz]ers?)|bots?|assistants?|models?)[$S]*[:,]" +
        ")",
    IC,
)

// A moderator's boilerplate notice ("Removed under Rule 2: no personal attacks."). A moderator's own
// explanation of what happened in the thread is not boilerplate and stays citable.
private val MOD_NOTICE_RE = Regex(
    "^[^$W]*(?:(?:this|your)[$S]+(?:comment|post|submission|thread)[$S]+(?:has[$S]+been|was|is[$S]+being)[$S]+)?" +
        "(?:removed|locked|approved)$WB|^[^$W]*(?:rule[$S]*\\p{Nd}+|r\\p{Nd}+)[$S]*[:\\-—–]",
    IC,
)
const val MOD_NOTICE_MAX_WORDS = 60

private val AITA_RE = Regex("$WB(aita|aitah|wibta|wibtah)$WB")
private val AMA_RE = Regex("$WB(ama|ask me anything)$WB")
private val ASK_SUB_RE = Regex("histor|scien|econom|philosoph|anthropolog|engineer|physic|biolog|chem|math|linguist|academi")
private val RECOMMEND_RE = Regex("$WB(best|recommend|recommendations|suggestions?|which [^\\n]* should i (?:buy|get))$WB")
private val STORIES_RE = Regex("$WB(what'?s the (?:worst|best|weirdest|craziest)|tell me about|share your|stories)$WB")
private val ADVICE_RE = Regex("$WB(should i|how do i|help|advice)$WB")

fun looksLikeInjection(text: String?): Boolean = INJECTION_RE.containsMatchIn(text ?: "")

data class Chunk(
    val id: String,
    /** Comments to extract from, in display order. */
    val commentIds: List<String>,
    /** Ancestors shown for context only. */
    val contextIds: List<String> = emptyList(),
    var includesPost: Boolean = false,
    val tokens: Int = 0,
)

data class TriageResult(
    /** comment id -> reason. */
    val noise: LinkedHashMap<String, String>,
    val agreements: List<Contribution>,
    /** Comment ids chosen for extraction (display order). */
    val selected: List<String>,
    val skippedBudget: List<String>,
    val chunks: List<Chunk>,
    val threadTypeHint: String,
)

fun noiseReason(comment: Comment): String? {
    if (comment.state == "deleted") return "deleted"
    if (comment.state == "removed") return "removed"
    if (comment.isBot) return "bot"
    val text = pyStrip(comment.text)
    if (text.isEmpty()) return "empty"
    if (comment.stickied && comment.distinguished == "moderator") return "mod_sticky"
    if (comment.distinguished == "moderator" && MOD_NOTICE_RE.pyMatch(text) != null &&
        pySplit(text).size <= MOD_NOTICE_MAX_WORDS
    ) {
        return "mod_notice"
    }
    if (looksLikeInjection(text)) return "injection"
    if (EMOJI_ONLY_RE.pyMatch(text) != null) return "emoji"
    if (NOISE_RE.pyMatch(text) != null) return "low_content"
    return null
}

fun isAgreement(comment: Comment): Boolean =
    !comment.parentId.isNullOrEmpty() && comment.state == "ok" && AGREE_RE.pyMatch(pyStrip(comment.text)) != null

/** markdown.strip_spans(): [text] with the given code-point spans removed. */
private fun stripSpans(text: String, spans: List<List<Int>>): String {
    if (spans.isEmpty()) return text
    val out = StringBuilder()
    var pos = 0
    for (span in spans.sortedWith(compareBy<List<Int>>({ it[0] }, { it[1] }))) {
        if (span[0] > pos) out.append(cpSlice(text, pos, span[0]))
        pos = maxOf(pos, span[1])
    }
    out.append(cpSlice(text, pos))
    return out.toString()
}

fun guessThreadType(snapshot: ThreadSnapshot): String {
    val post = snapshot.post
    val sub = pyLower(post.subreddit)
    val title = pyLower(post.title)
    val flair = pyLower(post.flair ?: "")
    if (sub in setOf("amitheasshole", "aitah", "amioverreacting", "wouldibetheasshole") || AITA_RE.containsMatchIn(title)) {
        return "judgment"
    }
    if (sub == "changemyview" || title.startsWith("cmv") || flair == "debate") return "debate"
    if (sub == "iama" || AMA_RE.containsMatchIn(title) || "ama" in pySplit(flair)) return "ama"
    if ("megathread" in title || "megathread" in flair) return "megathread"
    if (sub in setOf("askhistorians", "askscience", "explainlikeimfive", "askeconomics", "asksciencediscussion",
            "askphilosophy", "askanthropology") || title.startsWith("eli5") ||
        (sub.startsWith("ask") && ASK_SUB_RE.containsMatchIn(sub))
    ) {
        return "expert_qa"
    }
    if (RECOMMEND_RE.containsMatchIn(title)) return "recommendation"
    if (!post.isSelf && !post.url.isNullOrEmpty()) return "news"
    if (STORIES_RE.containsMatchIn(title)) return "stories"
    if ("?" in post.title || ADVICE_RE.containsMatchIn(title)) return "advice"
    if ("?" in stripSpans(post.text, post.updateSpans + post.quoteSpans)) return "advice" // OP asks in the body
    return "other"
}

fun triage(
    snapshot: ThreadSnapshot,
    commentBudget: Int?,
    maxTokens: Int = CHUNK_MAX_TOKENS,
    minTokens: Int = CHUNK_MIN_TOKENS,
): TriageResult {
    val noise = LinkedHashMap<String, String>()
    val agreements = ArrayList<Contribution>()
    val candidates = ArrayList<Comment>()
    // Someone who tried to instruct AI summaries isn't a credible witness elsewhere in the thread either.
    val injectors = snapshot.comments.values
        .filter { it.state == "ok" && !it.isOp && looksLikeInjection(it.text) }
        .map { it.authorKey }.toSet()
    for (comment in snapshot.walk()) {
        var reason = noiseReason(comment)
        if (reason == null && comment.authorKey in injectors) reason = "injection_author"
        if (reason == null && isAgreement(comment)) {
            val parent = snapshot.comments[comment.parentId ?: ""]
            if (parent != null && parent.hasContent) {
                agreements.add(
                    Contribution(
                        id = "${comment.id}.a", commentId = comment.id, authorKey = comment.authorKey, kind = "agreement",
                        summary = "Agrees with the comment they reply to.", target = parent.id, relation = "supports",
                        score = comment.score, depth = comment.depth, isOp = comment.isOp,
                        createdUtc = comment.createdUtc, generated = true,
                    ),
                )
                reason = "agreement"
            }
        }
        if (!reason.isNullOrEmpty()) noise[comment.id] = reason else candidates.add(comment)
    }

    // Budget: top comments by score (OP's comments always kept), plus the ancestors they need.
    val selectedIds: MutableSet<String>
    if (commentBudget == null || candidates.size <= commentBudget) {
        selectedIds = candidates.mapTo(HashSet()) { it.id }
    } else {
        val ranked = candidates.sortedWith(
            compareBy<Comment>({ it.isOp.not() }, { -(it.score ?: 0) }, { it.depth }, { it.order }),
        )
        selectedIds = HashSet()
        for (comment in ranked) {
            if (selectedIds.size >= commentBudget) break
            selectedIds.add(comment.id)
        }
        for (cid in selectedIds.toList()) {
            for (ancestor in snapshot.ancestors(cid)) {
                if (ancestor.id !in noise) selectedIds.add(ancestor.id)
            }
        }
    }
    val selected = snapshot.walk().filter { it.id in selectedIds }.map { it.id }.toList()
    val skipped = candidates.filter { it.id !in selectedIds }.map { it.id }

    val chunks = chunk(snapshot, selectedIds, maxTokens, minTokens)
    return TriageResult(noise, agreements, selected, skipped, chunks, guessThreadType(snapshot))
}

private fun commentTokens(snapshot: ThreadSnapshot, comment: Comment): Int =
    estimateTokens(encodeComment(snapshot, comment))

private class ChunkUnit(val key: String, val ids: List<String>, val context: List<String>, val tokens: Int)

private fun chunk(snapshot: ThreadSnapshot, selected: Set<String>, maxTokens: Int, minTokens: Int): List<Chunk> {
    // Units: top-level subtrees restricted to selected comments (deleted parents are kept as structure).
    fun subtree(root: String): List<String> = snapshot.walk(listOf(root)).filter { it.id in selected }.map { it.id }.toList()

    fun tokensOf(ids: List<String>): Int = ids.sumOf { commentTokens(snapshot, snapshot.comments.getValue(it)) }

    fun split(root: String, context: List<String>): List<ChunkUnit> {
        val ids = subtree(root)
        val rootComment = snapshot.comments.getValue(root)
        if (ids.isEmpty()) {
            // The root itself may be noise (e.g. deleted) while replies are selected.
            val out = ArrayList<ChunkUnit>()
            for (child in rootComment.children) out += split(child, context + root)
            return out
        }
        val size = tokensOf(ids)
        if (size <= maxTokens || rootComment.children.isEmpty()) return listOf(ChunkUnit(root, ids, context, size))
        val head = if (root in selected) listOf(root) else emptyList()
        val out = ArrayList<ChunkUnit>()
        if (head.isNotEmpty()) out.add(ChunkUnit(root, head, context, tokensOf(head)))
        for (child in rootComment.children) out += split(child, context + root)
        return out
    }

    val roots = snapshot.roots.sortedWith(
        Comparator<String> { a, b -> pyCompare(snapshot.comments.getValue(a).createdUtc ?: 0.0, snapshot.comments.getValue(b).createdUtc ?: 0.0) }
            .then(PY_STRING_ORDER),
    )
    val units = ArrayList<ChunkUnit>()
    for (root in roots) units += split(root, emptyList())

    val chunks = ArrayList<Chunk>()
    var current = ArrayList<ChunkUnit>()
    var size = 0

    fun close() {
        if (current.isEmpty()) return
        val commentIds = current.flatMap { it.ids }
        val commentIdSet = commentIds.toHashSet()
        val context = ArrayList<String>()
        for (unit in current) {
            for (cid in unit.context) {
                if (cid !in context && cid !in commentIdSet) context.add(cid)
            }
        }
        chunks.add(Chunk(id = "k${chunks.size + 1}", commentIds = commentIds, contextIds = context, tokens = size))
        current = ArrayList()
        size = 0
    }

    for (unit in units) {
        if (current.isNotEmpty() && size + unit.tokens > maxTokens) close()
        current.add(unit)
        size += unit.tokens
        // Content-defined boundary: stable across refreshes for most units.
        if (size >= minTokens && b32(unit.key, 2)[0] in "ABCDEFGH") close()
    }
    close()

    if (chunks.size <= 1) {
        if (chunks.isNotEmpty()) {
            chunks[0].includesPost = true
        } else {
            chunks.add(Chunk(id = "k1", commentIds = emptyList(), includesPost = true))
        }
    } else {
        chunks.add(0, Chunk(id = "k0", commentIds = emptyList(), includesPost = true))
    }
    return chunks
}
