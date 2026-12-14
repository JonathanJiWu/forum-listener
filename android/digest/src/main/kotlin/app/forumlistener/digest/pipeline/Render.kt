package app.forumlistener.digest.pipeline

import app.forumlistener.digest.S
import app.forumlistener.digest.humanInt
import app.forumlistener.digest.pyRStrip
import app.forumlistener.digest.pySplit
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.AuthorRef
import app.forumlistener.digest.schema.Contribution
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.shortDate
import app.forumlistener.digest.speech.speakableUsername
import app.forumlistener.digest.spokenDate
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

// Render placeholders and generated text for reading, speech and Markdown (listener/pipeline/render.py).
//
// The writer never names people or invents quantities. It writes {{who:KEY}}, {{support:P3}}, {{count:P3}}
// and {{tally}}, and code renders them: as a linked username in the reading view, and as a speakable
// reference in audio.

val PLACEHOLDER_RE = Regex("\\{\\{[$S]*(who|support|count|tally)[$S]*(?::[$S]*([A-Za-z0-9_.\\-]+))?[$S]*\\}\\}")
private val VERDICT_WORDS = mapOf(
    "NTA" to "not the A-hole", "YTA" to "you're the A-hole", "ESH" to "everyone sucks here",
    "NAH" to "no A-holes here", "INFO" to "not enough info",
)

/**
 * How usernames are spoken: the speech package's [speakableUsername], as on the server (render.py imports
 * listener/tts/speech.py's speakable_username). Tests may put another function here. If it throws, the
 * simple [fallbackSpeakable] is used.
 */
object Speakable {
    @Volatile
    var username: (String) -> String? = ::speakableUsername
}

fun speakable(name: String): String? = try {
    Speakable.username(name)
} catch (e: Exception) {
    fallbackSpeakable(name) // never let naming break rendering
}

private val SEPARATORS_RE = Regex("[_\\-.]+")
private val CAMEL_RE = Regex("(?<=[a-z])(?=[A-Z])")
private val TRAILING_DIGITS_RE = Regex("\\p{Nd}{3,}$PY_END")
private val VOWEL_RE = Regex("[aeiouy]")

fun fallbackSpeakable(name: String): String? {
    var base = SEPARATORS_RE.replace(name, " ")
    base = CAMEL_RE.replace(base, " ")
    base = pyStrip(TRAILING_DIGITS_RE.replace(base, ""))
    val words = pySplit(base).filter { VOWEL_RE.containsMatchIn(pyLower(it)) }
    if (words.isEmpty() || words.size > 4) return null
    return words.joinToString(" ") { if (pyIsLower(it)) pyCapitalize(it) else it }
}

/** The first code point in lower case, the rest unchanged (text[0].lower() + text[1:]). */
private fun lowerFirst(text: String): String {
    if (text.isEmpty()) return text
    val first = text.codePointAt(0)
    return pyLower(String(Character.toChars(first))) + text.substring(Character.charCount(first))
}

fun descriptorFor(expertise: String?): String? {
    if (expertise.isNullOrEmpty()) return null
    val text = joinWords(pyStrip(expertise).trimEnd('.'))
    val low = pyLower(text)
    if (low.startsWith("says ")) return "a commenter who ${lowerFirst(text)}"
    if (low.startsWith("claims ") || low.startsWith("describes ")) return "a commenter who ${lowerFirst(text)}"
    if (low.startsWith("a ") || low.startsWith("an ")) return "a commenter who says they're $text"
    return if (pySplit(text).size <= 6) "a commenter who says they're $text" else null
}

// Only the person's own credential ("says they're a nurse"), never a relative's ("their cousin is a dentist").
private val ROLE_NOUN_RE = Regex("(?:they're|they are) (?:an? |the )?([a-z][a-z \\-]{2,30})$PY_END", setOf(RegexOption.IGNORE_CASE))

fun roleNoun(descriptor: String?): String? {
    if (descriptor.isNullOrEmpty()) return null
    val m = ROLE_NOUN_RE.find(descriptor) ?: return null
    val noun = pyStrip(m.groupValues[1])
    return if (pySplit(noun).size <= 3) noun else null
}

/** Tracks who has been mentioned so references stay consistent within one script. */
class SpeechState {
    val mentioned: MutableSet<String> = HashSet()
    var last: String? = null
}

