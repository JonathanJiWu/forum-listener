package app.forumlistener.digest.thread

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.b32
import app.forumlistener.digest.iso
import app.forumlistener.digest.pyFloatRepr
import app.forumlistener.digest.sha256Hex
import app.forumlistener.digest.stableJson
import java.math.BigInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

// A capture bundle → ThreadSnapshot (listener/reddit/normalize.py).
//
// Comments from every listing and `morechildren` response are merged, deduplicated by id and re-threaded
// from `parent_id`. Depth is recomputed from the rebuilt tree, because "continue this thread" responses
// restart depth at 0.
//
// The code follows the Python step by step, in the same order, so that a capture with values of an
// unexpected type fails the same way (see PyValues.kt): a field pydantic refuses, a dict that is a list.
// Two things the Kotlin model can't hold are handled here: numbers past the range of Int (an error) and
// NaN or infinite floats, which are kept as null, as the server stores them (model_dump_json); the
// snapshot id is still the hash of the Python values.

private val DELETED_AUTHORS = setOf("[deleted]", "[removed]", "") // and None
private val DELETED_BODIES = setOf("[deleted]")
private val REMOVED_BODIES = setOf(
    "[removed]", "[ removed by reddit ]", "[removed by reddit]", "[ removed by moderator ]",
    "[removed by moderator]", "[ deleted by user ]", "[unavailable]",
)
private val DELETED_OR_REMOVED_BODIES = DELETED_BODIES + REMOVED_BODIES
private val KNOWN_BOTS = setOf(
    "automoderator", "remindmebot", "wikisummarizerbot", "sneakpeekbot", "repostsleuthbot", "savevideo", "stabbot",
    "vredditdownloader", "haikusbot", "b0trank", "converter-bot", "same_post_bot", "metric_units", "nice-scores",
    "timezone_bot", "exclaim_bot",
)

private fun str(text: String): JsonPrimitive = JsonPrimitive(text)

/** normalize_bundle(): the snapshot of a capture bundle (it is checked with [coerceBundle] again first). */
fun normalizeBundle(bundle: JsonObject): ThreadSnapshot = python { normalize(bundle) }

/** author_keys(): stable pseudonymous keys ("A" + base32 hash), lengthened only where they would collide. */
fun authorKeys(usernames: Iterable<String>): Map<String, String> = python { keysFor(usernames) }

/** _is_bot(). */
internal fun isBot(author: String?, body: String?): Boolean {
    val name = pyLower(author ?: "")
    if (name in KNOWN_BOTS || (name.endsWith("bot") && name.codePointCount(0, name.length) > 4) || name.endsWith("_bot")) {
        return true
    }
    return hasBotFooter(body ?: "") && name != "" && name != "[deleted]"
}

/** b32() on text, which Python first encodes as UTF-8 (a lone surrogate can't be: UnicodeEncodeError). */
private fun b32Of(text: String, length: Int): String {
    checkEncodable(text)
    return b32(text, length)
}

private fun checkEncodable(text: String) {
    var i = 0
    var position = 0
    while (i < text.length) {
        val c = text[i]
        if (Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
            i += 2
        } else if (Character.isSurrogate(c)) {
            throw PyCrash(
                "UnicodeEncodeError",
                "'utf-8' codec can't encode character '\\u${Integer.toHexString(c.code)}' in position $position: " +
                    "surrogates not allowed",
            )
        } else {
            i++
        }
        position++
    }
}

private fun keysFor(usernames: Iterable<String>): Map<String, String> {
    val names = usernames.toSortedSet(PY_STRING_ORDER).toList()
    val keys = LinkedHashMap<String, String>()
    val used = HashSet<String>()
    var length = 4
    var pending = names
    while (pending.isNotEmpty() && length <= 16) {
        val candidate = LinkedHashMap<String, String>()
        for (name in pending) candidate[name] = "A" + b32Of(pyLower(name), length)
        val counts = HashMap<String, Int>()
        for (key in candidate.values) counts[key] = (counts[key] ?: 0) + 1
        val next = ArrayList<String>()
        for ((name, key) in candidate) {
            if (counts[key] == 1 && key !in used) {
                keys[name] = key
                used.add(key)
            } else {
                next.add(name)
            }
        }
        pending = next
        length++
    }
    for (name in pending) keys[name] = "A" + b32Of(name, 24) // names that differ only in case
    return keys
}

