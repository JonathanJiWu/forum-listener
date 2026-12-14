package app.forumlistener.digest.pipeline

import app.forumlistener.digest.S
import app.forumlistener.digest.W
import app.forumlistener.digest.WB
import app.forumlistener.digest.iso
import app.forumlistener.digest.pySplit
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.Flag
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.schema.Verification
import app.forumlistener.digest.thread.ThreadSnapshot

// Verification: deterministic checks, an independent judge, one revise round (listener/pipeline/verify.py).

private val IC = setOf(RegexOption.IGNORE_CASE)
private val VAGUE_RE = Regex(
    "$WB(most(?! of all)|many|majority|everyone|everybody|nobody|no one|consensus|overwhelming(?:ly)?|" +
        "unanimous(?:ly)?|almost all|nearly all|vast majority|widely|lots of people|plenty of|the thread agreed)$WB",
    IC,
)
private val NUMBER_RE = Regex(
    "(?<![$W.\$£€])[\$£€]?(\\p{Nd}{1,3}(?:,\\p{Nd}{3})+|\\p{Nd}+(?:\\.\\p{Nd}+)?)(?:[$S]?(?:%|percent|k$WB))?",
)
private val APPROX_RE = Regex(
    "$WB(about|around|roughly|nearly|almost|over|more than|less than|under|approximately|some)[$S]*$PY_END",
    IC,
)
private val QUOTED_RE = Regex("[“\"]([^”\"]+)[”\"]")
private val INJECTION_RE = Regex(
    "ignore (?:all |any )?(?:previous|prior|above) instructions|system prompt|as an ai (?:language )?model",
    IC,
)
private val SPLIT_WORDS_RE = Regex("$WB(evenly split|split down the middle|divided|torn|no clear consensus)$WB", IC)
private val CONSENSUS_WORDS_RE = Regex("$WB(consensus|everyone agreed|nearly everyone|overwhelming(?:ly)?|unanimous)$WB", IC)

val JUDGE_SEVERITY: Map<String, String?> = mapOf(
    "supported" to null, "partially_supported" to "warning", "overstated" to "warning",
    "lost_hedge" to "warning", "unsupported" to "error", "misattributed" to "error", "stance_error" to "error",
)
val FIXABLE = setOf(
    "no_citation", "quote_mismatch", "name_mismatch", "raw_name", "bad_placeholder", "unsupported",
    "misattributed", "stance_error", "overstated", "lost_hedge", "partially_supported", "quantifier",
)

class SourceText(val texts: List<Pair<String, List<List<Int>>>>, val authors: Set<String>)

fun sourceText(cites: List<String>, analysis: Analysis, snapshot: ThreadSnapshot): SourceText {
    val texts = ArrayList<Pair<String, List<List<Int>>>>()
    val authors = HashSet<String>()
    for (cid in cites) {
        val c = analysis.contributions[cid] ?: continue
        authors.add(c.authorKey)
        if (c.commentId == "post") {
            val post = snapshot.post
            texts.add(listOf(post.title, post.text, post.linkSummary ?: "").joinToString("\n") to emptyList())
        } else {
            val comment = snapshot.comments[c.commentId]
            if (comment != null) texts.add(comment.text to comment.quoteSpans)
        }
        texts.add(c.summary to emptyList())
    }
    return SourceText(texts, authors)
}

/** The numbers in [text], each with whether an approximation word ("about", "over", ...) comes before it. */
internal fun numbersIn(text: String): List<Pair<Double, Boolean>> {
    val out = ArrayList<Pair<Double, Boolean>>()
    for (m in NUMBER_RE.findAll(text)) {
        val raw = m.groupValues[1].replace(",", "")
        var value = pyFloat(raw) ?: continue
        val whole = pyLower(m.value)
        if ("k" in whole && !whole.endsWith("%")) value *= 1000
        val approx = APPROX_RE.containsMatchIn(text.substring(0, m.range.first))
        out.add(value to approx)
    }
    return out
}

