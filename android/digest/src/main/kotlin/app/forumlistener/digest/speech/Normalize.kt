package app.forumlistener.digest.speech

import app.forumlistener.digest.S
import app.forumlistener.digest.W
import app.forumlistener.digest.WB
import app.forumlistener.digest.cpLen
import app.forumlistener.digest.ordinal
import app.forumlistener.digest.pyStrip
import java.math.BigInteger

// A port of listener/tts/speech.py's normalize_for_speech(): display text → text that a TTS front end reads
// naturally. Deterministic and rule-based. The output only contains letters, digits, whitespace and
// . , ! ? ; : ' " ( ) — … - + = so nothing is read out as "slash", "asterisk", "hash" or an emoji name.
//
// Every pattern is a Python pattern written for Java and ICU: [$W] is \w, [$S] is \s, \p{Nd} is \d, $WB is
// \b, and words that Python matches with re.IGNORECASE go through ci() (see PyCompat.kt). EOS is the "$"
// anchor (a literal dollar sign cannot be written in a Kotlin raw string next to a name).

private const val EOS = "\$"

/**
 * Rewrites [text] so a TTS engine reads it naturally.
 *
 * [lexicon] maps terms to spoken forms; it is merged over the default lexicon (listener/data/lexicon.json)
 * and applied as case-sensitive whole-word replacement. Its entries for "r/Name", "u/Name" or a bare name
 * also control how mentions are read.
 */
fun normalizeForSpeech(text: String, lexicon: Map<String, String>? = null): String {
    if (text.isEmpty() || pyStrip(text).isEmpty()) return ""
    val lex = mergedLexicon(lexicon)
    var t = unicodeCleanup(text)
    t = CODE_FENCE_RE.sub(t, " a code snippet ")
    t = MD_IMAGE_RE.replace(t) { pyStrip(it.groupValues[1]).ifEmpty { "an image" } }
    t = MD_LINK_RE.replace(t, ::mdLinkRepl)
    t = LINK_PLACEHOLDER_RE.replace(t) { m -> m.groups[1]?.value?.let(::linkPhrase) ?: "a link" }
    t = URL_RE.replace(t, ::urlRepl)
    t = EMAIL_RE.sub(t, "an email address")
    t = BARE_DOMAIN_RE.replace(t, ::bareDomainRepl)
    t = t.let { s -> SUBREDDIT_RE.replace(s) { subredditRepl(s, it, lex) } }
    t = t.let { s -> USER_RE.replace(s) { userRepl(s, it, lex) } }
    t = stripMarkdown(t)
    t = EMOTICON_RE.sub(t, " ")
    t = SARCASM_QUOTED_RE.sub(t, "")
    t = SARCASM_RE.sub(t, "")
    t = joinLines(t)
    t = applyLexicon(t, lex)
    t = expandAbbreviations(t)
    t = numbersAndSymbols(t)
    return finalCleanup(t)
}

// --- Unicode cleanup ----------------------------------------------------------------------

internal val CHAR_MAP: Map<Int, String?> = linkedMapOf(
    0x2018 to "'", 0x2019 to "'", 0x201A to "'", 0x201B to "'", 0x2032 to "'", 0x02BC to "'", 0x60 to "`",
    0x201C to "\"", 0x201D to "\"", 0x201E to "\"", 0x201F to "\"", 0x2033 to "\"", 0xAB to "\"", 0xBB to "\"",
    0x2039 to "'", 0x203A to "'",
    0x2010 to "-", 0x2011 to "-", 0x2012 to "-", 0x2212 to "-", 0xFE63 to "-", 0xFF0D to "-",
    0x2015 to "—", 0x2E3A to "—", 0x2E3B to "—",
    0xA0 to " ", 0x2007 to " ", 0x202F to " ", 0x2009 to " ", 0x200A to " ", 0x3000 to " ",
    0x2028 to "\n", 0x2029 to "\n", 0x09 to " ",
    0xAD to null, 0x200B to null, 0x200C to null, 0x200D to null, 0x2060 to null, 0xFEFF to null,
    0x2122 to null, 0xAE to null, 0xA9 to null, 0x2120 to null,
    0x2192 to " to ", 0x27F6 to " to ", 0x21D2 to " to ", 0x2794 to " to ", 0x279C to " to ", 0x2190 to " from ",
    0x2248 to " about ", 0x2265 to " at least ", 0x2264 to " at most ", 0xB1 to " plus or minus ",
    0xF7 to " divided by ", 0x2260 to " is not ", 0x221E to " infinity ", 0x2116 to " number ",
    0x2022 to "\n", 0x2023 to "\n", 0x25E6 to "\n", 0xB7 to ", ",
)

/** _FRACTIONS: (with a whole number, alone). */
internal val FRACTIONS: Map<String, Pair<String, String>> = linkedMapOf(
    "½" to ("a half" to "one half"), "⅓" to ("a third" to "one third"), "⅔" to ("two thirds" to "two thirds"),
    "¼" to ("a quarter" to "one quarter"), "¾" to ("three quarters" to "three quarters"),
    "⅛" to ("an eighth" to "one eighth"),
)
private val FRACTION_RE = pyRegex("""(\p{Nd})?[$S]?([½⅓⅔¼¾⅛])""")
private val DEGREES_RE = pyRegex("""[$S]?(?:°[$S]?([CF])$WB|℃|℉|°)""")
private val SQUARED_RE = pyRegex("""(?<=[$W])²""")
private val CUBED_RE = pyRegex("""(?<=[$W])³""")

private fun fractionRepl(m: MatchResult): String {
    val (article, plain) = FRACTIONS.getValue(m.groupValues[2])
    val whole = m.groups[1]?.value
    return if (!whole.isNullOrEmpty()) "$whole and $article" else " $plain"
}

private fun degreesRepl(m: MatchResult): String {
    val token = pyStrip(m.value)
    val unit = m.groups[1]?.value
    if (unit == "C" || token == "℃") return " degrees Celsius"
    if (unit == "F" || token == "℉") return " degrees Fahrenheit"
    return " degrees"
}

/**
 * Latin letters beyond Latin Extended-A (Vietnamese and the like) are spelled out letter by letter by
 * espeak, so they are reduced to their base letters.
 */
internal val LATIN_SPECIAL: Map<Int, String> = linkedMapOf(
    'ø'.code to "o", 'Ø'.code to "O", 'đ'.code to "d", 'Đ'.code to "D", 'ł'.code to "l", 'Ł'.code to "L",
    'ı'.code to "i", 'ß'.code to "ss", 'ƒ'.code to "f", 'ǝ'.code to "e", 'ə'.code to "e", 'ɛ'.code to "e",
    'ɔ'.code to "o",
)

/**
 * Keeps Latin (and lone Greek letters, read by name); drops scripts espeak spells out. Letters are told
 * apart by their Unicode name ("LATIN …", "GREEK …"), as Python's unicodedata.name() gives it.
 */