/** author_keys() called with the raw author values: sorted(set(...)) and .lower() fail on non-str values. */
private fun keysForValues(usernames: List<JsonElement?>): Map<String, String> {
    val distinct = ArrayList<JsonElement?>()
    for (u in usernames) if (distinct.none { pyEquals(it, u) }) distinct.add(u)
    val other = distinct.filter { !isStr(it) }
    if (other.isNotEmpty()) {
        if (other.size < distinct.size) {
            throw PyCrash("TypeError", "'<' not supported between instances of '${typeName(other[0])}' and 'str'")
        }
        val first = other.minByOrNull { numberValue(it) }
        throw PyCrash("AttributeError", "'${typeName(first)}' object has no attribute 'lower'")
    }
    return keysFor(distinct.map(::strContent))
}

private fun numberValue(value: JsonElement?): Double = when (pyType(value)) {
    PyType.BOOL -> if (truthy(value)) 1.0 else 0.0
    PyType.INT -> pyInt(value).toDouble()
    PyType.FLOAT -> pyFloat(value)
    else -> 0.0
}

/** `a == b` for hashable JSON values (1 == 1.0 == True, as in Python). */
private fun pyEquals(a: JsonElement?, b: JsonElement?): Boolean {
    val ta = pyType(a)
    val tb = pyType(b)
    if (ta == PyType.STR || tb == PyType.STR) return ta == tb && strContent(a) == strContent(b)
    if (ta == PyType.NONE || tb == PyType.NONE) return ta == tb
    if (ta == PyType.FLOAT || tb == PyType.FLOAT) return numberValue(a) == numberValue(b)
    return (if (ta == PyType.BOOL) BigInteger.valueOf(numberValue(a).toLong()) else pyInt(a)) ==
        (if (tb == PyType.BOOL) BigInteger.valueOf(numberValue(b).toLong()) else pyInt(b))
}

/** _strip_prefix(): ("t1", "abc") for "t1_abc"; the kind is null for anything else. */
private fun stripPrefix(fullname: JsonElement?): Pair<String?, String?> {
    if (!truthy(fullname)) return null to null
    if (pyContains(fullname, "_")) {
        when (pyType(fullname)) {
            PyType.STR -> {
                val text = strContent(fullname)
                if (text.startsWith("t1_") || text.startsWith("t3_")) return text.substring(0, 2) to text.substring(3)
            }
            PyType.DICT -> throw PyCrash("KeyError", "slice(None, 3, None)")
            else -> {}
        }
    }
    return null to (if (isStr(fullname)) strContent(fullname) else null)
}

/** int → Int for the Kotlin model, which can't hold Python's larger ints. */
private fun BigInteger.toModelInt(): Int {
    if (bitLength() > 31) throw PyCrash("OverflowError", "the number $this is too large")
    return toInt()
}

private fun Long.toModelInt(): Int = BigInteger.valueOf(this).toModelInt()

/** The value a JSON float field holds in the Kotlin model: NaN and infinities are stored as null. */
private fun finite(value: Double?): Double? = value?.takeIf { it.isFinite() }

/** clean_markdown() of a post body that may not be a str. */
private fun cleanMarkdownOf(value: JsonElement): CleanText {
    if (isStr(value)) return cleanMarkdown(strContent(value))
    // html.unescape() tests for "&" in it, and .translate() then fails.
    if (pyContains(value, "&")) throw PyCrash("TypeError", "expected string or bytes-like object, got '${typeName(value)}'")
    throw PyCrash("AttributeError", "'${typeName(value)}' object has no attribute 'translate'")
}

/** domain_of() of a link post's url that may not be a str. */
private fun domainOfValue(value: JsonElement): String {
    if (isStr(value)) return domainOf(strContent(value))
    if (pyType(value) == PyType.LIST || pyType(value) == PyType.DICT) {
        throw PyCrash("TypeError", "can only concatenate str (not \"${typeName(value)}\") to str")
    }
    throw PyCrash("TypeError", "argument of type '${typeName(value)}' is not iterable")
}

private fun lowerOf(value: JsonElement): String {
    if (!isStr(value)) throw PyCrash("AttributeError", "'${typeName(value)}' object has no attribute 'lower'")
    return pyLower(strContent(value))
}

