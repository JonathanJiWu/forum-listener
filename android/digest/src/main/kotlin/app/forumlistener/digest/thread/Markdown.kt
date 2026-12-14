package app.forumlistener.digest.thread

import app.forumlistener.digest.S
import app.forumlistener.digest.W
import app.forumlistener.digest.WB
import app.forumlistener.digest.cpLen
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.isPySpace
import app.forumlistener.digest.pyLStrip
import app.forumlistener.digest.pyRStrip
import app.forumlistener.digest.pyStrip

// Reddit markdown → clean text with recorded spans (listener/reddit/markdown.py).
//
// The cleaned text is what prompts see and what quotes are verified against. It keeps lists and quotes,
// turns links into "[link: domain]", marks spoilers, and replaces code blocks and tables with short
// descriptions. Spans of ">" quotes (usually the parent's words), spoilers and "EDIT:"/"UPDATE:" sections
// are [start, end) code-point offsets into the text, as Python counts them.
//
// The regular expressions follow digest/README.md: [$S] for \s, [$W] for \w, \p{Nd} for \d, no ".", and
// re.IGNORECASE written out per letter (ci()). Two patterns with a repeated group (_HR_RE, _TABLE_SEP_RE)
// are written as code. A look-behind for a word character can't see a character outside the BMP on the
// JVM, so those matches are checked again in code (precededBy()).

/** A link found in markdown: its target, its domain, and its label (null when it had none). */
data class LinkRef(val url: String, val domain: String, val text: String? = null)

/** Markdown turned into plain text (CleanText in markdown.py). */
data class CleanText(
    val text: String,
    val quoteSpans: List<List<Int>> = emptyList(),
    val spoilerSpans: List<List<Int>> = emptyList(),
    val updateSpans: List<List<Int>> = emptyList(),
    val links: List<LinkRef> = emptyList(),
    val hasCode: Boolean = false,
    val hasTable: Boolean = false,
)

/**
 * A letter class for Python's re.IGNORECASE: the letter in both cases, plus the other characters Python
 * matches with it (İ and ı for i, ſ for s, the Kelvin sign for k).
 */
internal fun ci(word: String): String = buildString {
    for (c in word) {
        when (c.lowercaseChar()) {
            'i' -> append("[iIİı]")
            's' -> append("[sSſ]")
            'k' -> append("[kKK]")
            in 'a'..'z' -> append('[').append(c.lowercaseChar()).append(c.uppercaseChar()).append(']')
            else -> append(Regex.escape(c.toString()).let { if (c == ' ') " " else it })
        }
    }
}

// Patterns matched at the start of a line (matchAt(line, 0), as re.match does).
private val FENCE_RE = Regex("[$S]{0,3}(```|~~~)")
private val QUOTE_RE = Regex("[$S]{0,3}>(?!!)[$S]?")
private val HEADING_RE = Regex("[$S]{0,3}#{1,6}[$S]*")
private val BULLET_RE = Regex("([$S]*)([*+-]|\\p{Nd}{1,3}[.)])[$S]+")
private val UPDATE_RE = Regex(
    "[$S]*(?:\\*\\*|__)?[$S]*(?:" +
        listOf("edit", "update", "eta", "edited to add", "final update", "mini update", "small update")
            .joinToString("|") { ci(it) } +
        ")(?:[$S]*(?:\\p{Nd}+|#\\p{Nd}+|${ci("again")}|[ivxIVXİı]+))?(?:[$S]*\\([^)\\n]{0,40}\\))?" +
        "[$S]*(?:\\*\\*|__)?[$S]*[:\\-–—]",
)

// Inline patterns.
private val LINK_RE = Regex("(?<!!)\\[([^\\]\\n]*)\\]\\([$S]*<?([^)$S>]+)>?(?:[$S]+\"[^\"]*\")?[$S]*\\)")
private val IMAGE_RE = Regex("!\\[([^\\]\\n]*)\\]\\([$S]*([^)$S]+)[$S]*\\)")
private val BARE_URL_RE =
    Regex("(?<![$W/(\\[])(${ci("http")}${ci("s")}?://[^$S<>()\\[\\]]+[^$S<>()\\[\\].,;:!?'\"])")