/** Deterministic checks for one sentence. Returns flags (replacing earlier `check` flags). */
fun checkSentence(sentence: Sentence, doc: DigestDoc, analysis: Analysis, snapshot: ThreadSnapshot): List<Flag> {
    if (sentence.generated) return emptyList()
    val flags = ArrayList<Flag>()
    val text = sentence.text
    val stripped = PLACEHOLDER_RE.replace(text, " ")
    val known = sentence.cites.filter { it in analysis.contributions }
    if (known.size != sentence.cites.size) {
        flags.add(Flag(code = "bad_citation", severity = "error", message = "Cites a source that doesn't exist."))
    }
    if (known.isEmpty() && !sentence.signpost) {
        flags.add(Flag(code = "no_citation", severity = "error", message = "Makes a claim but cites no source."))
    }
    if (hasRawUsername(text)) {
        flags.add(
            Flag(code = "raw_name", severity = "error", message = "Names a user directly instead of using an attribution placeholder."),
        )
    }
    if (INJECTION_RE.containsMatchIn(stripped)) {
        flags.add(
            Flag(code = "injection", severity = "error", message = "Contains instruction-like text that may come from a prompt injection."),
        )
    }
    val src = sourceText(known, analysis, snapshot)
    var hasSupportPlaceholder = false
    for (m in PLACEHOLDER_RE.findAll(text)) {
        val kind = m.groupValues[1]
        val arg = m.groups[2]?.value
        when (kind) {
            "who" -> if (arg == null || arg !in doc.authors) {
                flags.add(Flag(code = "bad_placeholder", severity = "error", message = "Unknown person ${pyRepr(arg)}."))
            } else if (known.isNotEmpty() && arg !in src.authors) {
                flags.add(
                    Flag(
                        code = "name_mismatch", severity = "error",
                        message = "Attributes the point to someone who isn't among the cited authors.",
                    ),
                )
            }
            "support", "count" -> {
                hasSupportPlaceholder = true
                if (arg == null || arg !in analysis.positions) {
                    flags.add(Flag(code = "bad_placeholder", severity = "error", message = "Unknown position ${pyRepr(arg)}."))
                }
            }
            "tally" -> if (doc.verdictTally.isNullOrEmpty()) {
                flags.add(Flag(code = "bad_placeholder", severity = "warning", message = "No verdict tally to show."))
            }
        }
    }
    val quoteSources = src.texts.filterIndexed { i, _ -> i % 2 == 0 }.ifEmpty { src.texts }
    for (m in QUOTED_RE.findAll(stripped)) {
        val quoted = pyStrip(m.groupValues[1])
        if (pySplit(quoted).size < 3) continue // scare quotes or single terms
        if (quoteSources.none { (t, spans) -> !findQuote(quoted, t, spans, fuzzy = false).isNullOrEmpty() }) {
            flags.add(
                Flag(code = "quote_mismatch", severity = "error", message = "Quoted words don't appear verbatim in the cited comments."),
            )
            break
        }
    }
    // Quoted words are checked verbatim above; numbers and quantifiers only matter in our own words.
    val unquoted = QUOTED_RE.replace(stripped, " ")
    val sourceNumbers = src.texts.flatMap { (t, _) -> numbersIn(t).map { it.first } }
    for ((value, approx) in numbersIn(unquoted)) {
        if (sourceNumbers.any { it == value }) continue
        if (approx && sourceNumbers.any { Math.abs(value - it) <= 0.15 * maxOf(Math.abs(it), 1.0) }) continue
        if (value < 10 && value == Math.floor(value) && !value.isInfinite() && sentence.cites.isEmpty()) continue
        flags.add(
            Flag(
                code = "number_not_in_source", severity = "warning",
                message = "The number ${pyFormatG(value)} doesn't appear in the cited sources.",
            ),
        )
        break
    }
    if (VAGUE_RE.containsMatchIn(unquoted) && !hasSupportPlaceholder && !sentence.signpost) {
        flags.add(
            Flag(code = "quantifier", severity = "warning", message = "Uses a vague quantifier; support levels should come from the statistics."),
        )
    }
    return flags
}

fun runChecks(doc: DigestDoc, analysis: Analysis, snapshot: ThreadSnapshot) {
    for ((_, sentence) in doc.allSentences().toList()) {
        val others = sentence.flags.filter { it.source != "check" }
        sentence.flags = (others + checkSentence(sentence, doc, analysis, snapshot)).toMutableList()
    }
}

fun wholeDigestChecks(doc: DigestDoc, analysis: Analysis): MutableList<Flag> {
    val flags = ArrayList<Flag>()
    val cited = doc.allSentences(includeScript = false).flatMap { it.second.cites }.toHashSet()
    val scriptCited = doc.allSentences().flatMap { it.second.cites }.toHashSet()
    val ranked = analysis.positions.values.filter { it.selected }.sortedBy { it.rank }
    val script = doc.script
    for (pos in ranked.take(3)) {
        val members = (pos.contributionIds + pos.variants.flatMap { it.contributionIds }).toHashSet()
        if (members.none { it in cited }) {
            flags.add(Flag(code = "coverage", severity = "warning", message = "Top position “${pos.label}” isn't represented in the digest."))
        } else if (script != null && members.none { it in scriptCited }) {
            flags.add(Flag(code = "coverage", severity = "warning", message = "Top position “${pos.label}” isn't mentioned in the audio script."))
        }
    }
    val minority = ranked.filter { it.minority }
    if (minority.isNotEmpty() && minority.none { p -> p.contributionIds.any { it in cited } }) {
        flags.add(Flag(code = "minority", severity = "warning", message = "Selected minority perspectives don't appear in the digest."))
    }
    for (theme in analysis.themes) {
        val texts = ArrayList<String>()
        val themePositions = theme.positionIds.toHashSet()
        for (section in doc.sections) {
            if (section.positionIds.any { it in themePositions }) {
                texts += section.intro.map { it.text }
                texts += section.points.flatMap { p -> p.sentences.map { it.text } }
            }
        }
        val joined = texts.joinToString(" ")
        if ((theme.shape == "lopsided" || theme.shape == "consensus") && SPLIT_WORDS_RE.containsMatchIn(joined)) {
            flags.add(Flag(code = "balance", severity = "warning", message = "“${theme.title}” is lopsided but the text describes it as split."))
        }
        if (theme.shape == "split" && CONSENSUS_WORDS_RE.containsMatchIn(PLACEHOLDER_RE.replace(joined, ""))) {
            flags.add(Flag(code = "balance", severity = "warning", message = "“${theme.title}” is split but the text describes a consensus."))
        }
    }
    if (script != null) {
        val words = scriptWordCount(doc)
        val target = if (script.targetWords != 0) script.targetWords else 1
        script.wordCount = words
        val ratio = words.toDouble() / target
        if (ratio < 0.6 || ratio > 1.4) {
            flags.add(Flag(code = "length", severity = "warning", message = "The script is $words words; the target is about $target."))
        } else if (ratio < 0.85 || ratio > 1.15) {
            flags.add(
                Flag(
                    code = "length", severity = "info",
                    message = "The script is $words words, ${pyPercent0(Math.abs(ratio - 1))} off the target of $target.",
                ),
            )
        }
    }
    return flags
}