private fun links(clean: CleanText): MutableList<Link> =
    clean.links.mapTo(ArrayList()) { Link(url = it.url, domain = it.domain, text = it.text) }

/** The post, and its float fields as Python holds them (NaN and infinities included) for the content hash. */
private class PostRead(val post: Post, val createdUtc: Double?, val edited: Double?, val upvoteRatio: Double?)

/** _post_from(). */
private fun postFrom(data: JsonElement?): PostRead {
    val crossposts = pyGet(data, "crosspost_parent_list")
    val crosspost = if (truthy(crossposts)) pyFirst(crossposts!!) else null
    var bodyMd: JsonElement = pyOrElse(pyGet(data, "selftext"), str(""))!!
    if (!truthy(bodyMd) && crosspost is JsonObject) bodyMd = pyOrElse(crosspost["selftext"], str(""))!!
    val clean = cleanMarkdownOf(bodyMd)
    val urlMissing = !truthy(pyGet(data, "url"))
    val isSelf = (data as JsonObject)["is_self"]?.let(::truthy) ?: urlMissing
    val url = pyOrElse(pyGet(data, "url_overridden_by_dest"), pyGet(data, "url"))
    val media = when {
        truthy(pyGet(data, "is_gallery")) -> "gallery"
        truthy(pyGet(data, "is_video")) -> "video"
        pyEqStr(pyGet(data, "post_hint"), "image") -> "image"
        truthy(pyGet(data, "poll_data")) -> "poll"
        else -> null
    }
    val permalink = pyOrElse(pyGet(data, "permalink"), str("/comments/${pyStr(pyGet(data, "id"))}/"))

    // Post(...): the arguments in order, then pydantic's checks.
    val id = pyStr(pyGet(data, "id"))
    val subreddit = pyOrElse(pyGet(data, "subreddit"), str("unknown"))
    val title = pyStripValue(pyOrElse(pyGet(data, "title"), str(""))).ifEmpty { "(untitled)" }
    val author = pyOrElse(pyGet(data, "author"), str("[deleted]"))
    val urlArg = if (isSelf) null else url
    val domainArg = if (isSelf) {
        null
    } else {
        val domain = pyGet(data, "domain")
        if (truthy(domain)) domain else if (truthy(url)) str(domainOfValue(url!!)) else null
    }
    val linkSummary = pyGet(data, "fixture_link_summary")
    val flair = pyGet(data, "link_flair_text")
    val createdRaw = pyGet(data, "created_utc")
    val edited = pyEdited(pyGet(data, "edited"))
    val score = pyScore(pyGet(data, "score"))
    val upvoteRaw = pyGet(data, "upvote_ratio")
    val numComments = pyScore(pyGet(data, "num_comments"))
    val nsfw = truthy(pyGet(data, "over_18"))
    val spoiler = truthy(pyGet(data, "spoiler"))
    val locked = truthy(pyGet(data, "locked"))
    val archived = truthy(pyGet(data, "archived"))

    val check = Validator("Post")
    val subredditText = check.requiredStr("subreddit", subreddit)
    val authorText = check.requiredStr("author", author)
    val urlText = check.str("url", urlArg)
    val domainText = check.str("domain", domainArg)
    val linkSummaryText = check.str("link_summary", linkSummary)
    val permalinkText = check.requiredStr("permalink", permalink)
    val flairText = check.str("flair", flair)
    val createdUtc = check.float("created_utc", createdRaw)
    val upvoteRatio = check.float("upvote_ratio", upvoteRaw)
    check.check()

    val post = Post(
        id = id,
        subreddit = subredditText,
        title = title,
        author = authorText,
        bodyMd = strContent(bodyMd),
        text = clean.text,
        quoteSpans = clean.quoteSpans.toMutableList(),
        spoilerSpans = clean.spoilerSpans.toMutableList(),
        updateSpans = clean.updateSpans.toMutableList(),
        links = links(clean),
        url = urlText,
        domain = domainText,
        isSelf = isSelf,
        media = media,
        linkSummary = linkSummaryText,
        permalink = permalinkText,
        flair = flairText,
        createdUtc = finite(createdUtc),
        edited = finite(edited),
        score = score?.toModelInt(),
        upvoteRatio = finite(upvoteRatio),
        numComments = numComments?.toModelInt(),
        nsfw = nsfw,
        spoiler = spoiler,
        locked = locked,
        archived = archived,
    )
    return PostRead(post, createdUtc, edited, upvoteRatio)
}