internal fun scriptFilter(text: String): String {
    val out = StringBuilder(text.length)
    var last: String? = null  // out[-1] in Python: the last piece appended, "" included
    val greekRun = ArrayList<Int>()
    fun add(piece: String) {
        out.append(piece)
        last = piece
    }
    fun flushGreek() {
        if (greekRun.size == 1) add(cpString(greekRun[0]))  // a lone symbol like π or α reads well as its name
        else if (greekRun.isNotEmpty()) add(" ")
        greekRun.clear()
    }
    forEachCodePoint(text) { cp ->
        if (cp < 0x180) {
            flushGreek()
            add(cpString(cp))
            return@forEachCodePoint
        }
        val cat = pyCategory(cp)
        when {
            cat[0] == 'L' -> {
                val name = Character.getName(cp) ?: ""
                when {
                    name.startsWith("LATIN") -> {
                        flushGreek()
                        add(LATIN_SPECIAL[cp] ?: buildString {
                            forEachCodePoint(nfkd(cpString(cp))) { if (it < 0x180) appendCodePoint(it) }
                        })
                    }
                    name.startsWith("GREEK") -> greekRun.add(cp)
                    else -> {
                        flushGreek()
                        add(" ")
                    }
                }
            }
            cat == "Nd" -> {
                flushGreek()
                add(Character.digit(cp, 10).coerceAtLeast(0).toString())
            }
            cat[0] == 'M' -> {
                // Combining marks: keep those on Latin letters (NFC composes them), drop the rest
                // (variation selectors, keycaps, marks of dropped scripts).
                val previous = last
                if (!previous.isNullOrEmpty()) {
                    val end = previous[previous.length - 1]
                    if (end.code < 0x80 && end.isLetter() && cp < 0x370) add(cpString(cp))
                }
            }
            cat == "So" || cat == "Sk" || cat == "Cf" || cat == "Co" || cat == "Cs" || cat == "Cn" -> flushGreek()
            else -> {
                flushGreek()
                add(cpString(cp))
            }
        }
    }
    flushGreek()
    return nfc(out.toString())
}

/** The first step of [normalizeForSpeech]: entities, typographic characters, fractions, degrees, NFKC, scripts. */
internal fun unicodeCleanup(input: String): String {
    var text = htmlUnescape(input)
    text = pyTranslate(text, CHAR_MAP)
    text = FRACTION_RE.replace(text, ::fractionRepl)
    text = SQUARED_RE.sub(text, " squared")
    text = CUBED_RE.sub(text, " cubed")
    text = DEGREES_RE.replace(text, ::degreesRepl)
    text = nfkc(text)
    text = pyTranslate(text, CHAR_MAP)  // NFKC can produce new curly quotes and dashes
    return scriptFilter(text)
}

// --- URLs, links and mentions -------------------------------------------------------------

internal const val URL_TRAILING = ".,;:!?'\"”’"
internal const val TLDS = "com|org|net|edu|gov|mil|io|co|uk|ca|au|de|fr|nl|eu|info|tv|ai|app|dev|gg|ly|xyz|it|es|ru|jp|in"

private val URL_RE = pyRegex(
    """(?:$WB(?:${ci("http")}${ci("s")}?|${ci("ftp")})://|$WB${ci("www")}\.)[^$S<>"\[\]\{\}|\\\^`]+""")
private val EMAIL_RE = pyRegex("""$WB[$W.+\-]+@[A-Za-z0-9\-]+(?:\.[A-Za-z0-9\-]+)+$WB""")
private val BARE_DOMAIN_RE = pyRegex(
    """(?<![$W@./\-])((?:[A-Za-z0-9](?:[A-Za-z0-9\-]{0,61}[A-Za-z0-9])?\.)+(?:$TLDS))$WB(/[^$S<>"']*)?""")
private val MD_IMAGE_RE = pyRegex("""!\[([^\]]*)\]\([$S]*<?([^)$S>]+)>?(?:[$S]+"[^"]*")?[$S]*\)""")
private val MD_LINK_RE = pyRegex("""\[([^\]]+)\]\([$S]*<?([^)$S>]+)>?(?:[$S]+"[^"]*")?[$S]*\)""")
private val LINK_PLACEHOLDER_RE = pyRegex("""\[[$S]*${ci("link")}[$S]*(?::[$S]*([^\]$S]+))?[$S]*\]""")
// "^[a-z][a-z0-9+.-]*://" with re.IGNORECASE: [a-z] also matches İ, ı, ſ and the Kelvin sign in Python.
private val SCHEME_RE = pyRegex("^[A-Za-zİıſK][A-Za-z0-9+.\\-İıſK]*://")

private fun hostOf(url: String): String {
    val rest = SCHEME_RE.sub(url, "")
    val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    return if (cut < 0) rest else rest.substring(0, cut)
}

private fun linkPhrase(url: String): String = "a link to ${spokenDomain(hostOf(url))}"

private fun urlRepl(m: MatchResult): String {
    var url = m.value
    var trail = ""
    while (url.isNotEmpty() && (url.last() in URL_TRAILING || url.last() == ')' || url.last() == ']')) {
        if (url.last() == ')' && url.count { it == '(' } >= url.count { it == ')' }) {
            break  // a balanced parenthesis belongs to the URL (Wikipedia style)
        }
        trail = url.last() + trail
        url = url.dropLast(1)
    }
    return linkPhrase(url) + trail
}

private fun mdLinkRepl(m: MatchResult): String {
    val label = pyStrip(m.groupValues[1])
    val url = m.groupValues[2]
    if (label.isEmpty() || URL_RE.matches(label) || label == url) return linkPhrase(url)
    return label
}

private fun bareDomainRepl(m: MatchResult): String {
    val path = m.groups[2]?.value
    if (!path.isNullOrEmpty() && cpLen(path) > 1) return linkPhrase(m.groupValues[1])
    return spokenDomain(m.groupValues[1]) + (path ?: "").trimEnd('/')
}

private val DETERMINERS = listOf(
    ci("the"), ci("a") + ci("n") + "?", ci("my"), ci("your"), ci("his"), ci("her"), ci("its"), ci("our"),
    ci("their"), ci("this"), ci("that"), ci("every"), ci("any"), ci("each"), ci("another"),
).joinToString("|", "(?:", ")")
private val SUBREDDIT_RE = pyRegex(
    """(?<det>$WB$DETERMINERS[$S]+)?(?<![$W/.])/?r/(?<name>[A-Za-z0-9][A-Za-z0-9_]{1,20})(?![$W/])""" +
        """(?<sub>[$S]+(?:${ci("subreddit")}|${ci("sub")})$WB)?""")
private val USER_RE = pyRegex(
    """(?<lead>$WB(?:$DETERMINERS[$S]+)?(?:${ci("user")}|${ci("redditor")}|${ci("commenter")}|${ci("poster")})[$S]+)?""" +
        """(?<![$W/.])/?u/(?<name>[A-Za-z0-9_\-]{2,30})(?![$W/\-])""")

private fun articleFor(word: String): String = if ("aeiou".contains(pyLower(firstCodePoint(word)))) "an" else "a"

