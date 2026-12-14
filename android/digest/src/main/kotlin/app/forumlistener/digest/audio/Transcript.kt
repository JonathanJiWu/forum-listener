package app.forumlistener.digest.audio

import app.forumlistener.digest.S
import app.forumlistener.digest.pyFloatRepr
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.speech.pyTitle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Transcript and chapter files (listener/audio/transcript.py): WebVTT with one cue per sentence, and
// Podcasting 2.0 JSON chapters.

const val CHAPTERS_VERSION = "1.2.0"
val SPEAKER_LABELS: Map<String, String> = mapOf("narrator" to "Narrator", "host_a" to "Host A", "host_b" to "Host B")

private val WHITESPACE_RUN = Regex("[$S]+")

/** "HH:MM:SS.mmm" (rounded to the millisecond, half to even as Python's round()). */
fun vttTimestamp(seconds: Double): String {
    val ms = maxOf(0L, pyRoundInt(seconds * 1000))
    val hours = ms / 3_600_000
    val minutes = ms % 3_600_000 / 60_000
    val secs = ms % 60_000 / 1000
    val millis = ms % 1000
    return "${pad(hours, 2)}:${pad(minutes, 2)}:${pad(secs, 2)}.${pad(millis, 3)}"
}

private fun pad(value: Long, width: Int): String = value.toString().padStart(width, '0')

private fun cueText(text: String): String =
    pyStrip(WHITESPACE_RUN.replace(text, " ")).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun cueId(raw: String, used: MutableSet<String>): String {
    val base = pyStrip(WHITESPACE_RUN.replace(raw, " ").replace("-->", "→")).ifEmpty { "cue" }
    var cueId = base
    var n = 2
    while (cueId in used) {
        cueId = "$base-$n"
        n++
    }
    used.add(cueId)
    return cueId
}

/**
 * WebVTT with one cue per spoken sentence; the cue id is the sentence id.
 *
 * Sentences that produced no audio (start == end) get no cue. With several speakers (or
 * [voiceTags] = true), cues carry a voice span such as `<v Host A>`.
 */
fun buildVtt(sentences: List<SentenceTiming>, voiceTags: Boolean? = null): String {
    val tags = voiceTags ?: (sentences.map { it.speaker }.toSet().size > 1)
    val lines = mutableListOf("WEBVTT", "")
    val used = HashSet<String>()
    for (s in sentences) {
        val startMs = pyRoundInt(s.start * 1000)
        val endMs = pyRoundInt(s.end * 1000)
        var text = cueText(s.text)
        if (endMs <= startMs || text.isEmpty()) continue
        if (tags) {
            val label = SPEAKER_LABELS[s.speaker] ?: pyTitle(s.speaker.replace("_", " "))
            text = "<v ${cueText(label)}>$text"
        }
        lines += listOf(cueId(s.id, used), "${vttTimestamp(s.start)} --> ${vttTimestamp(s.end)}", text, "")
    }
    return lines.joinToString("\n")
}

/** Podcasting 2.0 JSON chapters (version 1.2.0). Times are rounded to the millisecond. */
fun buildChaptersJson(
    chapters: List<ChapterMark>,
    title: String? = null,
    author: String? = null,
    podcastName: String? = null,
    fileName: String? = null,
): JsonObject {
    val doc = LinkedHashMap<String, JsonElement>()
    doc["version"] = JsonPrimitive(CHAPTERS_VERSION)
    if (!author.isNullOrEmpty()) doc["author"] = JsonPrimitive(author)
    if (!title.isNullOrEmpty()) doc["title"] = JsonPrimitive(title)
    if (!podcastName.isNullOrEmpty()) doc["podcastName"] = JsonPrimitive(podcastName)
    if (!fileName.isNullOrEmpty()) doc["fileName"] = JsonPrimitive(fileName)
    doc["chapters"] = JsonArray(
        chapters.map { c ->
            JsonObject(
                linkedMapOf(
                    "startTime" to JsonPrimitive(pyRound(c.start, 3)),
                    "endTime" to JsonPrimitive(pyRound(c.end, 3)),
                    "title" to JsonPrimitive(c.title),
                ),
            )
        },
    )
    return JsonObject(doc)
}

/**
 * `json.dumps(value, ensure_ascii=False, indent=2) + "\n"`: the chapters file exactly as Python writes it.
 * Numbers with a fraction or an exponent are written as Python's repr(float) writes them.
 */
fun chaptersJsonText(doc: JsonObject): String = StringBuilder().also { writeIndented(doc, it, 0) }.append('\n').toString()

private fun writeIndented(value: JsonElement, out: StringBuilder, depth: Int) {
    when (value) {
        is JsonNull -> out.append("null")
        is JsonObject -> {
            if (value.isEmpty()) {
                out.append("{}")
                return
            }
            out.append('{')
            value.entries.forEachIndexed { i, (key, item) ->
                if (i > 0) out.append(',')
                newline(out, depth + 1)
                writeJsonString(key, out)
                out.append(": ")
                writeIndented(item, out, depth + 1)
            }
            newline(out, depth)
            out.append('}')
        }
        is JsonArray -> {
            if (value.isEmpty()) {
                out.append("[]")
                return
            }
            out.append('[')
            value.forEachIndexed { i, item ->
                if (i > 0) out.append(',')
                newline(out, depth + 1)
                writeIndented(item, out, depth + 1)
            }
            newline(out, depth)
            out.append(']')
        }
        is JsonPrimitive -> when {
            value.isString -> writeJsonString(value.content, out)
            value.content == "true" || value.content == "false" -> out.append(value.content)
            value.content.any { it == '.' || it == 'e' || it == 'E' } -> out.append(pyFloatRepr(value.content.toDouble()))
            else -> out.append(value.content)
        }
    }
}

private fun newline(out: StringBuilder, depth: Int) {
    out.append('\n')
    repeat(depth * 2) { out.append(' ') }
}

/** A JSON string as Python's json module writes it with ensure_ascii=False. */
private fun writeJsonString(text: String, out: StringBuilder) {
    out.append('"')
    for (c in text) {
        when (c) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            else -> if (c < ' ') out.append("\\u").append(c.code.toString(16).padStart(4, '0')) else out.append(c)
        }
    }
    out.append('"')
}