/** `obj.get(key, default)`. */
private fun pyGetOr(obj: JsonElement?, key: String, default: JsonElement): JsonElement = pyGet(obj, key) ?: default

/** list(reversed(listing.get("data", {}).get("children", []) or [])). */
private fun reversedChildren(listing: JsonElement?): List<JsonElement> =
    pyReversed(pyOrElse(pyGetOr(pyGetOr(listing, "data", EMPTY_DICT), "children", EMPTY_LIST), EMPTY_LIST))

/** _things(): all things in a listing, depth first through `replies` (lazily, as the Python generator). */
private fun things(listing: JsonElement): Sequence<JsonObject> = sequence {
    val stack = ArrayList(reversedChildren(listing))
    while (stack.isNotEmpty()) {
        val thing = stack.removeAt(stack.size - 1)
        if (thing !is JsonObject) continue
        yield(thing)
        val data = pyOrElse(pyGet(thing, "data"), EMPTY_DICT)
        val replies = pyGet(data, "replies")
        if (replies is JsonObject) stack.addAll(reversedChildren(replies))
    }
}

/** next(c["data"] for c in pair[0]["data"]["children"] if c.get("kind") == "t3"[, default]). */
private fun t3Data(pair: JsonElement, default: JsonElement?): JsonElement? {
    val children = pyItem(pyItem((pair as JsonArray)[0], "data"), "children")
    for (c in pyIter(children)) {
        if (pyEqStr(pyGet(c, "kind"), "t3")) return pyItem(c, "data")
    }
    return default ?: throw PyCrash("StopIteration", "")
}

private data class StubKey(val parentId: String?, val kind: String, val children: List<String>)