private val SPOILER_RE = Regex(">!((?s:.)+?)!<")
private val CODE_SPAN_RE = Regex("`([^`\\n]+)`")
private val STRONG_RE = Regex("(\\*\\*|__)(?=[^$S])([^\\n]+?)(?<=[^$S])\\1")
private val EM_STAR_RE = Regex("(?<![$W*])\\*(?=[^$S])([^*\\n]+?)(?<=[^$S])\\*(?![$W*])")
private val EM_UNDERSCORE_RE = Regex("(?<![$W])_(?=[^$S])([^_\\n]+?)(?<=[^$S])_(?![$W])")
private val STRIKE_RE = Regex("~~(?=[^$S])([^\\n]+?)(?<=[^$S])~~")
private val SUPER_GROUP_RE = Regex("\\^\\(([^)]*)\\)")
private val SUPER_RE = Regex("\\^([^$S])")

private const val ZERO_WIDTH = "​‌‍﻿"

/** Python's \w for one code point. */
internal fun isWordCodePoint(cp: Int): Boolean = cp == '_'.code || Character.isLetter(cp) ||
    when (Character.getType(cp).toByte()) {
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }

/** Whether the code point before [index] matches [test] (false at the start of the text). */
private inline fun precededBy(text: String, index: Int, test: (Int) -> Boolean): Boolean =
    index > 0 && test(text.codePointBefore(index))

/**
 * re.sub() with a look-behind that the JVM may get wrong before a character outside the BMP: a match that
 * [accept] refuses is skipped and the search goes on from the next character, as Python's would.
 */
private inline fun Regex.pySub(text: String, accept: (MatchResult) -> Boolean, transform: (MatchResult) -> String): String {
    var match = find(text) ?: return text
    val out = StringBuilder(text.length)
    var last = 0
    while (true) {
        val next: Int
        if (accept(match)) {
            out.append(text, last, match.range.first).append(transform(match))
            last = match.range.last + 1
            next = last
        } else {
            next = match.range.first + 1
        }
        if (next > text.length) break
        match = find(text, next) ?: break
    }
    return out.append(text, last, text.length).toString()
}

private class Builder {
    val parts = StringBuilder()
    /** The length so far in code points. */
    var length = 0
    val spoilers = ArrayList<List<Int>>()

    fun add(text: String) {
        parts.append(text)
        length += cpLen(text)
    }
}

private fun inline(source: String, links: MutableList<LinkRef>, spoilers: MutableList<List<Int>>, base: Int): String {
    var text = source.replace("\\*", "\u0001").replace("\\_", "\u0002").replace("\\~", "\u0003").replace("\\^", "\u0004")
    text = text.replace("\\>", ">").replace("\\#", "#").replace("\\[", "[").replace("\\]", "]")

    text = IMAGE_RE.replace(text) { m ->
        val alt = pyStrip(m.groupValues[1])
        val target = m.groupValues[2]
        when {
            target.startsWith("emote|") -> ""
            target.startsWith("giphy|") || pyLower(alt) == "gif" -> "[gif]"
            else -> "[image]"
        }
    }
    text = LINK_RE.replace(text) { m ->
        val label = pyStrip(m.groupValues[1])
        val url = pyStrip(m.groupValues[2])
        if (url.startsWith("/r/") || url.startsWith("/u/")) {
            label.ifEmpty { url.trimStart('/') }
        } else {
            val domain = domainOf(url)
            links.add(LinkRef(url = url, domain = domain, text = label.ifEmpty { null }))
            if (label.isEmpty() || label.trimEnd('/') == url.trimEnd('/') || label.startsWith("http")) {
                "[link: $domain]"
            } else {
                "$label [link: $domain]"
            }
        }
    }
    text = BARE_URL_RE.pySub(text, accept = { m ->
        !precededBy(text, m.range.first) { isWordCodePoint(it) || it == '/'.code || it == '('.code || it == '['.code }
    }) { m ->
        val url = m.groupValues[1]
        val domain = domainOf(url)
        links.add(LinkRef(url = url, domain = domain))
        "[link: $domain]"
    }
    text = CODE_SPAN_RE.replace(text) { it.groupValues[1] }
    text = STRONG_RE.replace(text) { it.groupValues[2] }
    text = EM_STAR_RE.pySub(text, accept = { m ->
        !precededBy(text, m.range.first) { isWordCodePoint(it) || it == '*'.code }
    }) { it.groupValues[1] }
    text = EM_UNDERSCORE_RE.pySub(text, accept = { m -> !precededBy(text, m.range.first, ::isWordCodePoint) }) {
        it.groupValues[1]
    }
    text = STRIKE_RE.replace(text) { "[struck out: ${it.groupValues[1]}]" }
    text = SUPER_GROUP_RE.replace(text) { it.groupValues[1] }
    text = SUPER_RE.replace(text) { it.groupValues[1] }
    text = text.replace('\u0001', '*').replace('\u0002', '_').replace('\u0003', '~').replace('\u0004', '^')

    // Spoilers last, so offsets are final.
    val out = StringBuilder(text.length)
    var pos = 0
    var length = 0
    for (m in SPOILER_RE.findAll(text)) {
        val before = text.substring(pos, m.range.first)
        out.append(before)
        length += cpLen(before)
        val inner = pyStrip(m.groupValues[1])
        val innerLength = cpLen(inner)
        spoilers.add(listOf(base + length, base + length + innerLength))
        out.append(inner)
        length += innerLength
        pos = m.range.last + 1
    }
    return out.append(text, pos, text.length).toString()
}

