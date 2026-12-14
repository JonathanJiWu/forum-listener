package app.forumlistener.digest.thread

import app.forumlistener.digest.pyStrip
import kotlinx.serialization.Serializable

// ThreadSnapshot: a normalized view of one captured Reddit thread (listener/snapshot.py). The JSON is the
// same as the Python model's, so a snapshot written by either side reads in the other.
//
// Spans are [start, end) code-point offsets into `text`, as Python counts them.

const val SNAPSHOT_FORMAT = "forum-listener.snapshot.v1"

@Serializable
data class Link(
    var url: String,
    var domain: String,
    var text: String? = null,
)

@Serializable
data class Post(
    var id: String,
    var subreddit: String,
    var title: String,
    var author: String,
    var authorKey: String = "OP",
    var bodyMd: String = "",
    var text: String = "",
    var quoteSpans: MutableList<List<Int>> = mutableListOf(),
    var spoilerSpans: MutableList<List<Int>> = mutableListOf(),
    var updateSpans: MutableList<List<Int>> = mutableListOf(),
    var links: MutableList<Link> = mutableListOf(),
    /** The link target for link posts. */
    var url: String? = null,
    var domain: String? = null,
    var isSelf: Boolean = true,
    /** "image", "gallery", "video", "poll", ... */
    var media: String? = null,
    var linkSummary: String? = null,
    var permalink: String,
    var flair: String? = null,
    var createdUtc: Double? = null,
    var edited: Double? = null,
    var score: Int? = null,
    var upvoteRatio: Double? = null,
    var numComments: Int? = null,
    var nsfw: Boolean = false,
    var spoiler: Boolean = false,
    var locked: Boolean = false,
    var archived: Boolean = false,
)

@Serializable
data class Comment(
    var id: String,
    /** null: the comment replies to the post. */
    var parentId: String? = null,
    var depth: Int = 0,
    var author: String,
    var authorKey: String,
    var isOp: Boolean = false,
    var score: Int? = null,
    var scoreHidden: Boolean = false,
    var createdUtc: Double? = null,
    var edited: Double? = null,
    var distinguished: String? = null,
    var stickied: Boolean = false,
    var collapsed: Boolean = false,
    /** "ok", "deleted" or "removed". */
    var state: String = "ok",
    var isBot: Boolean = false,
    var bodyMd: String = "",
    var text: String = "",
    var quoteSpans: MutableList<List<Int>> = mutableListOf(),
    var spoilerSpans: MutableList<List<Int>> = mutableListOf(),
    var updateSpans: MutableList<List<Int>> = mutableListOf(),
    var links: MutableList<Link> = mutableListOf(),
    var hasCode: Boolean = false,
    var permalink: String? = null,
    var children: MutableList<String> = mutableListOf(),
    var order: Int = 0,
    var orphan: Boolean = false,
) {
    val hasContent: Boolean get() = state == "ok" && pyStrip(text).isNotEmpty()
}

@Serializable
data class MoreStub(
    /** null: top level. */
    var parentId: String?,
    /** "more" or "continue". */
    var kind: String,
    var count: Int = 0,
    var children: MutableList<String> = mutableListOf(),
    var depth: Int = 0,
)

@Serializable
data class AuthorInfo(
    var key: String,
    var username: String,
    var isOp: Boolean = false,
    var isBot: Boolean = false,
    var deleted: Boolean = false,
    var commentIds: MutableList<String> = mutableListOf(),
    var totalScore: Int = 0,
    var distinguished: String? = null,
)

@Serializable
data class Coverage(
    var reported: Int? = null,
    var captured: Int = 0,
    var withContent: Int = 0,
    var deleted: Int = 0,
    var removed: Int = 0,
    var bots: Int = 0,
    var unexpandedStubs: Int = 0,
    var unexpandedComments: Int = 0,
    var continueThreads: Int = 0,
    var orphans: Int = 0,
    var budgetHit: Boolean = false,
    var mode: String = "full",
    var partial: Boolean = false,
    var focusCommentId: String? = null,
    var requests: Int? = null,
    var errors: MutableList<String> = mutableListOf(),
)

@Serializable
data class ThreadSnapshot(
    var format: String = SNAPSHOT_FORMAT,
    var id: String,
    var post: Post,
    var comments: MutableMap<String, Comment>,
    var roots: MutableList<String>,
    var stubs: MutableList<MoreStub> = mutableListOf(),
    var authors: MutableMap<String, AuthorInfo> = mutableMapOf(),
    var capturedAt: String,
    var source: String,
    var sort: String? = null,
    var url: String,
    var coverage: Coverage,
    var warnings: MutableList<String> = mutableListOf(),
) {
    /** Depth-first walk in display order. */
    fun walk(start: List<String>? = null): Sequence<Comment> = sequence {
        val stack = ArrayList((start ?: roots).asReversed())
        while (stack.isNotEmpty()) {
            val comment = comments[stack.removeAt(stack.size - 1)] ?: continue
            yield(comment)
            stack.addAll(comment.children.asReversed())
        }
    }

    fun subtreeIds(rootId: String): List<String> = walk(listOf(rootId)).map { it.id }.toList()

    /** Ancestors from the top-level comment down to the parent (not the comment itself). */
    fun ancestors(commentId: String): List<Comment> {
        val chain = ArrayList<Comment>()
        val seen = HashSet<String>()
        var current = comments[commentId]
        while (current != null) {
            val parentId = current.parentId
            if (parentId.isNullOrEmpty() || !seen.add(parentId)) break
            val parent = comments[parentId] ?: break
            chain.add(parent)
            current = parent
        }
        return chain.asReversed()
    }

    fun username(authorKey: String): String = authors[authorKey]?.username ?: authorKey

    fun commentUrl(commentId: String): String {
        val link = comments[commentId]?.permalink
        if (!link.isNullOrEmpty()) return if (link.startsWith("http")) link else "https://www.reddit.com$link"
        val base = if (post.permalink.startsWith("http")) post.permalink else "https://www.reddit.com${post.permalink}"
        return if (commentId != "post") "${base.trimEnd('/')}/$commentId/" else base
    }
}
