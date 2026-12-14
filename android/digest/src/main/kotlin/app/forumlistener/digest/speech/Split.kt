package app.forumlistener.digest.speech

import app.forumlistener.digest.S
import app.forumlistener.digest.cpLen
import app.forumlistener.digest.pyStrip

// split_for_synthesis() of listener/tts/speech.py. Lengths are counted in code points, as Python does.

/** Where a long sentence may be cut, gentlest first, with the pause (seconds) to put after a cut there. */
private val SPLIT_LEVELS: List<Pair<Regex, Double>> = listOf(
    pyRegex("""(?<=[.!?…])[$S]+""") to 0.25,
    pyRegex("""(?<=[;:—])[$S]+""") to 0.15,
    pyRegex("""(?<=,)[$S]+""") to 0.12,
    pyRegex("""[$S]+""") to 0.05,
)

/**
 * Splits a long sentence into pieces of at most [maxChars] characters, cutting at the gentlest boundary
 * available. Returns (piece, pause in seconds to put after it); the last pause is 0.
 *
 * Python fails (ValueError or IndexError) when text needs splitting and [maxChars] is not positive; this
 * throws IllegalArgumentException then.
 */
fun splitForSynthesis(text: String, maxChars: Int = 400): List<Pair<String, Double>> {
    val stripped = pyStrip(text)
    if (cpLen(stripped) <= maxChars) return if (stripped.isEmpty()) emptyList() else listOf(stripped to 0.0)
    require(maxChars > 0) { "maxChars must be positive, got $maxChars" }
    val pieces = splitPiece(stripped, 0, maxChars)
    pieces[pieces.size - 1] = pieces.last().first to 0.0
    return pieces
}

private fun splitPiece(piece: String, level: Int, maxChars: Int): MutableList<Pair<String, Double>> {
    if (cpLen(piece) <= maxChars) return mutableListOf(piece to 0.0)
    if (level >= SPLIT_LEVELS.size) {
        // No boundary left: hard cuts every maxChars characters.
        val out = ArrayList<Pair<String, Double>>()
        var start = 0
        var remaining = cpLen(piece)
        while (remaining > 0) {
            val count = minOf(maxChars, remaining)
            val end = piece.offsetByCodePoints(start, count)
            out.add(piece.substring(start, end) to 0.0)
            start = end
            remaining -= count
        }
        return out
    }
    val (pattern, pause) = SPLIT_LEVELS[level]
    val atoms = pattern.split(piece).filter { it.isNotEmpty() }
    if (atoms.size == 1) return splitPiece(piece, level + 1, maxChars)
    val out = ArrayList<Pair<String, Double>>()
    var current = ""
    var currentLength = 0
    for (atom in atoms) {
        val atomLength = cpLen(atom)
        if (current.isNotEmpty() && currentLength + 1 + atomLength > maxChars) {
            out.addAll(splitPiece(current, level + 1, maxChars))
            out[out.size - 1] = out.last().first to maxOf(out.last().second, pause)
            current = atom
            currentLength = atomLength
        } else if (current.isNotEmpty()) {
            current = "$current $atom"
            currentLength += 1 + atomLength
        } else {
            current = atom
            currentLength = atomLength
        }
    }
    if (current.isNotEmpty()) out.addAll(splitPiece(current, level + 1, maxChars))
    return out
}