private fun subredditRepl(text: String, m: MatchResult, lexicon: Map<String, String>): String {
    val spoken = speakableSubreddit(m.groups["name"]!!.value, lexicon)
    val det = m.groups["det"]?.value
    val suffix = m.groups["sub"]?.value ?: ""
    if (!det.isNullOrEmpty() && pyLower(pyStrip(det)) != "the") {
        var word = pyStrip(det)
        if (pyLower(word) == "a" || pyLower(word) == "an") {
            word = if (pyIsLower(word)) articleFor(spoken) else cap(articleFor(spoken))
        }
        return "$word $spoken$suffix"
    }
    val the = if ((!det.isNullOrEmpty() && det[0] == 'T') || atSentenceStart(text, m.range.first)) "The" else "the"
    return "$the $spoken${suffix.ifEmpty { " subreddit" }}"
}

private fun userRepl(text: String, m: MatchResult, lexicon: Map<String, String>): String {
    val name = m.groups["name"]!!.value
    val spoken = lookupName(name, lexicon, "u") ?: speakableUsername(name)
    if (spoken == null) {
        val phrase = "a commenter"
        return if (atSentenceStart(text, m.range.first)) cap(phrase) else phrase
    }
    return (m.groups["lead"]?.value ?: "") + spoken
}

// --- Markdown -------------------------------------------------------------------------------

// A fenced block starts and ends on its own line. An unclosed fence is left to the inline rules rather
// than swallowing the rest of the text.
private val CODE_FENCE_RE = pyRegex(
    """^[ \t]{0,3}(`{3,}|~{3,})[^\n`]*\n.*?^[ \t]{0,3}\1[ \t]*$EOS""",
    RegexOption.DOT_MATCHES_ALL, RegexOption.MULTILINE)
private val INLINE_CODE_RE = pyRegex("""`+([^`]*)`+""")
private val SPOILER_RE = pyRegex(""">!(.*?)!<""", RegexOption.DOT_MATCHES_ALL)
private val STRIKE_RE = pyRegex("""~~(.+?)~~""", RegexOption.DOT_MATCHES_ALL)
private val BOLD_RE = pyRegex("""(\*\*|__)(?=[^$S])(.+?)(?<=[^$S])\1""", RegexOption.DOT_MATCHES_ALL)
private val ITALIC_STAR_RE = pyRegex("""(?<![$W*])\*(?=[^$S])(.+?)(?<=[^$S])\*(?![$W*])""", RegexOption.DOT_MATCHES_ALL)
private val ITALIC_UNDER_RE = pyRegex("""(?<![${W}_])_(?=[^$S])(.+?)(?<=[^$S])_(?![${W}_])""", RegexOption.DOT_MATCHES_ALL)
private val SUPERSCRIPT_PAREN_RE = pyRegex("""\^\(([^)]*)\)""")
private val SUPERSCRIPT_RE = pyRegex("""\^+(?=[^$S])""")
private val HTML_TAGS = (
    listOf("br", "p", "b", "i", "u", "s", "em", "strong", "sup", "sub", "span", "div", "a", "code", "pre",
        "blockquote", "li", "ul", "ol").map(::ci) +
        (ci("h") + "[1-6]") + listOf("hr", "small", "del", "ins", "mark").map(::ci)
    ).joinToString("|")
private val HTML_TAG_RE = pyRegex("""</?(?:$HTML_TAGS)$WB[^<>]*/?>""")
private val MD_ESCAPE_RE = pyRegex("""\\([\\`*_\{\}\[\]()#+\-.!>~|\^])""")
private val EMOTICON_RE = pyRegex(
    """(?:(?<=[$S])|^)(?:[:;=8][\-'\^]?[)(\]\[DPpOo3/\\|*]+|[)(][\-'\^]?[:;]|</?3+|[xX]D+|\^[_.]?\^|""" +
        """[oO]_[oO]|-_-|T_T|;_;|D:|¯\\?_\(.*?\)_/¯)(?=[$S]|$EOS|[.,!?])""")
private val HEADING_RE = pyRegex("""^[$S]{0,3}#{1,6}[$S]+""")
private val QUOTE_RE = pyRegex("""^[$S]*(?:>[$S]?)+""")
private val BULLET_RE = pyRegex("""^[$S]*[\-*+][$S]+""")
private val RULE_RE = pyRegex("""[$S]*([\-*_=])(?:[$S]*\1){2,}[$S]*""")
private val TABLE_RULE_RE = pyRegex("""[$S]*\|?[$S]*:?-{2,}:?[$S]*(?:\|[$S]*:?-{2,}:?[$S]*)*\|?[$S]*""")

private fun stripMarkdown(input: String): String {
    var text = CODE_FENCE_RE.sub(input, " a code snippet ")
    text = MD_ESCAPE_RE.replace(text) { it.groupValues[1] }
    text = INLINE_CODE_RE.replace(text) { it.groupValues[1] }
    text = SPOILER_RE.replace(text) { it.groupValues[1] }
    text = STRIKE_RE.replace(text) { it.groupValues[1] }
    repeat(2) {  // nested emphasis
        text = BOLD_RE.replace(text) { it.groupValues[2] }
        text = ITALIC_STAR_RE.replace(text) { it.groupValues[1] }
        text = ITALIC_UNDER_RE.replace(text) { it.groupValues[1] }
    }
    text = SUPERSCRIPT_PAREN_RE.replace(text) { it.groupValues[1] }
    text = SUPERSCRIPT_RE.sub(text, "")
    text = HTML_TAG_RE.sub(text, " ")
    val lines = ArrayList<String>()
    for (raw in text.split("\n")) {
        var line = HEADING_RE.sub(raw, "")  // headings
        line = QUOTE_RE.sub(line, "")       // quotes
        line = BULLET_RE.sub(line, "")      // bullets
        if (RULE_RE.matches(line)) continue          // horizontal rules
        if (TABLE_RULE_RE.matches(line)) continue    // table separator rows
        if (line.count { it == '|' } >= 2) {
            line = pyStrip(line).trim('|').split("|").map(::pyStrip).filter { it.isNotEmpty() }.joinToString(", ")
        }
        lines.add(pyStrip(line))
    }
    return lines.joinToString("\n")
}

private fun joinLines(text: String): String {
    val lines = text.split("\n").map(::pyStrip).filter { it.isNotEmpty() }
    return lines.mapIndexed { i, line ->
        if (i < lines.size - 1 && !".!?…:;,—".contains(lastCodePoint(line))) "$line." else line
    }.joinToString(" ")
}

private val SARCASM_RE = pyRegex("""(?:(?<=[$S])|^)/s(?:arcasm)?(?=[$S"'”’).!?]*$EOS)""", RegexOption.MULTILINE)
private val SARCASM_QUOTED_RE = pyRegex("""[$S]+/s(?=["'”’])""")

// --- Abbreviations --------------------------------------------------------------------------

private const val SENTENCE_END = """(?=[$S]*$EOS|[$S]+[A-Z"(])"""
internal val MONTH_ABBREVIATIONS: Map<String, String> = linkedMapOf(
    "Jan" to "January", "Feb" to "February", "Mar" to "March", "Apr" to "April",
    "Jun" to "June", "Jul" to "July", "Aug" to "August", "Sep" to "September",
    "Sept" to "September", "Oct" to "October", "Nov" to "November", "Dec" to "December",
)

private fun literal(text: String): (MatchResult) -> String = { text }