/**
 * markdown.py's clean_markdown(): the text, the code-point spans of quotes, spoilers and updates, and the links.
 *
 * @throws IllegalArgumentException where Python raises (see [htmlUnescape]).
 */
fun cleanMarkdown(source: String?): CleanText {
    if (source.isNullOrEmpty()) return CleanText(text = "")
    var raw = htmlUnescape(source).filterNot { it in ZERO_WIDTH }.replace("\r\n", "\n").replace("\r", "\n")
    raw = raw.replace("&#x200B;", "").replace(' ', ' ')
    val lines = raw.split("\n")

    val builder = Builder()
    val links = ArrayList<LinkRef>()
    val quotes = ArrayList<List<Int>>()
    val updates = ArrayList<Int>()
    var hasCode = false
    var hasTable = false

    fun emitBlock(blockLines: List<String>, quote: Boolean) {
        if (builder.length > 0) builder.add("\n\n")
        val start = builder.length
        val rendered = ArrayList<String>(blockLines.size)
        for (line in blockLines) {
            val bullet = BULLET_RE.matchAt(line, 0)
            val ln = if (bullet != null && !isHorizontalRule(line)) {
                val marker = bullet.groupValues[2]
                val indent = "  ".repeat(minOf(cpLen(bullet.groupValues[1].replace("\t", "    ")) / 2, 3))
                val prefix = if (marker in "*+-") "$indent- " else "$indent${marker.trimEnd(')', '.')}. "
                prefix + line.substring(bullet.range.last + 1)
            } else {
                pyStrip(HEADING_RE.matchAt(line, 0)?.let { line.substring(it.range.last + 1) } ?: line)
            }
            rendered.add(pyRStrip(ln))
        }
        val cleaned = inline(joinLines(rendered), links, builder.spoilers, start)
        builder.add(cleaned)
        if (quote && pyStrip(cleaned).isNotEmpty()) quotes.add(listOf(start, builder.length))
    }

    val paragraph = ArrayList<String>()

    fun flushParagraph() {
        if (paragraph.any { pyStrip(it).isNotEmpty() }) {
            val update = paragraph.indexOfFirst { UPDATE_RE.matchAt(it, 0) != null }
            if (update >= 0) {
                // Split so the update marker starts its own paragraph.
                if (update > 0) emitBlock(paragraph.subList(0, update), quote = false)
                updates.add(builder.length + if (builder.length > 0) 2 else 0)
                emitBlock(paragraph.subList(update, paragraph.size), quote = false)
            } else {
                emitBlock(paragraph, quote = false)
            }
        }
        paragraph.clear()
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val fence = FENCE_RE.matchAt(line, 0)
        if (fence != null) {
            flushParagraph()
            val marker = fence.groupValues[1]
            val body = ArrayList<String>()
            i++
            while (i < lines.size && !pyStrip(lines[i]).startsWith(marker)) {
                body.add(lines[i])
                i++
            }
            i++
            hasCode = true
            if (builder.length > 0) builder.add("\n\n")
            builder.add(describeCode(body))
            continue
        }
        if ((line.startsWith("    ") || line.startsWith("\t")) && paragraph.isEmpty() && pyStrip(line).isNotEmpty() &&
            BULLET_RE.matchAt(line, 0) == null
        ) {
            val body = ArrayList<String>()
            while (i < lines.size &&
                (lines[i].startsWith("    ") || lines[i].startsWith("\t") || pyStrip(lines[i]).isEmpty())
            ) {
                body.add(if (lines[i].startsWith("    ")) lines[i].substring(4) else lines[i].trimStart('\t'))
                i++
            }
            while (body.isNotEmpty() && pyStrip(body.last()).isEmpty()) body.removeAt(body.size - 1)
            hasCode = true
            if (builder.length > 0) builder.add("\n\n")
            builder.add(describeCode(body))
            continue
        }
        if ('|' in line && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
            flushParagraph()
            val header = pyStrip(line).trim('|').split("|").map(::pyStrip)
            var rows = 0
            i += 2
            while (i < lines.size && '|' in lines[i] && pyStrip(lines[i]).isNotEmpty()) {
                rows++
                i++
            }
            hasTable = true
            if (builder.length > 0) builder.add("\n\n")
            val cols = header.filter { it.isNotEmpty() }.joinToString(", ") { inline(it, links, ArrayList(), 0) }
            builder.add(if (cols.isNotEmpty()) "[table with $rows rows; columns: $cols]" else "[table with $rows rows]")
            continue
        }
        if (QUOTE_RE.matchAt(line, 0) != null) {
            flushParagraph()
            val block = ArrayList<String>()
            while (i < lines.size && QUOTE_RE.matchAt(lines[i], 0) != null) {
                var stripped = lines[i]
                while (true) {
                    val marker = QUOTE_RE.matchAt(stripped, 0) ?: break
                    stripped = stripped.substring(marker.range.last + 1)
                }
                block.add(stripped)
                i++
            }
            // A quote split by "> " blank lines stays one quote.
            emitBlock(block, quote = true)
            continue
        }
        if (isHorizontalRule(line) || pyStrip(line).isEmpty()) {
            flushParagraph()
            i++
            continue
        }
        paragraph.add(line)
        i++
    }
    flushParagraph()

    val trimmed = pyRStrip(builder.parts.toString())
    val limit = cpLen(trimmed)
    fun clamp(spans: List<List<Int>>): List<List<Int>> = spans.filter { it[0] < limit }.map { listOf(it[0], minOf(it[1], limit)) }
    val sortedUpdates = updates.sorted()
    val updateSpans = ArrayList<List<Int>>()
    for ((n, start) in sortedUpdates.withIndex()) {
        val end = if (n + 1 < updates.size) sortedUpdates[n + 1] else limit
        if (start < limit) updateSpans.add(listOf(start, end))
    }
    return CleanText(
        text = trimmed,
        quoteSpans = clamp(quotes),
        spoilerSpans = clamp(builder.spoilers),
        updateSpans = trimSpans(trimmed, updateSpans),
        links = links,
        hasCode = hasCode,
        hasTable = hasTable,
    )
}