internal fun JsonObject.str(key: String, default: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: default

private fun renderWho(key: String, doc: DigestDoc, mode: String, state: SpeechState?, cites: List<String>): String {
    val author = doc.authors[key] ?: return "a commenter"
    if (mode == "html" || mode == "markdown" || mode == "plain") {
        val label = when {
            key == "OP" -> "OP"
            author.username == "[deleted]" || author.username == "" -> "a deleted account"
            else -> "u/${author.username}"
        }
        if (mode == "plain") return label
        var url: String? = null
        for (cid in cites) {
            val src = doc.sources[cid]
            if (src != null && src.authorKey == key) {
                url = src.url
                break
            }
        }
        if (url.isNullOrEmpty()) url = author.url
        if (mode == "markdown") return if (!url.isNullOrEmpty()) "[$label]($url)" else label
        val title = if (key == "OP") "u/${author.username}" else ""
        val attrs = if (title.isNotEmpty()) " title=\"${htmlEscape(title)}\"" else ""
        return if (!url.isNullOrEmpty()) {
            "<a class=\"who\" href=\"${htmlEscape(url)}\"$attrs rel=\"noreferrer\" target=\"_blank\">${htmlEscape(label)}</a>"
        } else {
            "<span class=\"who\">${htmlEscape(label)}</span>"
        }
    }
    // speech
    val speech = state ?: SpeechState()
    val names = doc.options.str("names", "main")
    val first = key !in speech.mentioned
    val previousLast = speech.last
    speech.mentioned.add(key)
    speech.last = key
    if (key == "OP") return "the original poster"
    if (author.username == "[deleted]" || author.username == "") {
        return if (first) "a commenter whose account has since been deleted" else "that commenter"
    }
    val spoken = author.speakable
    val useName = !spoken.isNullOrEmpty() && (names == "always" || (names == "main" && author.main))
    if (useName) return if (first) "a commenter called $spoken" else spoken
    if (!first) {
        if (previousLast == key) return "the same commenter"
        val noun = roleNoun(author.descriptor)
        return if (!noun.isNullOrEmpty()) "the $noun from earlier" else "a commenter mentioned earlier"
    }
    return author.descriptor?.ifEmpty { null } ?: "one commenter"
}

private val SPACE_RUN_RE = Regex("[ \\t]{2,}")

/** mode: "html" (escaped, with links), "markdown", "plain" (u/name), or "speech". */
fun renderText(sentence: Sentence, doc: DigestDoc, mode: String = "plain", state: SpeechState? = null): String =
    render(sentence.text, sentence.cites, doc, mode, state)

fun renderText(text: String, doc: DigestDoc, mode: String = "plain", state: SpeechState? = null): String =
    render(text, emptyList(), doc, mode, state)

private fun render(text: String, cites: List<String>, doc: DigestDoc, mode: String, state: SpeechState?): String {
    val out = StringBuilder()
    var pos = 0
    for (m in PLACEHOLDER_RE.findAll(text)) {
        val before = text.substring(pos, m.range.first)
        out.append(if (mode == "html") htmlEscape(before) else before)
        val kind = m.groupValues[1]
        val arg = m.groups[2]?.value ?: ""
        var rendered: String
        when (kind) {
            "who" -> rendered = renderWho(arg, doc, mode, state, cites)
            "support", "count" -> {
                val ref = doc.positions[arg]
                val raw = if (ref != null) (if (kind == "support") ref.phrase else ref.countPhrase) else "some commenters"
                rendered = if (mode == "html") htmlEscape(raw) else raw
            }
            else -> { // tally
                val raw = renderTally(doc.verdictTally, speech = mode == "speech")
                rendered = if (mode == "html") htmlEscape(raw) else raw
            }
        }
        val prefix = pyRStrip(out.toString())
        val atStart = prefix.isEmpty() || prefix.endsWith(".") || prefix.endsWith("!") || prefix.endsWith("?") ||
            prefix.endsWith(":") || prefix.endsWith("\n") || prefix.endsWith(">")
        if (atStart && (kind != "who" || mode == "speech")) rendered = capitalize(rendered)
        out.append(rendered)
        pos = m.range.last + 1
    }
    val tail = text.substring(pos)
    out.append(if (mode == "html") htmlEscape(tail) else tail)
    return pyStrip(SPACE_RUN_RE.replace(out.toString(), " "))
}

private val TAG_LETTER_RE = Regex(">([a-z])")

private fun capitalize(text: String): String {
    if (text.startsWith("<")) {
        val m = TAG_LETTER_RE.find(text) ?: return text
        return text.substring(0, m.range.first) + ">" + pyUpper(m.groupValues[1]) + text.substring(m.range.last + 1)
    }
    if (text.isEmpty()) return text
    val first = text.codePointAt(0)
    return pyUpper(String(Character.toChars(first))) + text.substring(Character.charCount(first))
}

/**
 * The verdict tally as text ("NTA 12, YTA 3"), or spoken. As in Python, a tally whose counts are all zero
 * renders as "" in text and throws in speech (an IndexError there); real tallies always have a count.
 */
fun renderTally(tally: Map<String, Int>?, speech: Boolean = false): String {
    if (tally.isNullOrEmpty()) return "no clear verdicts"
    val items = tally.entries.sortedBy { -it.value }.filter { it.value != 0 }
    if (!speech) return items.joinToString(", ") { "${it.key} ${it.value}" }
    val parts = items.map { "${it.value} said ${VERDICT_WORDS[it.key] ?: it.key}" }
    if (parts.size == 1) return parts[0]
    if (parts.isEmpty()) throw IndexOutOfBoundsException("list index out of range")
    return parts.dropLast(1).joinToString(", ") + ", and " + parts.last()
}

// ------------------------------------------------------------------ generated text
class CoverageNumbers(
    val captured: Int,
    val reported: Int?,
    val analyzed: Int,
    val deleted: Int,
    val unexpanded: Int,
    val skipped: Int,
    val partial: Boolean,
    val mode: String,
    val injections: Int,
)

private fun JsonObject.intOr(key: String, default: Int): Int {
    val value = this[key] ?: return default
    return (value as? JsonPrimitive)?.intOrNull ?: (value as? JsonPrimitive)?.doubleOrNull?.toInt() ?: default
}

private fun JsonObject.intOrNullValue(key: String): Int? {
    val value: JsonElement = this[key] ?: return null
    if (value is JsonNull) return null
    return (value as? JsonPrimitive)?.intOrNull
}

fun coverageNumbers(doc: DigestDoc): CoverageNumbers {
    val cov = doc.coverage
    val captured = cov.intOr("captured", 0)
    return CoverageNumbers(
        captured = captured,
        reported = cov.intOrNullValue("reported"),
        analyzed = if ("analyzed" in cov) cov.intOr("analyzed", 0) else captured,
        deleted = cov.intOr("deleted", 0) + cov.intOr("removed", 0),
        unexpanded = cov.intOr("unexpanded_comments", 0),
        skipped = cov.intOr("skipped_budget", 0),
        partial = (cov["partial"] as? JsonPrimitive)?.booleanOrNull ?: false,
        mode = cov.str("mode", "full"),
        injections = cov.intOr("injections", 0),
    )
}

fun coverageNote(doc: DigestDoc): String {
    val n = coverageNumbers(doc)
    val parts = ArrayList<String>()
    var head = "Covers ${humanInt(n.captured)} comments"
    if (n.reported != null && n.reported != 0 && n.reported > n.captured) {
        head += " of about ${humanInt(n.reported)} that Reddit reports"
    }
    head += ", captured ${shortDate(doc.thread.capturedAt)}."
    parts.add(head)
    if (n.skipped != 0) parts.add("${humanInt(n.skipped)} lower-scored comments were left out by the comment budget.")
    if (n.unexpanded != 0) parts.add("About ${humanInt(n.unexpanded)} replies were not loaded.")
    if (n.deleted != 0) parts.add("${humanInt(n.deleted)} ${if (n.deleted == 1) "was" else "were"} deleted or removed.")
    if (n.mode == "visible") parts.add("Captured from the visible page only.")
    if (n.injections != 0) {
        val one = n.injections == 1
        parts.add(
            "${humanInt(n.injections)} ${if (one) "comment" else "comments"} that tried to give " +
                "instructions to AI summaries ${if (one) "was" else "were"} ignored.",
        )
    }
    return parts.joinToString(" ")
}

fun introSentences(doc: DigestDoc): List<String> {
    val t = doc.thread
    val n = coverageNumbers(doc)
    val kind = if (doc.engine == "heuristic") "an automatically generated" else "an AI-generated"
    val lines = ArrayList<String>()
    lines.add("This is $kind digest of a Reddit discussion on r/${t.subreddit}, captured on ${spokenDate(t.capturedAt)}.")
    val title = t.title.trimEnd('.', '?', '!', ' ')
    if (t.createdUtc.truthy()) {
        lines.add("The post, titled “$title,” went up on ${spokenDate(t.createdUtc)}.")
    } else {
        lines.add("The post is titled “$title.”")
    }
    var covered = "It covers ${n.captured} comments"
    if (n.reported != null && n.reported != 0 && n.reported > n.captured * 1.1) covered += " out of about ${n.reported}"
    covered += "."
    lines.add(covered)
    if (n.partial || n.skipped != 0) lines.add("Not every reply was included, so some parts of the discussion may be missing.")
    if (doc.contentNotes.isNotEmpty()) {
        val notes = doc.contentNotes.take(3).joinToString(", ")
        lines.add("A content note: this discussion involves $notes.")
    }
    if (t.locked) lines.add("The thread has been locked by its moderators.")
    return lines
}

fun outroSentences(doc: DigestDoc): List<String> {
    val how = if (doc.engine == "heuristic") "put together automatically" else "generated by AI"
    return listOf(
        "That's the digest.",
        "Remember that it was $how from a snapshot taken on ${spokenDate(doc.thread.capturedAt)}, " +
            "and that the most upvoted views are not necessarily correct.",
        "The full discussion, with every comment in context, is on Reddit.",
    )
}

// ------------------------------------------------------------------------ authors
fun buildAuthorRefs(doc: DigestDoc, snapshot: ThreadSnapshot, analysis: Analysis, mainLimit: Int = 5): MutableMap<String, AuthorRef> {
    val refs = LinkedHashMap<String, AuthorRef>()
    val expertise = HashMap<String, String>()
    for (c in analysis.contributions.values) {
        if (!c.expertise.isNullOrEmpty() && c.authorKey !in expertise) expertise[c.authorKey] = c.expertise!!
    }
    for ((key, info) in snapshot.authors) {
        refs[key] = AuthorRef(
            key = key, username = info.username, isOp = info.isOp,
            speakable = if (info.deleted) null else speakable(info.username),
            descriptor = descriptorFor(expertise[key]),
            url = if (!info.deleted) "https://www.reddit.com/user/${info.username}/" else null,
        )
    }
    val ranked = ArrayList<String>()
    for (p in analysis.participants) {
        if (p.authorKey != "OP" && ("most_active" in p.roles || "most_upvoted" in p.roles)) ranked.add(p.authorKey)
    }
    for (pos in analysis.positions.values.sortedBy { it.rank }) {
        if (!pos.selected) continue
        var best: Contribution? = null
        for (cid in pos.contributionIds) {
            val c = analysis.contributions[cid] ?: continue
            if (best == null || (c.score ?: 0) > (best.score ?: 0)) best = c
        }
        if (best != null && best.authorKey != "OP") ranked.add(best.authorKey)
    }
    var count = 0
    for (key in LinkedHashSet(ranked)) {
        val ref = refs[key] ?: continue
        if (!ref.speakable.isNullOrEmpty() && count < mainLimit) {
            ref.main = true
            count++
        }
    }
    return refs
}

// ----------------------------------------------------------------------- markdown
fun toMarkdown(doc: DigestDoc): String {
    val kind = if (doc.engine == "heuristic") "automatic digest (offline mode)" else "AI-generated digest"
    val lines = mutableListOf(
        "# ${doc.thread.title}", "",
        "*r/${doc.thread.subreddit} · ${doc.thread.url} · $kind · ${doc.coverageNote}*", "",
    )
    if (doc.tldr.isNotEmpty()) {
        lines += listOf("## TL;DR", "", doc.tldr.joinToString(" ") { renderText(it, doc, "markdown") }, "")
    }
    for (section in doc.sections) {
        if (section.hidden) continue
        var header = "## ${section.title}"
        if (!section.statsLine.isNullOrEmpty()) header += "  ·  ${section.statsLine}"
        lines += listOf(header, "")
        if (section.intro.isNotEmpty()) lines += listOf(section.intro.joinToString(" ") { renderText(it, doc, "markdown") }, "")
        for (point in section.points) {
            lines.add("- **[${point.kind.replace('_', ' ')}]** " + point.sentences.joinToString(" ") { renderText(it, doc, "markdown") })
            val quoteFrom = point.quoteFrom
            val src = if (!quoteFrom.isNullOrEmpty()) doc.sources[quoteFrom] else null
            if (src != null && !src.quote.isNullOrEmpty()) {
                val who = doc.authors[src.authorKey]?.username ?: "?"
                lines.add("  > “${src.quote}” — u/$who")
            }
            for (sub in point.subPoints) {
                lines.add("  - ↳ *${sub.relation}* " + sub.sentences.joinToString(" ") { renderText(it, doc, "markdown") })
            }
        }
        lines.add("")
    }
    val verification = doc.verification
    if (verification != null) lines += listOf("---", "*Verification: ${verification.summary}*", "")
    return pyRStrip(lines.joinToString("\n")) + "\n"
}

fun scriptToText(doc: DigestDoc): String {
    val script = doc.script ?: return ""
    val state = SpeechState()
    val lines = ArrayList<String>()
    for (chapter in script.chapters) {
        lines += listOf("## ${chapter.title}", "")
        for (segment in chapter.segments) {
            val speaker = if (segment.speaker == "narrator") "" else "[${segment.speaker}] "
            lines.add(speaker + segment.sentences.joinToString(" ") { renderText(it, doc, "speech", state) })
            lines.add("")
        }
    }
    return pyRStrip(lines.joinToString("\n")) + "\n"
}