private val ABBREVIATIONS: List<Pair<Regex, (MatchResult) -> String>> = listOf(
    pyRegex("""$WB[Ee]\.[$S]?[Gg]\.?(?=[$S,;:)]|$EOS)""") to literal("for example"),
    pyRegex("""$WB[Ii]\.[$S]?[Ee]\.?(?=[$S,;:)]|$EOS)""") to literal("that is"),
    pyRegex("""$WB([Ee])tc\.$SENTENCE_END""") to { m: MatchResult -> m.groupValues[1] + "t cetera." },
    pyRegex("""$WB([Ee])tc$WB\.?""") to { m: MatchResult -> m.groupValues[1] + "t cetera" },
    pyRegex("""$WB[Vv]s$WB\.?""") to literal("versus"),
    pyRegex("""(?<=[A-Z][a-z] )v\.(?= [A-Z])""") to literal("versus"),
    pyRegex("""$WB[Ww]/o$WB""") to literal("without"),
    pyRegex("""$WB[Ww]/(?=[$S]|[A-Za-z])""") to literal("with "),
    pyRegex("""$WB[Bb]/c$WB""") to literal("because"),
    pyRegex("""$WB[Ww]/e$WB""") to literal("whatever"),
    pyRegex("""$WB[Nn]/[Aa]$WB""") to literal("not applicable"),
    pyRegex("""$WB(?:a\.k\.a\.?|aka|AKA)(?=[$S]|$EOS|[,;:])""") to literal("also known as"),
    pyRegex("""$WB[Aa]pprox$WB\.?""") to literal("approximately"),
    pyRegex("""$WB[Ee]sp\.(?=[$S])""") to literal("especially"),
    pyRegex("""$WB[Ii]ncl\.(?=[$S])""") to literal("including"),
    pyRegex("""${WB}Mr\.(?=[$S])""") to literal("Mister"),
    pyRegex("""${WB}Mrs\.(?=[$S])""") to literal("Missus"),
    pyRegex("""${WB}Ms\.(?=[$S])""") to literal("Miz"),
    pyRegex("""${WB}Dr\.(?=[$S]+[A-Z])""") to literal("Doctor"),
    pyRegex("""${WB}Prof\.(?=[$S]+[A-Z])""") to literal("Professor"),
    pyRegex("""${WB}Jr\.(?=[$S]*[,)]|[$S]+[a-z])""") to literal("Junior"),
    pyRegex("""${WB}Sr\.(?=[$S]*[,)]|[$S]+[a-z])""") to literal("Senior"),
    pyRegex("""${WB}St\.(?=[$S]+[A-Z])""") to literal("Saint"),
    pyRegex("""${WB}Mt\.(?=[$S]+[A-Z])""") to literal("Mount"),
    pyRegex("""$WB[Nn]o\.[$S]?(?=\p{Nd})""") to literal("number "),
    pyRegex("""$WB(Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sept?|Oct|Nov|Dec)\.?(?=[$S]+\p{Nd})""") to
        { m: MatchResult -> MONTH_ABBREVIATIONS.getValue(m.groupValues[1]) },
    pyRegex("""${WB}Ph\.[$S]?D\.?(?=[$S]*$EOS)""") to literal("PhD."),
    pyRegex("""${WB}Ph\.[$S]?D$WB\.?""") to literal("PhD"),
)
private val DOTTED_ACRONYM_RE = pyRegex("""(?<![$W.])((?:[A-Za-z]\.){2,})(?![$W])""")
private val AMPM_RE = pyRegex("""(?<=\p{Nd})[$S]?([AaPp])\.?[$S]?[Mm]\.?(?![$W])""")
/** `re.match(r"\s+[A-Z\"(]", rest)`: what follows starts a new sentence. */
private val NEXT_SENTENCE_RE = pyRegex("""[$S]+[A-Z"(]""")

private fun endsSentence(text: String, end: Int): Boolean =
    isBlankFrom(text, end) || matchPrefix(NEXT_SENTENCE_RE, text, end)

private fun expandAbbreviations(input: String): String {
    var text = input
    for ((pattern, repl) in ABBREVIATIONS) text = pattern.replace(text, repl)
    text = text.let { s ->
        AMPM_RE.replace(s) { m ->
            val word = " " + pyUpper(m.groupValues[1]) + "M"
            if (m.value.endsWith(".") && endsSentence(s, m.range.last + 1)) "$word." else word
        }
    }
    return text.let { s ->
        DOTTED_ACRONYM_RE.replace(s) { m ->
            val letters = pyUpper(m.groupValues[1].replace(".", ""))
            if (endsSentence(s, m.range.last + 1)) "$letters." else letters
        }
    }
}

// --- Numbers, money and symbols ---------------------------------------------------------------

internal val ONES: List<String> = ("zero one two three four five six seven eight nine ten eleven twelve thirteen " +
    "fourteen fifteen sixteen seventeen eighteen nineteen").split(" ")
internal val TENS: List<String> = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
internal val DECADE_PLURAL: List<String> = listOf("hundreds", "tens", "twenties", "thirties", "forties", "fifties",
    "sixties", "seventies", "eighties", "nineties")
internal val MONTHS: List<String> = ("January February March April May June July August September October " +
    "November December").split(" ")

private fun numberWords(n: Int): String {
    if (n < 20) return ONES[n]
    val tens = n / 10
    val ones = n % 10
    return TENS[tens] + (if (ones != 0) " ${ONES[ones]}" else "")
}

private fun decadeWords(year: Int): String {
    val century = year / 100
    val decade = year % 100 / 10
    if (century == 20 && decade == 0) return "two thousands"
    return "${numberWords(century)} ${DECADE_PLURAL[decade]}"
}

/** 1984 → "19 84", 1900 → "19 hundred", 1905 → "19 oh 5" (espeak reads these well). */
private fun yearDigits(year: Int): String {
    val century = year / 100
    val rest = year % 100
    if (rest == 0) return "$century hundred"
    if (rest < 10) return "$century oh $rest"
    return "$century $rest"
}

private val ISO_DATE_RE = pyRegex("""(?<![\p{Nd}\-])(\p{Nd}{4})-(\p{Nd}{2})-(\p{Nd}{2})(?![\p{Nd}\-])""")
private val SLASH_DATE_RE = pyRegex("""(?<![$W./])(\p{Nd}{1,2})/(\p{Nd}{1,2})/(\p{Nd}{4})(?![$W/]|\.\p{Nd})""")
private val PHONE_RE = pyRegex(
    """(?<![$W.+\-])(?:\+?1[\-. ])?(?:\((\p{Nd}{3})\)[$S]?|(\p{Nd}{3})[\-.])(\p{Nd}{3})[\-.](\p{Nd}{4})(?![$W\-]|\.\p{Nd})""")
private val PREFIX_ERA_RE = pyRegex("""$WB(AD|CE)[$S]?(\p{Nd}{1,4})$WB(?![\p{Nd},.]?\p{Nd})""")
// Python's (?<=\bin ) is written (?<=in )(?<![$W]in ): "in " with no word character before it.
private val RESOLUTION_RE = pyRegex(
    """$WB([248])K$WB(?=[$S]+(?:TVs?|monitors?|displays?|screens?|videos?|resolution|HDR|streaming|gaming|""" +
        """footage|cameras?|Blu-ray)$WB)|(?<=in )(?<![$W]in )([248])K$WB(?![$W\-])""")
