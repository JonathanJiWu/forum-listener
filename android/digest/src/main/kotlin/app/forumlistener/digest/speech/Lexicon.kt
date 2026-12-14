package app.forumlistener.digest.speech

import app.forumlistener.digest.PY_STRING_ORDER
import app.forumlistener.digest.W
import app.forumlistener.digest.cpLen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The pronunciation lexicon of listener/tts/speech.py. The default one is listener/data/lexicon.json,
// shipped as a resource of this package (tools/parity_speech.py keeps the copy the same).

private val defaultLexicon: Map<String, String> by lazy { parseLexicon(speechResource("lexicon.json")) }

/** The terms of a lexicon file: {"terms": {term: spoken}} (or a bare object), without "_" keys or non-strings. */
internal fun parseLexicon(raw: String): Map<String, String> {
    val data = Json.parseToJsonElement(raw) as? JsonObject ?: return emptyMap()
    val terms = data["terms"] ?: data
    val out = LinkedHashMap<String, String>()
    if (terms is JsonObject) {
        for ((key, value) in terms) {
            if (value is JsonPrimitive && value.isString && key.isNotEmpty() && !key.startsWith("_")) {
                out[key] = value.content
            }
        }
    }
    return out
}

/** The default pronunciations from listener/data/lexicon.json (a copy). */
fun loadDefaultLexicon(): Map<String, String> = LinkedHashMap(defaultLexicon)

/** The default lexicon with [lexicon] merged over it (dict.update: new keys go last). */
internal fun mergedLexicon(lexicon: Map<String, String>?): Map<String, String> {
    val merged = LinkedHashMap(defaultLexicon)
    lexicon?.forEach { (key, value) -> if (key.isNotEmpty()) merged[key] = value }
    return merged
}

// functools.lru_cache(maxsize=64) on the sorted keys.
private val lexiconPatterns = object : LinkedHashMap<List<String>, Regex>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<String>, Regex>): Boolean = size > 64
}

private fun lexiconPattern(keys: List<String>): Regex? {
    if (keys.isEmpty()) return null
    synchronized(lexiconPatterns) {
        lexiconPatterns[keys]?.let { return it }
        // Longest terms first (a stable sort, as Python's sorted(..., reverse=True) is).
        val alternatives = keys.sortedByDescending(::cpLen).joinToString("|") { Regex.escape(it) }
        return pyRegex("(?<![$W])(?:$alternatives)(?![$W])").also { lexiconPatterns[keys] = it }
    }
}

/** Case-sensitive, whole-word replacement of the lexicon's terms. */
internal fun applyLexicon(text: String, lexicon: Map<String, String>): String {
    val pattern = lexiconPattern(lexicon.keys.sortedWith(PY_STRING_ORDER)) ?: return text
    return pattern.replace(text) { m ->
        val term = m.value
        val spoken = lexicon.getValue(term)
        if (pyIsUpper(firstCodePoint(term)) && atSentenceStart(text, m.range.first)) cap(spoken) else spoken
    }
}

/** Lexicon entry for a subreddit or user name: "r/Name", "Name", then ignoring case. */
internal fun lookupName(name: String, lexicon: Map<String, String>, prefix: String): String? {
    for (key in listOf("$prefix/$name", name)) {
        lexicon[key]?.let { return it }
    }
    val folded = pyCasefold(name)
    for ((key, value) in lexicon) {
        val bare = if (pyLower(key).startsWith("$prefix/")) key.substring(2) else key
        if (pyCasefold(bare) == folded) return value
    }
    return null
}

/** True when [pos] starts a sentence: only spaces, quotes, "(" or newlines since the last .!?… (or none). */
internal fun atSentenceStart(text: CharSequence, pos: Int): Boolean {
    var i = pos
    while (i > 0 && text[i - 1] in " \"'(\n") i--
    return i == 0 || text[i - 1] in ".!?…"
}

/** The phrase with its first character upper-cased (full mapping, as Python's str.upper()). */
internal fun cap(phrase: String): String {
    if (phrase.isEmpty()) return phrase
    val first = Character.charCount(phrase.codePointAt(0))
    return pyUpper(phrase.substring(0, first)) + phrase.substring(first)
}
