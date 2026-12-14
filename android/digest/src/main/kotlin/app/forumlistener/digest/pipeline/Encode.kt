package app.forumlistener.digest.pipeline

import app.forumlistener.digest.cpLen
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.pyRStrip
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.thread.Comment
import app.forumlistener.digest.thread.ThreadSnapshot
import java.time.Instant
import java.time.ZoneOffset

// Compact, injection-resistant prompt encoding of posts, comments and contributions
// (listener/pipeline/encode.py).
//
// Authors appear only as pseudonymous keys ("OP", "A7K2Q"). Text quoted from someone else is wrapped in
// <quoting_parent> so it is never mistaken for the quoting author's view. Angle brackets inside user text
// are replaced by look-alike characters so comments can't close or open tags. Scores are left out so
// cached extractions survive vote changes.

/** Replaces < and > with look-alikes. */
fun safeText(text: String): String = text.replace('<', '‹').replace('>', '›')

/** Turns the look-alikes back into < and > (str.translate(UNBRACKET)). */
fun unbracket(text: String): String = text.replace('‹', '<').replace('›', '>')

fun attr(value: Any?): String = htmlEscape(value.toString(), quote = true)

fun estimateTokens(text: String): Int = maxOf(1, (cpLen(text) / 3.6).toInt())

private fun dateOf(ts: Double?): String {
    if (!ts.truthy()) return "unknown"
    return Instant.ofEpochSecond(Math.floor(ts!!).toLong()).atOffset(ZoneOffset.UTC).toLocalDate().toString()
}

/** Text with <quoting_parent> and <update> tags at the recorded spans. */
private fun withSpans(text: String, quoteSpans: List<List<Int>>, updateSpans: List<List<Int>>): String {
    data class Mark(val start: Int, val end: Int, val tag: String)
    val marks = ArrayList<Mark>()
    for (span in quoteSpans) marks.add(Mark(span[0], span[1], "quoting_parent"))
    for (span in updateSpans) marks.add(Mark(span[0], span[1], "update"))
    if (marks.isEmpty()) return safeText(text)
    marks.sortWith(compareBy<Mark>({ it.start }, { it.end }).thenBy { it.tag })
    val out = StringBuilder()
    var pos = 0
    for (mark in marks) {
        if (mark.start < pos) continue // overlapping spans: keep the first
        out.append(safeText(cpSlice(text, pos, mark.start)))
        out.append("<${mark.tag}>${safeText(cpSlice(text, mark.start, mark.end))}</${mark.tag}>")
        pos = mark.end
    }
    out.append(safeText(cpSlice(text, pos)))
    return out.toString()
}

fun encodePost(snapshot: ThreadSnapshot): String {
    val post = snapshot.post
    val attrs = mutableListOf("subreddit=\"${attr(post.subreddit)}\"", "author=\"OP\"", "posted=\"${dateOf(post.createdUtc)}\"")
    if (!post.flair.isNullOrEmpty()) attrs.add("flair=\"${attr(post.flair)}\"")
    if (!post.isSelf) attrs.add("link_domain=\"${attr(post.domain ?: "")}\"")
    if (!post.media.isNullOrEmpty()) attrs.add("media=\"${attr(post.media)}\"")
    if (post.edited.truthy()) attrs.add("edited=\"yes\"")
    val body = if (post.text.isNotEmpty()) withSpans(post.text, post.quoteSpans, post.updateSpans) else ""
    val parts = mutableListOf("<post id=\"post\" ${attrs.joinToString(" ")}>", "<title>${safeText(post.title)}</title>")
    if (!post.linkSummary.isNullOrEmpty()) {
        parts.add("<linked_page_summary>${safeText(post.linkSummary!!)}</linked_page_summary>")
    }
    parts.add("<body>${body.ifEmpty { "(no text)" }}</body>")
    parts.add("</post>")
    return parts.joinToString("\n")
}

fun encodeComment(snapshot: ThreadSnapshot, comment: Comment, context: Boolean = false, maxChars: Int? = null): String {
    val parent = comment.parentId?.ifEmpty { null } ?: "post"
    val attrs = mutableListOf(
        "id=\"${attr(comment.id)}\"", "parent=\"${attr(parent)}\"", "depth=\"${comment.depth}\"",
        "author=\"${attr(comment.authorKey)}\"",
    )
    val flags = ArrayList<String>()
    if (comment.edited.truthy()) flags.add("edited")
    if (!comment.distinguished.isNullOrEmpty()) flags.add(comment.distinguished!!)
    if (comment.stickied) flags.add("sticky")
    if (comment.collapsed) flags.add("collapsed")
    if (comment.isBot) flags.add("bot")
    if (comment.orphan) flags.add("parent_missing")
    if (flags.isNotEmpty()) attrs.add("flags=\"${flags.joinToString(",")}\"")
    if (context) attrs.add("context_only=\"yes\"")
    if (comment.state != "ok") return "<comment ${attrs.joinToString(" ")} state=\"${comment.state}\"/>"
    var text = comment.text
    var quoteSpans: List<List<Int>> = comment.quoteSpans
    var updateSpans: List<List<Int>> = comment.updateSpans
    if (maxChars != null && maxChars != 0 && cpLen(text) > maxChars) {
        text = pyRStrip(cpSlice(text, 0, maxChars)) + " …"
        quoteSpans = quoteSpans.filter { it[0] < maxChars }.map { listOf(it[0], minOf(it[1], maxChars)) }
        updateSpans = updateSpans.filter { it[0] < maxChars }.map { listOf(it[0], minOf(it[1], maxChars)) }
    }
    val body = withSpans(text, quoteSpans, updateSpans)
    return "<comment ${attrs.joinToString(" ")}>\n$body\n</comment>"
}

fun encodeComments(snapshot: ThreadSnapshot, commentIds: List<String>, contextIds: List<String>): String {
    val parts = ArrayList<String>()
    if (contextIds.isNotEmpty()) {
        parts.add("<context note=\"Earlier comments in this branch, for context only. Do not extract from them.\">")
        for (cid in contextIds) {
            val comment = snapshot.comments[cid] ?: continue
            parts.add(encodeComment(snapshot, comment, context = true, maxChars = 700))
        }
        parts.add("</context>")
    }
    for (cid in commentIds) {
        val comment = snapshot.comments[cid] ?: continue
        parts.add(encodeComment(snapshot, comment))
    }
    return parts.joinToString("\n")
}

fun encodeContribution(c: Contribution): String {
    val bits = mutableListOf(
        "id=\"${attr(c.id)}\"", "author=\"${attr(c.authorKey)}\"", "kind=\"${c.kind}\"", "relation=\"${c.relation}\"",
        "target=\"${attr(c.target)}\"",
    )
    if (c.tone != "sincere") bits.add("tone=\"${c.tone}\"")
    if (c.evidenceType != "none") bits.add("evidence=\"${c.evidenceType}\"")
    if (!c.stance.isNullOrEmpty()) bits.add("stance=\"${attr(c.stance)}\"")
    if (!c.expertise.isNullOrEmpty()) bits.add("expertise=\"${attr(c.expertise)}\"")
    if (c.isUpdate) bits.add("update=\"yes\"")
    if (c.depth == 0 && c.commentId != "post") bits.add("top_level=\"yes\"")
    return "<c ${bits.joinToString(" ")}>${safeText(c.summary)}</c>"
}