/** _HR_RE: up to three spaces, then three or more of the same -, * or _ (spaces between them allowed). */
private fun isHorizontalRule(line: String): Boolean {
    var i = 0
    while (i < line.length && isPySpace(line[i])) i++
    if (i > 3 || i >= line.length) return false
    val marker = line[i]
    if (marker != '-' && marker != '*' && marker != '_') return false
    var count = 0
    for (j in i + 1 until line.length) {
        val c = line[j]
        if (c == marker) count++ else if (!isPySpace(c)) return false
    }
    return count >= 2
}

/** _TABLE_SEP_RE: a row of two or more |-separated cells of dashes ("|---|:-:|"). */
private fun isTableSeparator(line: String): Boolean {
    var i = 0
    fun spaces() {
        while (i < line.length && isPySpace(line[i])) i++
    }
    fun cell(): Boolean {
        spaces()
        if (i < line.length && line[i] == ':') i++
        var dashes = 0
        while (i < line.length && line[i] == '-') {
            i++
            dashes++
        }
        if (dashes < 2) return false
        if (i < line.length && line[i] == ':') i++
        spaces()
        return true
    }
    spaces()
    if (i < line.length && line[i] == '|') i++
    if (!cell()) return false
    var cells = 1
    while (i < line.length && line[i] == '|') {
        val bar = i
        i++
        if (cell()) {
            cells++
        } else {
            i = bar
            break
        }
    }
    if (cells < 2) return false
    if (i < line.length && line[i] == '|') i++
    spaces()
    return i == line.length
}