private val HMS_RE = pyRegex("""(?<![\p{Nd}:])(\p{Nd}{1,2}):([0-5]\p{Nd}):([0-5]\p{Nd})(?![\p{Nd}:])""")
private val TIME_RE = pyRegex(
    """(?<![\p{Nd}:.])([01]?\p{Nd}|2[0-3]):([0-5]\p{Nd})(?![\p{Nd}:])([$S]?[AaPp]\.?[$S]?[Mm]$WB\.?)?""")
private val RATIO_RE = pyRegex("""(?<![\p{Nd}:.])(\p{Nd}+):(\p{Nd}+)(?![\p{Nd}:])""")
private val THOUSANDS_RE = pyRegex("""(?<![\p{Nd},.])\p{Nd}{1,3}(?:,\p{Nd}{3})+(?![\p{Nd},]|\.\p{Nd}{4})""")
private val AGE_GENDER_RE = pyRegex(
    """\((?:(\p{Nd}{1,2})[$S]?([MFmf]|NB|nb)|([MFmf]|NB|nb)[$S]?(\p{Nd}{1,2}))\)""")
internal val GENDERS: Map<String, String> = linkedMapOf("m" to "male", "f" to "female", "nb" to "nonbinary")

internal data class Currency(val one: String, val many: String, val subOne: String?, val subMany: String?)

internal val CURRENCIES: Map<String, Currency> = linkedMapOf(
    "$" to Currency("dollar", "dollars", "cent", "cents"), "€" to Currency("euro", "euros", "cent", "cents"),
    "£" to Currency("pound", "pounds", "penny", "pence"), "¥" to Currency("yen", "yen", null, null),
    "₹" to Currency("rupee", "rupees", null, null), "₩" to Currency("won", "won", null, null),
)
internal val CURRENCY_PREFIXES: Map<String, String> = linkedMapOf(
    "US" to "US ", "CA" to "Canadian ", "C" to "Canadian ", "AU" to "Australian ",
    "A" to "Australian ", "NZ" to "New Zealand ", "HK" to "Hong Kong ", "S" to "Singapore ",
)
internal val MAGNITUDES: Map<String, String> = linkedMapOf(
    "k" to "thousand", "K" to "thousand", "thousand" to "thousand", "m" to "million",
    "M" to "million", "MM" to "million", "mm" to "million", "mil" to "million", "mn" to "million",
    "million" to "million", "b" to "billion", "B" to "billion", "bn" to "billion",
    "billion" to "billion", "t" to "trillion", "T" to "trillion", "tn" to "trillion",
    "trillion" to "trillion",
)

private fun amount(i: Int): String =
    """(?<num$i>\p{Nd}+)(?<dec$i>\.\p{Nd}+)?""" +
        """(?:[$S]?(?<magw$i>thousand|million|billion|trillion)$WB|(?<mag$i>MM|mm|mil|mn|bn|tn|[kKmMbBtT])$WB)?"""

private val MONEY_PREFIX = """(?<pre>$WB(?:US|CA|AU|NZ|HK|C|A|S))?(?<sym>[\$€£¥₹₩])[$S]?"""
private val MONEY_RANGE_RE = pyRegex(
    MONEY_PREFIX + amount(1) + """[$S]?(?:-|–|—|to)[$S]?(?:[\$€£¥₹₩][$S]?)?""" + amount(2))
private val MONEY_RE = pyRegex(MONEY_PREFIX + amount(1))
private val MONEY_AFTER_RE = pyRegex("""(?<![$W.])(?<num1>\p{Nd}+)(?<dec1>\.\p{Nd}+)?[$S]?(?<sym>[\$€£])(?![$W])""")
internal val ISO_CODES: Map<String, String> = linkedMapOf(
    "USD" to "US dollars", "EUR" to "euros", "GBP" to "pounds", "CAD" to "Canadian dollars",
    "AUD" to "Australian dollars",
)
private val CODE_AFTER_RE = pyRegex("""(?<![$W.])(\p{Nd}+(?:\.\p{Nd}+)?)[$S]?(USD|EUR|GBP|CAD|AUD)$WB""")
private val CODE_BEFORE_RE = pyRegex("""$WB(USD|EUR|GBP|CAD|AUD)[$S]?(\p{Nd}+(?:\.\p{Nd}+)?)(?![$W.])""")

internal val UNITS: Map<String, Pair<String, String>> = linkedMapOf(
    "km" to ("kilometer" to "kilometers"), "kms" to ("kilometer" to "kilometers"),
    "kg" to ("kilogram" to "kilograms"), "kgs" to ("kilogram" to "kilograms"),
    "lb" to ("pound" to "pounds"), "lbs" to ("pound" to "pounds"), "oz" to ("ounce" to "ounces"),
    "mph" to ("mile per hour" to "miles per hour"), "kph" to ("kilometer per hour" to "kilometers per hour"),
    "km/h" to ("kilometer per hour" to "kilometers per hour"), "mpg" to ("mile per gallon" to "miles per gallon"),
    "cm" to ("centimeter" to "centimeters"), "mm" to ("millimeter" to "millimeters"),
    "mg" to ("milligram" to "milligrams"), "ml" to ("milliliter" to "milliliters"), "mL" to ("milliliter" to "milliliters"),
    "ft" to ("foot" to "feet"), "sqft" to ("square foot" to "square feet"), "sq ft" to ("square foot" to "square feet"),
    "GB" to ("gigabyte" to "gigabytes"), "MB" to ("megabyte" to "megabytes"), "TB" to ("terabyte" to "terabytes"),
    "kWh" to ("kilowatt hour" to "kilowatt hours"),
    "hr" to ("hour" to "hours"), "hrs" to ("hour" to "hours"), "min" to ("minute" to "minutes"),
    "mins" to ("minute" to "minutes"), "sec" to ("second" to "seconds"), "secs" to ("second" to "seconds"),
    "yr" to ("year" to "years"), "yrs" to ("year" to "years"), "wk" to ("week" to "weeks"), "wks" to ("week" to "weeks"),
    "yo" to ("year old" to "year old"), "y/o" to ("year old" to "year old"),
    "fps" to ("frame per second" to "frames per second"),
)
private val UNIT_RE = pyRegex(
    """(?<![$W.])(?<num>\p{Nd}+(?:\.\p{Nd}+)?)[$S]?(?<unit>km/h|y/o|sq ?ft|sqft|kWh|mph|kph|mpg|fps|kms?|kgs?|lbs?|""" +
        """cm|mm|mg|mL|ml|oz|ft|GB|MB|TB|hrs?|mins?|secs?|yrs?|wks?|yo)(?![$W/])""")
