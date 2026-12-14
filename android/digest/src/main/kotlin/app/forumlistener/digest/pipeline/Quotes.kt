package app.forumlistener.digest.pipeline

import app.forumlistener.digest.S
import app.forumlistener.digest.cpLen
import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.isPySpace
import app.forumlistener.digest.pySplit
import app.forumlistener.digest.pyStrip

// Verbatim-quote verification shared by extraction and verification (listener/pipeline/quotes.py).

private val FOLD: Map<Int, String> = mapOf(
    '‘'.code to "'", '’'.code to "'", '‚'.code to "'", '‛'.code to "'", '′'.code to "'", '`'.code to "'",
    '“'.code to "\"", '”'.code to "\"", '„'.code to "\"", '″'.code to "\"",
    '–'.code to "-", '—'.code to "-", '−'.code to "-", ' '.code to " ",
)
private val ELLIPSIS_RE = Regex("[$S]*(?:\\.\\.\\.|…)[$S]*")
private val SENTENCE_RE = Regex("[^.!?\\n]+[.!?]*")
private val NON_SPACE_RE = Regex("[^$S]+")
const val MAX_QUOTE_WORDS = 25
const val BLOCK = "\u0000"

/**
 * The folded text (quote and dash styles folded, whitespace collapsed, lower case) and, for each
 * character appended, the code-point index it came from. As in Python, a character whose lower case is
 * two characters gets one index entry, so the two lists can drift apart (a known quirk).
 */
private fun foldWithMap(text: String): Pair<String, IntArray> {
    val out = ArrayList<String>()
    val index = ArrayList<Int>()
    var prevSpace = true
    var i = 0
    var cpIndex = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        val ch = FOLD[cp] ?: String(Character.toChars(cp))
        if (ch.length == 1 && isPySpace(ch[0])) {
            if (!prevSpace) {
                out.add(" ")
                index.add(cpIndex)
                prevSpace = true
            }
            cpIndex++
            continue
        }
        out.add(pyLower(ch))
        index.add(cpIndex)
        prevSpace = false
        cpIndex++
    }
    while (out.isNotEmpty() && out.last() == " ") {
        out.removeAt(out.size - 1)
        index.removeAt(index.size - 1)
    }
    return out.joinToString("") to index.toIntArray()
}

/** The text with excluded spans (quotes of others) blocked out, same length (in code points) as the input. */
fun ownWords(text: String, exclude: List<List<Int>>): String {
    if (exclude.isEmpty()) return text
    val chars = text.codePoints().toArray()
    for (span in exclude) {
        for (i in maxOf(0, span[0]) until minOf(chars.size, span[1])) chars[i] = 0
    }
    return String(chars, 0, chars.size)
}

/**
 * The exact substring of [text] (outside [exclude]) that matches [quote], or null.
 *
 * Matching ignores case, whitespace and quote/dash styles. With [fuzzy], a near-identical sentence
 * (≥ 92% similar) is accepted and the original wording returned instead.
 */
fun findQuote(quote: String?, text: String?, exclude: List<List<Int>>? = null, fuzzy: Boolean = true): String? {
    if (quote.isNullOrEmpty() || text.isNullOrEmpty()) return null
    var q = pyStrip(pyStrip(unbracket(quote)).trim('"', '“', '”'))
    if (q.isEmpty()) return null
    val parts = ELLIPSIS_RE.split(q).filter { pyStrip(it).isNotEmpty() }
    if (parts.size > 1) {
        q = parts.maxByFirst { cpLen(it) }
        if (pySplit(q).size < 5) return null
    } else if (parts.isNotEmpty()) {
        q = parts[0] // a leading or trailing ellipsis only marks a truncated quote
    }
    val haystack = ownWords(text, exclude ?: emptyList())
    val (folded, index) = foldWithMap(haystack)
    val needle = foldWithMap(q).first
    if (needle.isEmpty()) return null
    val pos = pyFind(folded, needle)
    if (pos >= 0) {
        val start = index[pos]
        val end = index[pos + cpLen(needle) - 1] + 1
        val found = cpSlice(text, start, end)
        return if (cpSlice(haystack, start, end).contains(BLOCK)) null else limitWords(found)
    }
    if (!fuzzy) return null
    var best: String? = null
    var bestRatio = 0.0
    for (m in SENTENCE_RE.findAll(haystack)) {
        val candidate = pyStrip(m.value)
        if (candidate.isEmpty() || candidate.contains(BLOCK)) continue
        val foldedCandidate = foldWithMap(candidate).first
        val ratio = SequenceMatcher(needle, foldedCandidate).ratio()
        if (ratio > bestRatio) {
            best = candidate
            bestRatio = ratio
        }
    }
    if (best != null && bestRatio >= 0.92) return limitWords(best)
    return null
}

