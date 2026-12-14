package app.forumlistener.digest.audio

import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The contract between the writing pipeline and audio production (listener/audio/types.py), and the
// speech engine interface (listener/tts/base.py). The pipeline turns a listening script into an
// [EpisodeSpec] (placeholders already rendered for speech) and [renderEpisode] turns that into a WAV file
// with chapters and a sentence-level transcript.

val SPEAKERS: List<String> = listOf("narrator", "host_a", "host_b")

/**
 * A text-to-speech engine: turns one piece of text into mono samples in [-1, 1] at [sampleRate].
 * Implementations must be safe to call from the thread that runs [renderEpisode].
 */
interface SpeechSynthesizer {
    val name: String
    val sampleRate: Int

    /** Voice names accepted by [synthesize]. */
    fun voices(): List<String>

    /** The default voice for each speaker role: keys "narrator", "host_a" and "host_b". */
    fun defaultVoices(): Map<String, String>

    /** Speak [text] with [voice] at [speed] (0.5 to 2.0). Blank text gives an empty array. */
    fun synthesize(text: String, voice: String, speed: Double): FloatArray
}

/** An engine was misconfigured or refused its input (Python's TTSError): an unknown voice, a bad speed. */
class TtsException(message: String) : RuntimeException(message)

/** [renderEpisode] stopped because its `cancelled` callback returned true. */
class RenderCancelledException : CancellationException("The episode render was cancelled")

data class SpokenSentence(
    /** Stable sentence id from the script, e.g. "s14". */
    val id: String,
    /** What the transcript shows. */
    val text: String,
    /** What to synthesize, before generic speech normalization (blank: [text] is spoken). */
    val speak: String,
)

data class SpokenSegment(val id: String, val speaker: String, val sentences: List<SpokenSentence>)

data class SpokenChapter(val id: String, val title: String, val segments: List<SpokenSegment>)

data class EpisodeSpec(
    val title: String,
    val description: String,
    val chapters: List<SpokenChapter>,
    /** Speaker → engine voice name. */
    val voices: Map<String, String> = emptyMap(),
    val speed: Double = 1.0,
    /** A short generated chime at the start, between chapters and at the end. */
    val chime: Boolean = true,
    /** E.g. the thread URL (Python writes it to the MP3's ID3 comment; a WAV has no tags). */
    val comment: String? = null,
    /** Extra pronunciations, term → spoken form, merged over the default lexicon. */
    val lexicon: Map<String, String> = emptyMap(),
    /** Written to the chapters JSON as "author". */
    val artist: String = "Forum Listener",
    /** Written to the chapters JSON as "podcastName". */
    val album: String = "Forum Listener",
)

/** A sentence's place in the audio, in seconds. JSON as Python's dataclasses.asdict(). */
@Serializable
data class SentenceTiming(
    val id: String,
    @SerialName("chapter_id") val chapterId: String,
    @SerialName("segment_id") val segmentId: String,
    val speaker: String,
    val start: Double,
    val end: Double,
    val text: String,
)

/** A chapter's place in the audio, in seconds. JSON as Python's dataclasses.asdict(). */
@Serializable
data class ChapterMark(val id: String, val title: String, val start: Double, val end: Double)

data class EpisodeResult(
    val audioFile: File,
    val vttFile: File?,
    val chaptersFile: File?,
    val durationS: Double,
    val sizeBytes: Long,
    val mime: String,
    val engine: String,
    val voices: Map<String, String>,
    /** Python measures the encoded MP3; there is no loudness normalization here, so this is null. */
    val loudnessLufs: Double?,
    val chapters: List<ChapterMark>,
    val sentences: List<SentenceTiming>,
    /** No synthesis cache here: always 0, and [cacheMisses] counts the calls to the engine. */
    val cacheHits: Int,
    val cacheMisses: Int,
)

/**
 * {"chapters": [...], "sentences": [...]}, each item as Python's dataclasses.asdict() writes it (the
 * timings that listener/jobs.py stores next to an episode).
 */
fun timingsJson(result: EpisodeResult): JsonObject = JsonObject(
    linkedMapOf(
        "chapters" to JsonArray(result.chapters.map { it.toJson() }),
        "sentences" to JsonArray(result.sentences.map { it.toJson() }),
    ),
)

internal fun ChapterMark.toJson(): JsonObject = JsonObject(
    linkedMapOf(
        "id" to JsonPrimitive(id), "title" to JsonPrimitive(title),
        "start" to JsonPrimitive(start), "end" to JsonPrimitive(end),
    ),
)

internal fun SentenceTiming.toJson(): JsonObject = JsonObject(
    linkedMapOf(
        "id" to JsonPrimitive(id), "chapter_id" to JsonPrimitive(chapterId),
        "segment_id" to JsonPrimitive(segmentId), "speaker" to JsonPrimitive(speaker),
        "start" to JsonPrimitive(start), "end" to JsonPrimitive(end), "text" to JsonPrimitive(text),
    ),
)
