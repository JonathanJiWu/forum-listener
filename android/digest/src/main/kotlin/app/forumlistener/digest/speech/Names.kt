package app.forumlistener.digest.speech

import app.forumlistener.digest.cpLen
import app.forumlistener.digest.pyStrip

// Speakable forms of usernames, subreddit names and web domains (listener/tts/speech.py).

// ------------------------------------------------------------------ domains
internal val DOMAIN_NAMES: Map<String, String> = mapOf(
    "youtube.com" to "YouTube", "youtu.be" to "YouTube", "reddit.com" to "Reddit", "redd.it" to "Reddit",
    "wikipedia.org" to "Wikipedia", "imgur.com" to "Imgur", "github.com" to "GitHub",
    "twitter.com" to "Twitter", "x.com" to "X", "google.com" to "Google", "amazon.com" to "Amazon",
    "nytimes.com" to "the New York Times", "bbc.co.uk" to "the BBC", "bbc.com" to "the BBC",
    "archive.org" to "the Internet Archive", "instagram.com" to "Instagram",
    "facebook.com" to "Facebook", "tiktok.com" to "TikTok", "stackoverflow.com" to "Stack Overflow",
    "theguardian.com" to "the Guardian", "washingtonpost.com" to "the Washington Post",
)
internal val STRIP_SUBDOMAINS: Set<String> = setOf("www", "m", "mobile", "old", "new", "np", "i", "v", "en", "amp")

/** "example dot com", or a familiar name ("YouTube", "Wikipedia") for well-known sites. */
fun spokenDomain(host: String): String {
    val cleaned = pyStrip(pyLower(host)).trim('.').split("@").last().split(":")[0]
    var labels = cleaned.split(".").filter { it.isNotEmpty() }
    while (labels.size > 2 && labels[0] in STRIP_SUBDOMAINS) labels = labels.drop(1)
    for (i in 0 until labels.size - 1) {
        val known = DOMAIN_NAMES[labels.subList(i, labels.size).joinToString(".")]
        if (!known.isNullOrEmpty()) return known
    }
    return labels.joinToString(" dot ") { it.replace("-", " ") }.ifEmpty { "a website" }
}

// --------------------------------------------------------------- subreddits
/** _CAMEL_TOKEN_RE: "TheRealDJ" → The, Real, DJ; digits and other letters stay together. */
internal val CAMEL_TOKEN_RE = pyRegex("""[A-Z]+(?=[A-Z][a-z])|[A-Z]?[a-z]+|[A-Z]+|\p{Nd}+|[\p{L}\p{Nl}\p{No}]+""")

private val SUBREDDIT_PREFIX_RE = pyRegex("^/?[Rr]/")
private val UNDERSCORES_RE = pyRegex("_+")

internal fun camelTokens(text: String): List<String> = CAMEL_TOKEN_RE.findAll(text).map { it.value }.toList()

/** "AskHistorians" → "Ask Historians" (lexicon entries win, ignoring case). */
fun speakableSubreddit(name: String, lexicon: Map<String, String>? = null): String {
    val bare = SUBREDDIT_PREFIX_RE.sub(pyStrip(name), "")
    lookupName(bare, mergedLexicon(lexicon), "r")?.let { return it }
    val words = ArrayList<String>()
    for (part in bare.split(UNDERSCORES_RE)) words.addAll(camelTokens(part))
    return words.joinToString(" ").ifEmpty { bare }
}

// ---------------------------------------------------------------- usernames
internal val VOWELS: Set<Char> = "aeiouy".toSet()
internal val DIGRAPHS: List<String> = listOf("tch", "th", "sh", "ch", "ph", "gh", "ck", "ng", "wh", "qu", "sch")
internal val NO_VOWEL_WORDS: Set<String> = setOf(
    "mr", "mrs", "ms", "dr", "st", "jr", "sr", "hmm", "shh", "brr", "pfft",
    "psst", "tsk", "nth", "tv", "pc", "dj", "mc", "bbq", "nyc", "grr",
)
internal val IMPOSSIBLE_BIGRAMS: Set<String> = setOf(
    "bx", "cj", "cv", "cx", "dx", "fq", "fx", "gq", "gx", "hx", "jc", "jf", "jg",
    "jq", "js", "jv", "jw", "jx", "jz", "kq", "kx", "mx", "px", "pz", "qb", "qc",
    "qd", "qf", "qg", "qh", "qj", "qk", "ql", "qm", "qn", "qp", "qs", "qt", "qv",
    "qw", "qx", "qy", "qz", "sx", "vb", "vf", "vh", "vj", "vm", "vp", "vq", "vt",
    "vw", "vx", "wx", "xj", "xx", "zj", "zq", "zx",
)