/** max(items, key=...): the first item with the largest key. */
internal fun <T> List<T>.maxByFirst(key: (T) -> Int): T {
    var best = this[0]
    var bestKey = key(best)
    for (i in 1 until size) {
        val k = key(this[i])
        if (k > bestKey) {
            best = this[i]
            bestKey = k
        }
    }
    return best
}

private fun limitWords(text: String): String {
    val words = pySplit(text)
    if (words.size <= MAX_QUOTE_WORDS) return pyStrip(text)
    // Keep a verbatim prefix of at most MAX_QUOTE_WORDS words.
    var count = 0
    var cut = text.length
    for (m in NON_SPACE_RE.findAll(text)) {
        count++
        if (count == MAX_QUOTE_WORDS) {
            cut = m.range.last + 1
            break
        }
    }
    return text.substring(0, cut).trimEnd(',', ';', ':', '—', '-', ' ')
}

fun quoteInText(quote: String, text: String, exclude: List<List<Int>>? = null): Boolean =
    findQuote(quote, text, exclude, fuzzy = false) != null

/**
 * difflib.SequenceMatcher(None, a, b) (autojunk on) over code points: only [ratio] is needed. The
 * matching follows CPython's algorithm exactly, since the ratio depends on which blocks it finds.
 */
class SequenceMatcher(a: String, b: String) {
    private val a: IntArray = a.codePoints().toArray()
    private val b: IntArray = b.codePoints().toArray()
    private val b2j = HashMap<Int, IntArray>()

    init {
        val lists = LinkedHashMap<Int, ArrayList<Int>>()
        for ((j, elt) in this.b.withIndex()) lists.getOrPut(elt) { ArrayList() }.add(j)
        val n = this.b.size
        if (n >= 200) {
            val ntest = n / 100 + 1
            lists.entries.removeIf { it.value.size > ntest }
        }
        for ((elt, idxs) in lists) b2j[elt] = idxs.toIntArray()
    }

    private fun findLongestMatch(alo: Int, ahi: Int, blo: Int, bhi: Int): IntArray {
        var besti = alo
        var bestj = blo
        var bestsize = 0
        var j2len = HashMap<Int, Int>()
        for (i in alo until ahi) {
            val newj2len = HashMap<Int, Int>()
            val js = b2j[a[i]]
            if (js != null) {
                for (j in js) {
                    if (j < blo) continue
                    if (j >= bhi) break
                    val k = (j2len[j - 1] ?: 0) + 1
                    newj2len[j] = k
                    if (k > bestsize) {
                        besti = i - k + 1
                        bestj = j - k + 1
                        bestsize = k
                    }
                }
            }
            j2len = newj2len
        }
        // No junk: extend the best match by equal (popular) elements on each end.
        while (besti > alo && bestj > blo && a[besti - 1] == b[bestj - 1]) {
            besti--
            bestj--
            bestsize++
        }
        while (besti + bestsize < ahi && bestj + bestsize < bhi && a[besti + bestsize] == b[bestj + bestsize]) {
            bestsize++
        }
        return intArrayOf(besti, bestj, bestsize)
    }

    /** The total size of the matching blocks. */
    private fun matches(): Int {
        val queue = ArrayDeque<IntArray>()
        queue.addLast(intArrayOf(0, a.size, 0, b.size))
        var total = 0
        while (queue.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = queue.removeLast()
            val (i, j, k) = findLongestMatch(alo, ahi, blo, bhi)
            if (k != 0) {
                total += k
                if (alo < i && blo < j) queue.addLast(intArrayOf(alo, i, blo, j))
                if (i + k < ahi && j + k < bhi) queue.addLast(intArrayOf(i + k, ahi, j + k, bhi))
            }
        }
        return total
    }

    fun ratio(): Double {
        val length = a.size + b.size
        return if (length != 0) 2.0 * matches() / length else 1.0
    }
}