private val FEET_INCHES_RE = pyRegex("""(?<![$W.])(\p{Nd})'[$S]?(\p{Nd}{1,2})(?:"|'')""")
private val MAGNITUDE_RE = pyRegex("""(?<![$W.])(\p{Nd}+(?:\.\p{Nd}+)?)(k|K|M|MM|B|bn)(?![$W])""")
private val MAGNITUDE_RANGE_RE = pyRegex("""$WB(thousand|million|billion)[$S]?[\-–—][$S]?(?=\p{Nd})""")
private val DIMENSIONS_RE = pyRegex("""(?<![$W.])(\p{Nd}+(?:\.\p{Nd}+)?)[$S]?[xX×][$S]?(\p{Nd}+(?:\.\p{Nd}+)?)(?![$W.])""")
private val TIMES_RE = pyRegex("""(?<![$W.])(\p{Nd}+(?:\.\p{Nd}+)?)[$S]?[xX×](?![$W])""")
private val RANGE_RE = pyRegex(
    """(?<![$W.,/\-])(\p{Nd}+(?:\.\p{Nd}+)?)[$S]?[\-–—][$S]?(\p{Nd}+(?:\.\p{Nd}+)?)(?![\p{Nd}/\-]|\.\p{Nd})""")
private val DIGIT_DASH_RE = pyRegex("""(?<=\p{Nd})[\-–—](?=\p{Nd})""")
private val PERCENT_RE = pyRegex("""(?<=\p{Nd})[$S]?%""")
private val DECADE4_RE = pyRegex("""(?<![$W'])((?:1[0-9]|20)\p{Nd}0)['’]?s$WB""")
private val DECADE2_RE = pyRegex("""(?<![$W'])['’]?([0-9]0)['’]?s$WB""")
private val HUNDREDS_RE = pyRegex("""(?<![$W.])1(00|000)['’]?s$WB""")
private val YEAR_CONTEXT = "in|In|since|Since|from|From|until|Until|till|through|before|Before|after|After|by|" +
    "circa|year|Year|early|Early|mid|late|Late|born|died|founded|" +
    "(?:spring|summer|fall|autumn|winter|end|start|beginning|middle|class|Class|Summer|Spring|" +
    "Fall|Winter) of|" +
    "(?:" + MONTHS.joinToString("|") + """)(?:[$S]+\p{Nd}{1,2}(?:st|nd|rd|th)?,?)?"""
/** 1001-1999; espeak reads later years ("two thousand eight") well. */
private const val YEAR = """1(?!000)\p{Nd}{3}"""
private val YEAR_RE = pyRegex("""$WB(?<pre>(?:$YEAR_CONTEXT)[$S\-]+)(?<year>$YEAR)(?![\p{Nd},.]?\p{Nd})""")
private val YEAR_ERA_RE = pyRegex("""(?<![\p{Nd}.,])(?<year>$YEAR)(?<era>[$S]?(?:AD|BC|BCE|CE)$WB)""")
private val YEAR_RANGE_RE = pyRegex("""(?<![\p{Nd}.,])($YEAR) to ($YEAR)(?![\p{Nd}.,]?\p{Nd})""")
private val ERA_RE = pyRegex("""(?<=\p{Nd})[$S]?(AD|BC|BCE|CE)$WB""")
private val PER_RE = pyRegex(
    """(?<=[$W.])[$S]?/[$S]?(month|mo|year|yr|week|wk|day|night|hour|hr|person|head|""" +
        """kg|lb|unit|piece|item|serving|game|episode)s?$WB""")
internal val PER_WORDS: Map<String, String> = linkedMapOf("mo" to "month", "yr" to "year", "wk" to "week", "hr" to "hour")
internal val FRACTION_WORDS: Map<Int, Pair<String, String>> = linkedMapOf(
    2 to ("half" to "halves"), 3 to ("third" to "thirds"), 4 to ("quarter" to "quarters"),
    5 to ("fifth" to "fifths"), 6 to ("sixth" to "sixths"), 8 to ("eighth" to "eighths"),
    10 to ("tenth" to "tenths"), 16 to ("sixteenth" to "sixteenths"),
)
private val TWENTY_FOUR_SEVEN_RE = pyRegex("""${WB}24[$S]?/[$S]?7$WB""")
private val FIFTY_FIFTY_RE = pyRegex("""${WB}50[$S]?/[$S]?50$WB""")
private val RATING_RE = pyRegex("""(?<![$W./])(\p{Nd}+(?:\.\p{Nd}+)?)[$S]?/[$S]?(5|10|100)(?![$W/.])""")
private val FRACTION_SLASH_RE = pyRegex("""(?<![$W./])([1-9])/(2|3|4|5|6|8|10|16)(?![$W/.])""")
private val AND_OR_RE = pyRegex("""${WB}and/or$WB""")
private val WORD_SLASH_RE = pyRegex("""$WB([A-Za-z]{2,})/([A-Za-z]{2,})$WB""")
private val NUMBER_SIGN_RE = pyRegex("""#[$S]?(?=\p{Nd})""")
private val HASHTAG_RE = pyRegex("""#([$W]+)""")
private val TILDE_RANGE_RE = pyRegex("""(?<=\p{Nd})[$S]?~[$S]?(?=\p{Nd})""")
private val TILDE_RE = pyRegex("""~[$S]?(?=\p{Nd})""")
private val TIMES_SIGN_RE = pyRegex("""(?<=\p{Nd})[$S]?\*[$S]?(?=\p{Nd})""")
private val AT_RE = pyRegex("""(?<![$W])@(?=[$W])""")
private val AT_LEAST_RE = pyRegex(""">=[$S]?(?=\p{Nd})""")
private val AT_MOST_RE = pyRegex("""<=[$S]?(?=\p{Nd})""")
private val MORE_THAN_RE = pyRegex(""">[$S]?(?=\p{Nd})""")
private val LESS_THAN_RE = pyRegex("""<[$S]?(?=\p{Nd})""")
private val PLUS_RE = pyRegex("""(?<=\p{Nd})\+(?!\p{Nd})""")

internal val NOT_A_NOUN: Set<String> = (
    "a an the of or and to in into for per each from on at by with is was are were be been as than " +
        "month months year years week weeks day days night hour hours apiece total worth more less back " +
        "off up down now then too so but if when that which plus minus extra tops max min or ish"
    ).split(" ").toSet()
private val ARTICLE_BEFORE_RE = pyRegex("""(?:^|[$S("“])[Aa]n?[$S]+$EOS""")
private val NOUN_AFTER_RE = pyRegex("""[$S]+([A-Za-z]+)$WB(?!-)""")

/** True for "a $10k bonus" (say "a 10 thousand dollar bonus"), not for "a $100 a month". */
private fun attributive(text: String, m: MatchResult): Boolean {
    val start = m.range.first
    if (!ARTICLE_BEFORE_RE.containsMatchIn(text.substring(stepBackCodePoints(text, start, 4), start))) return false
    val following = NOUN_AFTER_RE.toPattern().matcher(text).region(m.range.last + 1, text.length)
    return following.lookingAt() && pyLower(following.group(1)) !in NOT_A_NOUN
}