fun sectionConfidence(doc: DigestDoc) {
    for (section in doc.sections) {
        val sentences = section.intro + walkPoints(section.points).flatMap { it.sentences }
        val severities = sentences.flatMap { s -> s.flags.map { it.severity } }.toSet()
        section.confidence = when {
            "error" in severities -> "low"
            "warning" in severities -> "medium"
            else -> "high"
        }
    }
}

/** Apply judge labels {sentence_id: (label, reason)}; returns how many were flagged. */
fun applyJudge(doc: DigestDoc, verdicts: Map<String, Pair<String, String>>): Int {
    var flagged = 0
    for ((_, sentence) in doc.allSentences().toList()) {
        val (label, reason) = verdicts[sentence.id] ?: continue
        sentence.verdict = label
        sentence.flags = sentence.flags.filter { it.source != "judge" }.toMutableList()
        val severity = JUDGE_SEVERITY[label]
        if (!severity.isNullOrEmpty()) {
            flagged++
            sentence.flags.add(Flag(code = label, severity = severity, message = reason.ifEmpty { label.replace('_', ' ') }, source = "judge"))
        }
    }
    return flagged
}

fun needsRevision(sentence: Sentence): Boolean =
    !sentence.generated && !sentence.edited &&
        sentence.flags.any { it.code in FIXABLE && (it.severity == "error" || it.severity == "warning") }

fun summarize(
    doc: DigestDoc,
    judge: String,
    checked: Int,
    revised: Int,
    dropped: Int,
    whole: MutableList<Flag>,
    reviewGate: String,
): Verification {
    var errors = 0
    var warnings = 0
    var unsupported = 0
    for ((_, s) in doc.allSentences()) {
        for (f in s.flags) {
            if (f.severity == "error") errors++ else if (f.severity == "warning") warnings++
            if (f.code == "unsupported" || f.code == "misattributed" || f.code == "stance_error") unsupported++
        }
    }
    warnings += whole.count { it.severity == "warning" }
    val hold = reviewGate == "always_review" || errors > 0
    val parts = mutableListOf("$checked sentences checked", "judge: $judge")
    if (revised != 0 || dropped != 0) parts.add("$revised revised, $dropped dropped")
    parts.add("$errors errors, $warnings warnings")
    return Verification(
        checkedAt = iso(), judge = judge, sentencesChecked = checked, errors = errors, warnings = warnings,
        unsupported = unsupported, revised = revised, dropped = dropped, wholeDigest = whole, holdAudio = hold,
        summary = parts.joinToString("; ") + ".",
    )
}

/** Remove a sentence from wherever it is. Empty points and segments are removed too. */
fun removeSentence(doc: DigestDoc, sentenceId: String): Boolean {
    fun strip(items: MutableList<Sentence>): Boolean {
        val index = items.indexOfFirst { it.id == sentenceId }
        if (index < 0) return false
        items.removeAt(index)
        return true
    }

    if (strip(doc.tldr)) return true
    for (section in doc.sections) {
        if (strip(section.intro)) return true
        for (point in section.points.toList()) {
            if (strip(point.sentences)) {
                if (point.sentences.isEmpty()) section.points.remove(point)
                return true
            }
            for (sub in point.subPoints.toList()) {
                if (strip(sub.sentences)) {
                    if (sub.sentences.isEmpty()) point.subPoints.remove(sub)
                    return true
                }
            }
        }
    }
    val script = doc.script
    if (script != null) {
        for (chapter in script.chapters) {
            for (segment in chapter.segments.toList()) {
                if (strip(segment.sentences)) {
                    if (segment.sentences.isEmpty()) chapter.segments.remove(segment)
                    return true
                }
            }
        }
    }
    return false
}

fun findSentence(doc: DigestDoc, sentenceId: String): Sentence? = doc.allSentences().firstOrNull { it.second.id == sentenceId }?.second

fun speechPreview(doc: DigestDoc): String {
    val state = SpeechState()
    return doc.allSentences().filter { it.first.startsWith("script") }.joinToString(" ") { renderText(it.second, doc, "speech", state) }
}