private fun trimSpans(text: String, spans: List<List<Int>>): List<List<Int>> {
    val cps = text.codePoints().toArray()
    fun isSpaceAt(index: Int): Boolean {
        if (index >= cps.size) throw PyCrash("IndexError", "string index out of range")
        val cp = cps[index]
        return cp <= 0xffff && isPySpace(cp.toChar())
    }
    val out = ArrayList<List<Int>>()
    for (span in spans) {
        var s = span[0]
        var e = span[1]
        while (s < e && isSpaceAt(s)) s++
        while (e > s && isSpaceAt(e - 1)) e--
        if (e > s) out.add(listOf(s, e))
    }
    return out
}

private fun joinLines(lines: List<String>): String {
    val out = ArrayList<String>()
    for (ln in lines) {
        val stripped = pyStrip(ln)
        if (stripped.isEmpty()) {
            if (out.isNotEmpty() && out.last() != "\n") out.add("\n")
            continue
        }
        if (out.isEmpty() || out.last() == "\n") {
            out.add(if (!ln.startsWith(" ") || BULLET_RE.matchAt(stripped, 0) == null) stripped else ln)
        } else if (BULLET_RE.matchAt(stripped, 0) != null || pyLStrip(ln).startsWith("- ")) {
            out.add("\n" + ln)
        } else {
            out.add(" $stripped")
        }
    }
    return pyStrip(out.joinToString(""))
}

private fun describeCode(body: List<String>): String {
    val nonblank = body.filter { pyStrip(it).isNotEmpty() }
    if (nonblank.isEmpty()) return "[code block]"
    var first = pyStrip(nonblank[0])
    if (cpLen(first) > 80) first = cpSlice(first, 0, 77) + "..."
    if (nonblank.size == 1) return "[code: $first]"
    return "[code block, ${nonblank.size} lines, starting: $first]"
}

/** markdown.py's strip_spans(): [text] without the given code-point spans (an author's own words). */
fun stripSpans(text: String, spans: List<List<Int>>): String {
    if (spans.isEmpty()) return text
    val sorted = spans.sortedWith(compareBy<List<Int>> { it[0] }.thenBy { it[1] })
    val out = StringBuilder()
    var pos = 0
    for (span in sorted) {
        if (span[0] > pos) out.append(cpSlice(text, pos, span[0]))
        pos = maxOf(pos, span[1])
    }
    return out.append(cpSlice(text, pos)).toString()
}

/** _BOT_FOOTER_RE.search(): "I'm a bot", "beep boop" and "this action was performed automatically". */
internal fun hasBotFooter(body: String): Boolean {
    var from = 0
    while (from <= body.length) {
        val m = BOT_FOOTER_RE.find(body, from) ?: return false
        // The \b before "i'm"/"beep": the JVM can't see a letter outside the BMP before it.
        val first = body[m.range.first]
        if (first == 't' || first == 'T' || !precededBy(body, m.range.first, ::isWordCodePoint)) return true
        from = m.range.first + 1
    }
    return false
}

private val BOT_FOOTER_RE = Regex(
    "$WB${ci("i")}(?:'${ci("m")}| ${ci("am")}) ${ci("a")} ${ci("bot")}$WB|$WB${ci("beep")},? ${ci("boop")}$WB|" +
        ci("this action was performed automatically"),
)