private fun moneyWords(num: String, dec: String?, magnitude: String?, sym: String, pre: String?,
                       attributive: Boolean = false): String {
    val currency = CURRENCIES.getValue(sym)
    val one = currency.one
    var many = currency.many
    val prefix = if (sym == "$") CURRENCY_PREFIXES[pre ?: ""] ?: "" else ""
    val withCents = !dec.isNullOrEmpty() && cpLen(dec) == 3 && !currency.subOne.isNullOrEmpty()
    if (attributive && !withCents) many = one  // "a 10 thousand dollar bonus"
    if (!magnitude.isNullOrEmpty()) return "$num${dec ?: ""} ${MAGNITUDES.getValue(magnitude)} $prefix$many"
    if (withCents) {
        val whole = pyInt(num)
        val cents = pyInt(dec!!.substring(1))
        val centsWords = "$cents ${if (cents == BigInteger.ONE) currency.subOne else currency.subMany}"
        if (whole.signum() == 0) return centsWords
        val wholeWords = "$num $prefix${if (whole == BigInteger.ONE) one else many}"
        return if (cents.signum() == 0) wholeWords else "$wholeWords and $centsWords"
    }
    if (!dec.isNullOrEmpty()) return "$num$dec $prefix$many"
    return "$num $prefix${if (pyInt(num) == BigInteger.ONE) one else many}"
}

private fun MatchResult.named(name: String): String? = groups[name]?.value

private fun moneyRangeRepl(text: String, m: MatchResult): String {
    val mag1 = m.named("magw1").orEmpty().ifEmpty { m.named("mag1") }
    val mag2 = m.named("magw2").orEmpty().ifEmpty { m.named("mag2") }
    val words2 = moneyWords(m.named("num2")!!, m.named("dec2"), mag2, m.named("sym")!!, m.named("pre"),
        attributive(text, m))
    var first = m.named("num1")!! + (m.named("dec1") ?: "")
    if (!mag1.isNullOrEmpty() && (mag2.isNullOrEmpty() || MAGNITUDES[mag1] != MAGNITUDES[mag2])) {
        first += " ${MAGNITUDES.getValue(mag1)}"
    }
    return "$first to $words2"
}

private fun moneyRepl(text: String, m: MatchResult, hasMagnitude: Boolean): String {
    val magnitude = if (hasMagnitude) m.named("magw1").orEmpty().ifEmpty { m.named("mag1") } else null
    val pre = if (hasMagnitude) m.named("pre") else null
    return moneyWords(m.named("num1")!!, m.named("dec1"), magnitude, m.named("sym")!!, pre, attributive(text, m))
}

private fun unitRepl(m: MatchResult): String {
    val unit = m.named("unit")!!
    val (one, many) = UNITS[unit] ?: UNITS[unit.replace(" ", "")] ?: ("" to "")
    val num = m.named("num")!!
    return "$num ${if (num == "1") one else many}"
}

private fun timeRepl(text: String, m: MatchResult): String {
    val hour = pyInt(m.groupValues[1])
    val minute = pyInt(m.groupValues[2]).toInt()
    val ampm = m.groups[3]?.value
    var suffix = ""
    if (!ampm.isNullOrEmpty()) {
        suffix = " " + pyUpper(ampm.filter { it in "APMapm" })
        if (ampm.endsWith(".") && endsSentence(text, m.range.last + 1)) suffix += "."
    }
    if (minute == 0) return if (!ampm.isNullOrEmpty()) "$hour$suffix" else "$hour o'clock"
    if (minute < 10) return "$hour oh $minute$suffix"
    return "$hour $minute$suffix"
}

private fun hmsRepl(m: MatchResult): String {
    val parts = ArrayList<String>()
    for ((i, unit) in listOf("hour", "minute", "second").withIndex()) {
        val n = pyInt(m.groupValues[i + 1])
        if (n.signum() != 0 || (unit == "second" && parts.isEmpty())) {
            parts.add("$n $unit${if (n == BigInteger.ONE) "" else "s"}")
        }
    }
    return parts.joinToString(" ")
}

private fun isoDateRepl(m: MatchResult): String {
    val year = pyInt(m.groupValues[1])
    val month = pyInt(m.groupValues[2]).toInt()
    val day = pyInt(m.groupValues[3]).toInt()
    if (month !in 1..12 || day !in 1..31) return m.value.replace("-", " ")
    return "${MONTHS[month - 1]} ${ordinal(day)}, $year"
}

/** 12/25/2026 → December 25th, 2026 (US order unless the first number cannot be a month). */
private fun slashDateRepl(m: MatchResult): String {
    val first = pyInt(m.groupValues[1]).toInt()
    val second = pyInt(m.groupValues[2]).toInt()
    val year = pyInt(m.groupValues[3])
    if (first in 1..12 && second in 1..31) return "${MONTHS[first - 1]} ${ordinal(second)}, $year"
    if (second in 1..12 && first in 1..31) return "${ordinal(first)} ${MONTHS[second - 1]} $year"
    return m.value
}

/** Read phone numbers digit by digit, in their groups: "5 5 5, 1 2 3, 4 5 6 7". */
private fun phoneRepl(m: MatchResult): String =
    m.groupValues.drop(1).filter { it.isNotEmpty() }.joinToString(", ") { group ->
        buildList { forEachCodePoint(group) { add(cpString(it)) } }.joinToString(" ")
    }

private fun spacedLetters(text: String): String = buildList { forEachCodePoint(text) { add(cpString(it)) } }.joinToString(" ")

private fun prefixEraRepl(m: MatchResult): String {
    val year = pyInt(m.groupValues[2]).toInt()
    val spoken = if (year in 1001..1999 && year % 1000 != 0) yearDigits(year) else m.groupValues[2]
    return "${spacedLetters(m.groupValues[1])} $spoken"
}

private fun ageRepl(m: MatchResult): String {
    val age = m.groupValues[1].ifEmpty { m.groupValues[4] }
    val gender = GENDERS.getValue(pyLower(m.groupValues[2].ifEmpty { m.groupValues[3] }))
    return "($age, $gender)"
}

private fun slashFractionRepl(m: MatchResult): String {
    val num = m.groupValues[1].toInt()
    val den = m.groupValues[2].toInt()
    val (one, many) = FRACTION_WORDS.getValue(den)
    return "${numberWords(num)} ${if (num == 1) one else many}"
}