internal fun normalize(raw: JsonObject): ThreadSnapshot {
    val bundle = coerce(raw, "file_import")
    val listings = bundle["listings"] as JsonArray
    val warnings = ArrayList<String>()

    val postRead = postFrom(t3Data(listings[0], null))
    val post = postRead.post
    val op = if (post.author in DELETED_AUTHORS) null else post.author

    val records = LinkedHashMap<String, JsonObject>()
    val order = HashMap<String, Int>()
    val stubsRaw = ArrayList<JsonElement>()
    val permalinkRoots = HashSet<String>()

    fun addThing(thing: JsonElement) {
        val kind = pyGet(thing, "kind")
        val data = pyOrElse(pyGet(thing, "data"), EMPTY_DICT)!!
        if (pyEqStr(kind, "t1")) {
            val cid = pyStr(pyOrElse(pyGet(data, "id"), str("")))
            if (cid.isEmpty()) return
            val prev = records[cid]
            if (prev == null) {
                records[cid] = data as JsonObject
                order[cid] = order.size
            } else {
                val prevBody = pyStripValue(pyOrElse(prev["body"], str("")))
                val newBody = pyStripValue(pyOrElse(pyGet(data, "body"), str("")))
                val merged = if (prevBody in DELETED_OR_REMOVED_BODIES && newBody !in DELETED_OR_REMOVED_BODIES) {
                    JsonObject(LinkedHashMap(data as JsonObject))
                } else {
                    val copy = LinkedHashMap(prev)
                    val score = pyGet(data, "score")
                    if (pyType(score) != PyType.NONE) copy["score"] = score!!
                    JsonObject(copy)
                }
                records[cid] = merged
            }
        } else if (pyEqStr(kind, "more")) {
            stubsRaw.add(data)
        }
    }

    for ((n, pair) in listings.withIndex()) {
        val pairPost = t3Data(pair, EMPTY_DICT)
        if (pyStr(pyGet(pairPost, "id")) != post.id) {
            warnings.add("Ignored listing $n: it belongs to a different post.")
            continue
        }
        var first = true
        for (thing in things((pair as JsonArray)[1])) {
            if (n > 0 && first && pyEqStr(thing["kind"], "t1")) permalinkRoots.add(pyStr(pyGet(pyItem(thing, "data"), "id")))
            first = false
            addThing(thing)
        }
    }
    for ((n, response) in pyIter(pyOrElse(bundle["more_children"], EMPTY_LIST)).withIndex()) {
        val json = pyOrElse(pyGet(pyOrElse(response, EMPTY_DICT), "json"), EMPTY_DICT)
        val things = pyGet(pyOrElse(pyGet(json, "data"), EMPTY_DICT), "things")
        if (pyType(things) == PyType.NONE) {
            val errors = pyGet(pyOrElse(pyGet(pyOrElse(response, EMPTY_DICT), "json"), EMPTY_DICT), "errors")
            warnings.add("morechildren response $n had no data${if (truthy(errors)) ": " + pyStr(errors) else ""}.")
            continue
        }
        for (thing in pyIter(things)) addThing(thing)
    }

    // Authors
    val usernames = ArrayList<JsonElement?>()
    for (d in records.values) {
        if (!pyInSet(d["author"], DELETED_AUTHORS, withNone = true)) usernames.add(d["author"])
    }
    val keys = HashMap(keysForValues(usernames.filter { op == null || !pyEqStr(it, op) }))
    if (op != null) keys[op] = "OP"

    val comments = LinkedHashMap<String, Comment>()
    for ((cid, data) in records) {
        val author = pyOrElse(data["author"], str("[deleted]"))!!
        val bodyMd = pyOrElse(data["body"], str(""))!!
        val bodyFlat = pyLower(pyStripValue(bodyMd))
        val state = when (bodyFlat) {
            in DELETED_BODIES -> "deleted"
            in REMOVED_BODIES -> "removed"
            else -> "ok"
        }
        val deletedAuthor = pyInSet(author, DELETED_AUTHORS, withNone = true)
        val key = if (deletedAuthor) {
            "D" + b32Of("deleted:$cid", 4)
        } else {
            val fallback = "A" + b32Of(lowerOf(author), 6)
            keys[strContent(author)] ?: fallback
        }
        val body = strContent(bodyMd)
        val clean = cleanMarkdown(if (state == "ok") body else "")
        val (parentKind, parent) = stripPrefix(data["parent_id"])
        // Comment(...): the arguments in order, then pydantic's checks.
        val score = pyScore(data["score"])
        val scoreHidden = truthy(data["score_hidden"])
        val createdRaw = data["created_utc"]
        val edited = pyEdited(data["edited"])
        val distinguishedRaw = data["distinguished"]
        val stickied = truthy(data["stickied"])
        val collapsed = truthy(data["collapsed"])
        val authorText = if (isStr(author)) strContent(author) else ""
        val isBotAuthor = isBot(authorText, body)
        val check = Validator("Comment")
        val authorChecked = check.requiredStr("author", author)
        val createdUtc = check.float("created_utc", createdRaw)
        val distinguished = check.str("distinguished", distinguishedRaw)
        val permalink = check.str("permalink", data["permalink"])
        check.check()
        comments[cid] = Comment(
            id = cid,
            parentId = if (parentKind == "t1") parent else null,
            author = authorChecked,
            authorKey = key,
            isOp = op != null && authorChecked == op,
            score = score?.toModelInt(),
            scoreHidden = scoreHidden,
            createdUtc = finite(createdUtc),
            edited = finite(edited),
            distinguished = distinguished,
            stickied = stickied,
            collapsed = collapsed,
            state = state,
            isBot = isBotAuthor,
            bodyMd = body,
            text = clean.text,
            quoteSpans = clean.quoteSpans.toMutableList(),
            spoilerSpans = clean.spoilerSpans.toMutableList(),
            updateSpans = clean.updateSpans.toMutableList(),
            links = links(clean),
            hasCode = clean.hasCode,
            permalink = permalink,
            order = order.getValue(cid),
        )
    }

    // Rebuild the tree.
    val roots = ArrayList<String>()
    var orphans = 0
    for (cid in comments.keys.sortedBy { comments.getValue(it).order }) {
        val comment = comments.getValue(cid)
        val parentId = comment.parentId
        if (!parentId.isNullOrEmpty() && parentId in comments && parentId != cid) {
            comments.getValue(parentId).children.add(cid)
        } else {
            if (!parentId.isNullOrEmpty()) {
                comment.orphan = true
                orphans++
                comment.parentId = null
            }
            roots.add(cid)
        }
    }
    // Guard against cycles, then recompute depth.
    val seen = HashSet<String>()
    val stack = ArrayList<Pair<String, Int>>()
    for (cid in roots.asReversed()) stack.add(cid to 0)
    while (stack.isNotEmpty()) {
        val (cid, depth) = stack.removeAt(stack.size - 1)
        if (!seen.add(cid)) continue
        val comment = comments.getValue(cid)
        comment.depth = depth
        for (child in comment.children.asReversed()) stack.add(child to depth + 1)
    }
    for (cid in comments.keys.filter { it !in seen }) { // cycle members: re-root them
        val comment = comments.getValue(cid)
        comment.parentId = null
        comment.orphan = true
        comment.depth = 0
        roots.add(cid)
        orphans++
    }
    if (orphans > 0) warnings.add("$orphans comment(s) arrived without their parent and were attached to the top level.")

    // Stubs that are still unexpanded.
    val stubs = ArrayList<MoreStub>()
    val seenStub = HashSet<StubKey>()
    for (data in stubsRaw) {
        val (parentKind, parent) = stripPrefix(pyGet(data, "parent_id"))
        val parentId = if (parentKind == "t1") parent else null
        val children = pyIter(pyOrElse(pyGet(data, "children"), EMPTY_LIST)).map(::pyStr)
        var count = pyScore(pyGet(data, "count")) ?: BigInteger.ZERO
        val kind: String
        val missing: List<String>
        if (children.isEmpty() && count.signum() == 0) {
            // "Continue this thread": resolved once the parent's own permalink was fetched.
            if (parentId == null || parentId in permalinkRoots || comments[parentId]?.children?.isNotEmpty() == true) continue
            kind = "continue"
            missing = emptyList()
        } else {
            kind = "more"
            missing = children.filter { it !in comments }
            if (missing.isEmpty()) continue
            val size = BigInteger.valueOf(missing.size.toLong())
            count = if (missing.size < children.size) size else count.max(size)
        }
        if (!seenStub.add(StubKey(parentId, kind, missing))) continue
        val depth = parentId?.let { comments[it] }?.let { it.depth + 1 } ?: 0
        stubs.add(MoreStub(parentId = parentId, kind = kind, count = count.toModelInt(), children = missing.toMutableList(), depth = depth))
    }
    for (item in pyIter(pyOrElse(bundle["unexpanded"], EMPTY_LIST))) {
        if (item !is JsonObject) continue
        val (parentKind, parent) = stripPrefix(item["parent_id"])
        val children = pyIter(pyOrElse(item["children"], EMPTY_LIST)).map(::pyStr).filter { it !in comments }
        val parentId = if (parentKind == "t1") parent else null
        val kind = if (children.isNotEmpty() || truthy(item["count"])) "more" else "continue"
        val key = StubKey(parentId, kind, children)
        if (key in seenStub || (kind == "more" && children.isEmpty() && !truthy(item["count"]))) continue
        seenStub.add(key)
        val count = pyScore(item["count"])?.takeIf { it.signum() != 0 } ?: BigInteger.valueOf(children.size.toLong())
        val depth = pyScore(item["depth"])?.takeIf { it.signum() != 0 } ?: BigInteger.ZERO
        stubs.add(MoreStub(parentId = parentId, kind = kind, count = count.toModelInt(), children = children.toMutableList(), depth = depth.toModelInt()))
    }

    // Authors table.
    val authors = LinkedHashMap<String, AuthorInfo>()
    val totals = HashMap<String, Long>()
    if (op != null) authors["OP"] = AuthorInfo(key = "OP", username = op, isOp = true)
    for (comment in comments.values.sortedBy { it.order }) {
        val info = authors.getOrPut(comment.authorKey) {
            AuthorInfo(key = comment.authorKey, username = comment.author, isOp = comment.isOp, deleted = comment.author in DELETED_AUTHORS)
        }
        info.commentIds.add(comment.id)
        totals[info.key] = (totals[info.key] ?: 0L) + (comment.score ?: 0)
        info.isBot = info.isBot || comment.isBot
        if (info.distinguished.isNullOrEmpty()) info.distinguished = comment.distinguished
    }
    for ((key, total) in totals) authors.getValue(key).totalScore = total.toModelInt()

    val stats = pyOrElse(bundle["stats"], EMPTY_DICT)
    val client = pyOrElse(bundle["client"], EMPTY_DICT)
    val mode = pyOrElse(pyGet(client, "mode"), str("full"))
    val unexpandedComments = stubs.filter { it.kind == "more" }.sumOf { it.count.toLong() }
    val continueThreads = stubs.count { it.kind == "continue" }
    val focus = bundle["focus_comment_id"]
    // Coverage(...): the arguments in order, then pydantic's checks.
    val budgetHit = truthy(pyGet(stats, "budget_hit"))
    val partial = pyEqStr(mode, "visible") || truthy(pyGet(stats, "budget_hit")) || unexpandedComments != 0L ||
        continueThreads != 0 || truthy(focus)
    val requests = pyScore(pyGet(stats, "requests"))
    val errors = pyIter(pyOrElse(pyGet(stats, "errors"), EMPTY_LIST)).map(::pyStr)
    val check = Validator("Coverage")
    val modeText = check.requiredStr("mode", mode)
    val focusId = check.str("focus_comment_id", focus)
    check.check()
    val coverage = Coverage(
        reported = post.numComments,
        captured = comments.size,
        withContent = comments.values.count { it.hasContent },
        deleted = comments.values.count { it.state == "deleted" },
        removed = comments.values.count { it.state == "removed" },
        bots = comments.values.count { it.isBot },
        unexpandedStubs = stubs.size,
        unexpandedComments = unexpandedComments.toModelInt(),
        continueThreads = continueThreads,
        orphans = orphans,
        budgetHit = budgetHit,
        mode = modeText,
        partial = partial,
        focusCommentId = focusId,
        requests = requests?.toModelInt(),
        errors = errors.toMutableList(),
    )
    if (modeText == "visible") {
        warnings.add("Captured from the visible page only; deeper replies and collapsed comments may be missing.")
    }

    val material = JsonObject(
        mapOf(
            "post" to postHashJson(postRead),
            "comments" to JsonArray(
                comments.values.sortedWith(compareBy(PY_STRING_ORDER) { it.id }).map {
                    JsonArray(listOf(str(it.id), JsonPrimitive(it.parentId), str(it.bodyMd), JsonPrimitive(it.score)))
                },
            ),
            "stubs" to JsonArray(stubs.map { DigestJson.encodeToJsonElement(MoreStub.serializer(), it) }),
            "focus" to (focus ?: JsonNull),
        ),
    )
    val stable = stableJson(material)
    checkEncodable(stable)
    val contentHash = sha256Hex(stable)

    val capturedAt = pyOrElse(bundle["captured_at"], null) ?: str(iso())
    val source = pyOrElse(bundle["source"], str("file_import"))
    val sort = bundle["sort"]
    val url = pyOrElse(bundle["url"], str("https://www.reddit.com${post.permalink}"))
    val snapshotCheck = Validator("ThreadSnapshot")
    val capturedAtText = snapshotCheck.requiredStr("captured_at", capturedAt)
    val sourceText = snapshotCheck.requiredStr("source", source)
    val sortText = snapshotCheck.str("sort", sort)
    val urlText = snapshotCheck.requiredStr("url", url)
    snapshotCheck.check()
    return ThreadSnapshot(
        id = "sn_" + contentHash.take(16),
        post = post,
        comments = comments,
        roots = roots,
        stubs = stubs,
        authors = authors,
        capturedAt = capturedAtText,
        source = sourceText,
        sort = sortText,
        url = urlText,
        coverage = coverage,
        warnings = warnings,
    )
}

/** post.model_dump(mode="json") as Python hashes it: NaN and infinite floats are written as NaN / Infinity. */
private fun postHashJson(read: PostRead): JsonObject {
    val json = LinkedHashMap(DigestJson.encodeToJsonElement(Post.serializer(), read.post) as JsonObject)
    fun keep(field: String, value: Double?) {
        if (value != null && !value.isFinite()) json[field] = JsonUnquotedLiteral(pyFloatRepr(value))
    }
    keep("created_utc", read.createdUtc)
    keep("edited", read.edited)
    keep("upvote_ratio", read.upvoteRatio)
    return JsonObject(json)
}