private val USER_PREFIX_RE = pyRegex("^/?[Uu]/")
private val USERNAME_RE = pyRegex("[A-Za-z0-9_-]{2,30}")
private val NAME_SEPARATORS_RE = pyRegex("[_-]+")
private val CONSONANT_CLUSTER_RE = pyRegex("[^aeiouy]+")

private fun consonantUnits(cluster: String): Int {
    var units = 0
    var i = 0
    while (i < cluster.length) {
        val digraph = DIGRAPHS.firstOrNull { cluster.startsWith(it, i) }
        i += digraph?.length ?: 1
        units++
    }
    return units
}

private fun pronounceable(word: String): Boolean {
    if (pyIsUpper(word) && cpLen(word) <= 5) return true  // an acronym, spelled out: DJ, NASA
    val w = pyLower(word)
    if (cpLen(w) == 1) return true
    if (w.none { it in VOWELS }) return w in NO_VOWEL_WORDS
    if ((0 until w.length - 1).any { w.substring(it, it + 2) in IMPOSSIBLE_BIGRAMS }) return false
    val clusters = CONSONANT_CLUSTER_RE.findAll(w).map { it.value }.toList()
    if (clusters.isEmpty()) return true
    // English words start with at most three consonants (str-, spl-).
    if (w[0] !in VOWELS && consonantUnits(clusters.first()) > 3) return false
    if (w[w.length - 1] !in VOWELS && consonantUnits(clusters.last()) > 4) return false
    return clusters.maxOf(::consonantUnits) <= 5
}

/**
 * A speakable form of a Reddit username, or null if it is random or unpronounceable.
 *
 * "Some_User123" → "Some User" (long trailing numbers are dropped, short ones kept: "Agent47" → "Agent 47").
 * Leetspeak, keyboard mashes and consonant soup give null; callers then fall back to a role ("a commenter").
 * Different names can map to the same spoken form, so a caller naming several people should check for
 * collisions.
 */
fun speakableUsername(name: String): String? {
    if (name.isEmpty()) return null
    val n = USER_PREFIX_RE.sub(pyStrip(name), "")
    if (!USERNAME_RE.matches(n)) return null  // also rejects "[deleted]"
    val tokens = ArrayList<String>()
    for (part in n.split(NAME_SEPARATORS_RE).filter { it.isNotEmpty() }) {
        val partTokens = camelTokens(part)
        for ((i, tok) in partTokens.withIndex()) {
            if (pyIsDigits(tok) && i > 0 && i < partTokens.size - 1) {
                val before = partTokens[i - 1]
                val after = partTokens[i + 1]
                if (cpLen(before) < 3 || cpLen(after) < 3 || pyIsDigits(before) || pyIsDigits(after)) {
                    return null  // digits inside a word: leetspeak or a random string
                }
            }
        }
        tokens.addAll(partTokens)
    }
    while (tokens.isNotEmpty() && pyIsDigits(tokens.last()) && cpLen(tokens.last()) >= 3) {
        tokens.removeAt(tokens.size - 1)  // "throwaway83726", "Mike1987": the number is noise when spoken
    }
    val words = tokens.filter { !pyIsDigits(it) }
    if (words.isEmpty() || tokens.any { pyIsDigits(it) && cpLen(it) > 4 }) return null
    if (words.size >= 3 && 2 * words.count { cpLen(it) == 1 } >= words.size) return null  // "a_b_c", "X_Y_Z"
    if (!words.all(::pronounceable)) return null
    return tokens.joinToString(" ")
}