private fun numbersAndSymbols(input: String): String {
    var text = PHONE_RE.replace(input, ::phoneRepl)
    text = ISO_DATE_RE.replace(text, ::isoDateRepl)
    text = SLASH_DATE_RE.replace(text, ::slashDateRepl)
    text = HMS_RE.replace(text, ::hmsRepl)
    text = text.let { s -> TIME_RE.replace(s) { timeRepl(s, it) } }
    text = RATIO_RE.replace(text) { "${it.groupValues[1]} to ${it.groupValues[2]}" }
    text = THOUSANDS_RE.replace(text) { it.value.replace(",", "") }
    text = AGE_GENDER_RE.replace(text, ::ageRepl)
    // Money
    text = text.let { s -> MONEY_RANGE_RE.replace(s) { moneyRangeRepl(s, it) } }
    text = text.let { s -> MONEY_RE.replace(s) { moneyRepl(s, it, hasMagnitude = true) } }
    text = text.let { s -> MONEY_AFTER_RE.replace(s) { moneyRepl(s, it, hasMagnitude = false) } }
    text = CODE_AFTER_RE.replace(text) { "${it.groupValues[1]} ${ISO_CODES.getValue(it.groupValues[2])}" }
    text = CODE_BEFORE_RE.replace(text) { "${it.groupValues[2]} ${ISO_CODES.getValue(it.groupValues[1])}" }
    // Units and quantities
    text = FEET_INCHES_RE.replace(text) { "${it.groupValues[1]} foot ${it.groupValues[2]}" }
    text = UNIT_RE.replace(text, ::unitRepl)
    text = RESOLUTION_RE.replace(text) { "${it.groupValues[1].ifEmpty { it.groupValues[2] }} K" }
    text = MAGNITUDE_RE.replace(text) { "${it.groupValues[1]} ${MAGNITUDES.getValue(it.groupValues[2])}" }
    text = MAGNITUDE_RANGE_RE.replace(text) { "${it.groupValues[1]} to " }
    text = DIMENSIONS_RE.replace(text) { "${it.groupValues[1]} by ${it.groupValues[2]}" }
    text = TIMES_RE.replace(text) { "${it.groupValues[1]} times" }
    text = RANGE_RE.replace(text) { "${it.groupValues[1]} to ${it.groupValues[2]}" }
    text = DIGIT_DASH_RE.sub(text, " ")
    text = PERCENT_RE.sub(text, " percent")
    text = text.replace("%", " percent ")
    // Decades and years
    text = HUNDREDS_RE.replace(text) { if (it.groupValues[1] == "00") "hundreds" else "thousands" }
    text = DECADE4_RE.replace(text) { decadeWords(pyInt(it.groupValues[1]).toInt()) }
    text = DECADE2_RE.replace(text) {
        if (it.groupValues[1] == "00") "two thousands" else DECADE_PLURAL[it.groupValues[1].toInt() / 10]
    }
    text = YEAR_RANGE_RE.replace(text) {
        "${yearDigits(pyInt(it.groupValues[1]).toInt())} to ${yearDigits(pyInt(it.groupValues[2]).toInt())}"
    }
    text = YEAR_RE.replace(text) { it.named("pre")!! + yearDigits(pyInt(it.named("year")!!).toInt()) }
    text = YEAR_ERA_RE.replace(text) { yearDigits(pyInt(it.named("year")!!).toInt()) + it.named("era")!! }
    text = ERA_RE.replace(text) { " " + spacedLetters(it.groupValues[1]) }
    text = PREFIX_ERA_RE.replace(text, ::prefixEraRepl)
    // Slashes
    text = PER_RE.replace(text) { " per " + (PER_WORDS[it.groupValues[1]] ?: it.groupValues[1]) }
    text = TWENTY_FOUR_SEVEN_RE.sub(text, "24 7")
    text = FIFTY_FIFTY_RE.sub(text, "fifty-fifty")
    text = RATING_RE.replace(text) { "${it.groupValues[1]} out of ${it.groupValues[2]}" }
    text = FRACTION_SLASH_RE.replace(text, ::slashFractionRepl)
    text = AND_OR_RE.sub(text, "and or")
    text = WORD_SLASH_RE.replace(text) { "${it.groupValues[1]} or ${it.groupValues[2]}" }
    text = text.replace("/", " ")
    // Symbols
    text = NUMBER_SIGN_RE.sub(text, "number ")
    text = HASHTAG_RE.replace(text) { camelTokens(it.groupValues[1]).joinToString(" ") }
    text = text.replace("&", " and ")
    text = TILDE_RANGE_RE.sub(text, " to ")
    text = TILDE_RE.sub(text, "about ")
    text = TIMES_SIGN_RE.sub(text, " times ")
    text = AT_RE.sub(text, "at ")
    text = AT_LEAST_RE.sub(text, "at least ")
    text = AT_MOST_RE.sub(text, "at most ")
    text = MORE_THAN_RE.sub(text, "more than ")
    text = LESS_THAN_RE.sub(text, "less than ")
    text = PLUS_RE.sub(text, " plus")
    return text
}

// --- Final cleanup ----------------------------------------------------------------------------

internal const val ALLOWED_PUNCT = ".,!?;:'\"()—…-+="

private val ELLIPSIS_RE = pyRegex("""\.{3,}|…+""")
private val REPEATED_MARKS_RE = pyRegex("""[!?]{2,}""")
private val DOUBLE_HYPHEN_RE = pyRegex("""[$S]*-{2,}[$S]*""")
private val SPACED_DASH_RE = pyRegex("""(?<=[$W])[$S]+[\-–][$S]+(?=[$W])""")
private val STRAY_HYPHEN_RE = pyRegex("""(?<![$W])-+(?!\p{Nd}|[$W])|(?<=[$S])-(?=[$S])""")
private val PLUS_PLUS_RE = pyRegex("""(?<=[A-Za-z])\+\+(?!\+)""")
private val REPEATED_PLUS_RE = pyRegex("""\+{2,}|={2,}""")
private val WHITESPACE_RE = pyRegex("""[$S]+""")
private val SPACE_BEFORE_PUNCT_RE = pyRegex("""[$S]+([.,!?;:…)])""")
private val SPACE_AFTER_PAREN_RE = pyRegex("""\([$S]+""")
private val EMPTY_PARENS_RE = pyRegex("""\([$S]*[,;:.]*[$S]*\)""")
private val EMPTY_QUOTES_RE = pyRegex("\"[$S]*\"")
private val REPEATED_COMMAS_RE = pyRegex("""([,;:])(?:[$S]*[,;:])+""")
private val COMMA_BEFORE_STOP_RE = pyRegex("""[,;:]+[$S]*([.!?…])""")
private val REPEATED_STOPS_RE = pyRegex("""([.!?])(?:[$S]*\.)+""")

private fun finalCleanup(input: String): String {
    var text = ELLIPSIS_RE.sub(input, "…")
    text = REPEATED_MARKS_RE.replace(text) { if ('?' in it.value) "?" else "!" }
    text = DOUBLE_HYPHEN_RE.sub(text, " — ")
    text = SPACED_DASH_RE.sub(text, " — ")
    text = text.replace("–", "-")
    text = STRAY_HYPHEN_RE.sub(text, " ")  // stray hyphens
    text = PLUS_PLUS_RE.sub(text, " plus plus")
    text = REPEATED_PLUS_RE.replace(text) { it.value.substring(0, 1) }
    text = buildString(text.length) {
        forEachCodePoint(text) { cp ->
            if (pyIsAlnum(cp) || pyIsSpace(cp) || (cp <= 0xFFFF && cp.toChar() in ALLOWED_PUNCT)) appendCodePoint(cp)
            else append(' ')
        }
    }
    text = WHITESPACE_RE.sub(text, " ")
    text = SPACE_BEFORE_PUNCT_RE.replace(text) { it.groupValues[1] }
    text = SPACE_AFTER_PAREN_RE.sub(text, "(")
    text = EMPTY_PARENS_RE.sub(text, " ")
    text = EMPTY_QUOTES_RE.sub(text, " ")
    text = REPEATED_COMMAS_RE.replace(text) { it.groupValues[1] }
    text = COMMA_BEFORE_STOP_RE.replace(text) { it.groupValues[1] }
    text = REPEATED_STOPS_RE.replace(text) { it.groupValues[1] }
    text = pyStrip(WHITESPACE_RE.sub(text, " "))
    text = text.trimStart { it in ",;:.!?)—- " }.trimEnd { it in ",;:—- " }
    var speakable = false
    forEachCodePoint(text) { if (pyIsAlnum(it)) speakable = true }
    return if (speakable) text else ""
}
