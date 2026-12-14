package app.forumlistener.digest.audio

import app.forumlistener.digest.cpSlice
import app.forumlistener.digest.pyFloatRepr
import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.speech.normalizeForSpeech
import app.forumlistener.digest.speech.pyStrRepr
import app.forumlistener.digest.speech.splitForSynthesis
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

// The timeline of listener/audio/assemble.py: everything render_episode() does before ffmpeg.
//
// Each sentence is normalized for speech, synthesized and placed on a timeline with pauses: about 250 ms
// between sentences, 600 ms between segments and 1.2 s at chapter breaks, with a chime there and at both
// ends when spec.chime is set. Sentence and chapter times come from exact sample offsets, so the
// transcript stays in sync. The speech is brought to SPEECH_RMS_DBFS (limited so that no peak passes
// 0.97) and the timeline is written as a mono 16-bit WAV at the engine's sample rate, next to
// <basename>.vtt and <basename>.chapters.json.
//
// Where Python goes on (ffmpeg's two-pass loudnorm to -16 LUFS, MP3 encoding at 44.1 kHz, ID3 tags), this
// stops: the WAV holds exactly the samples that Python hands to ffmpeg. Long episodes are not held in
// memory: the speech is spooled to a temporary file of floats in the output directory and the WAV is
// written in a second pass, once the gain is known.

const val LEAD_IN_S = 0.30
const val LEAD_OUT_S = 0.60
const val AFTER_INTRO_CHIME_S = 0.50
const val BEFORE_OUTRO_CHIME_S = 0.80
const val SENTENCE_PAUSE_S = 0.25
const val SEGMENT_PAUSE_S = 0.60

/** Split around the chapter chime. */
const val CHAPTER_PAUSE_S = 1.20

/** Longer sentences are synthesized in pieces. */
const val MAX_CHUNK_CHARS = 400

/** The speech level, so that the chimes sit below it. */
const val SPEECH_RMS_DBFS = -20.0

const val MIN_SPEED = 0.5
const val MAX_SPEED = 2.0

/** A speed between 0.5 and 2.0, or [TtsException]. */
fun checkSpeed(speed: Double): Double {
    if (!(speed >= MIN_SPEED && speed <= MAX_SPEED)) {
        val shown = when {
            speed.isNaN() -> "nan"
            speed.isInfinite() -> if (speed > 0) "inf" else "-inf"
            else -> pyFloatRepr(speed)
        }
        throw TtsException("Speed must be between $MIN_SPEED and $MAX_SPEED, got $shown")
    }
    return speed
}

/** The voice to use for a speaker role: an override, else the engine's default for the role or the narrator. */
fun voiceFor(synth: SpeechSynthesizer, speaker: String, overrides: Map<String, String>? = null): String {
    overrides?.get(speaker)?.let { if (it.isNotEmpty()) return it }
    val defaults = synth.defaultVoices()
    return defaults[speaker]?.takeIf { it.isNotEmpty() } ?: defaults.getValue("narrator")
}

/** A valid voice name (the narrator default for null or ""), or [TtsException]. */
fun checkVoice(synth: SpeechSynthesizer, voice: String?): String {
    if (voice.isNullOrEmpty()) return synth.defaultVoices().getValue("narrator")
    val available = synth.voices()
    if (voice !in available) {
        val shown = available.take(30).joinToString(", ") + if (available.size > 30) ", …" else ""
        throw TtsException("Unknown ${synth.name} voice ${pyStrRepr(voice)}. Available voices: $shown")
    }
    return voice
}

/** Engine output made safe: NaN and infinities become 0 and samples are clipped to [-1, 1]. */
fun asMonoFloat32(samples: FloatArray): FloatArray = FloatArray(samples.size) {
    val v = samples[it]
    if (v.isNaN() || v.isInfinite()) 0f else v.coerceIn(-1f, 1f)
}

/** Cuts leading and trailing near-silence, keeping a short pad. */
fun trimSilence(
    audio: FloatArray,
    sampleRate: Int,
    relDb: Double = -45.0,
    floor: Double = 3e-4,
    padS: Double = 0.015,
): FloatArray {
    if (audio.isEmpty()) return audio
    var peakF = 0f
    for (v in audio) peakF = maxOf(peakF, abs(v))
    val peak = peakF.toDouble()
    if (peak <= floor) return FloatArray(0)
    // numpy compares the float samples with the threshold rounded to float.
    val threshold = maxOf(floor, peak * Math.pow(10.0, relDb / 20)).toFloat()
    var first = -1
    var last = -1
    for (i in audio.indices) {
        if (abs(audio[i]) > threshold) {
            if (first < 0) first = i
            last = i
        }
    }
    if (first < 0) return FloatArray(0)  // only when the peak is within a float step of the floor
    val pad = (padS * sampleRate).toInt()
    return audio.copyOfRange(maxOf(0, first - pad), minOf(audio.size, last + pad + 1))
}

/** Raised-cosine fades of [fadeS] at both ends, against clicks. */
fun fadeEdges(audio: FloatArray, sampleRate: Int, fadeS: Double = 0.004): FloatArray {
    val n = minOf(audio.size / 2, (fadeS * sampleRate).toInt())
    if (n <= 0) return audio
    val out = audio.copyOf()
    val ramp = FloatArray(n) { (0.5 - 0.5 * cos(PI * it / n)).toFloat() }
    for (k in 0 until n) out[k] *= ramp[k]
    for (k in 0 until n) out[out.size - n + k] *= ramp[n - 1 - k]
    return out
}

/**
 * The powers of 20 ms frames of speech (each piece cut into whole frames from its start), and the RMS of
 * those that are not near silence, computed as numpy computes it (pairwise sums).
 */
internal class FramePowers(sampleRate: Int) {
    private val frame = maxOf(1, (0.02 * sampleRate).toInt())
    private val squares = DoubleArray(frame)
    private var powers = DoubleArray(1024)
    private var size = 0

    fun add(piece: FloatArray) {
        val usable = piece.size / frame * frame
        var start = 0
        while (start < usable) {
            for (k in 0 until frame) {
                val v = piece[start + k].toDouble()
                squares[k] = v * v
            }
            if (size == powers.size) powers = powers.copyOf(size * 2)
            powers[size++] = pairwiseSum(squares, 0, frame) / frame
            start += frame
        }
    }

    fun rms(): Double {
        if (size == 0) return 0.0
        var max = powers[0]
        for (i in 1 until size) if (powers[i] > max) max = powers[i]
        val gate = max * Math.pow(10.0, -45.0 / 10)
        val active = DoubleArray(size)
        var n = 0
        for (i in 0 until size) if (powers[i] > gate) active[n++] = powers[i]
        return if (n > 0) Math.sqrt(pairwiseSum(active, 0, n) / n) else 0.0
    }
}

/** RMS of the speech over 20 ms frames that are not near silence. */
internal fun activeRms(pieces: List<FloatArray>, sampleRate: Int): Double =
    FramePowers(sampleRate).apply { pieces.forEach(::add) }.rms()

/** The gain that brings speech of [rms] to SPEECH_RMS_DBFS, lowered so that [peak] stays at or below 0.97. */
internal fun speechGain(rms: Double, peak: Double): Double {
    var gain = if (rms > 0) Math.pow(10.0, SPEECH_RMS_DBFS / 20) / rms else 1.0
    if (peak * gain > 0.97) gain = 0.97 / peak
    return gain
}

private fun validateBasename(basename: String): String {
    if (basename.isEmpty() || basename == "." || basename == ".." || basename.any { it == '/' || it == '\\' || it == '\u0000' }) {
        throw IllegalArgumentException("basename must be a plain file name, got ${pyStrRepr(basename)}")
    }
    return basename
}

private fun resolveVoices(spec: EpisodeSpec, synth: SpeechSynthesizer): Map<String, String> {
    val voices = LinkedHashMap<String, String>()
    for (chapter in spec.chapters) {
        for (segment in chapter.segments) {
            if (segment.speaker !in voices) {
                voices[segment.speaker] = checkVoice(synth, voiceFor(synth, segment.speaker, spec.voices))
            }
        }
    }
    return voices
}

private class Line(val text: String, val spoken: String)

/** Speech samples spooled to a file of native-order floats, read back once in order. */
private class FloatSpool(private val file: File) : Closeable {
    private val channel: FileChannel = FileChannel.open(
        file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.READ, StandardOpenOption.WRITE,
    )
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(1 shl 16).order(ByteOrder.nativeOrder())

    fun write(samples: FloatArray) {
        for (s in samples) {
            if (buffer.remaining() < 4) flush()
            buffer.putFloat(s)
        }
    }

    private fun flush() {
        buffer.flip()
        while (buffer.hasRemaining()) channel.write(buffer)
        buffer.clear()
    }

    fun rewind() {
        flush()
        channel.position(0)
        buffer.limit(0)
    }

    fun read(): Float {
        if (buffer.remaining() < 4) {
            buffer.compact()
            while (buffer.position() < 4) {
                if (channel.read(buffer) < 0) throw IOException("speech spool ended early")
            }
            buffer.flip()
        }
        return buffer.getFloat()
    }

    override fun close() {
        try {
            channel.close()
        } finally {
            file.delete()
        }
    }
}

/** The episode as a list of pieces: silences, chimes and speech (whose samples are in the spool). */
private class Timeline(val sampleRate: Int, private val spool: FloatSpool) {
    sealed class Item {
        class Silence(val count: Long) : Item()
        class Chime(val audio: FloatArray) : Item()
        class Speech(val count: Int) : Item()
    }

    val items = ArrayList<Item>()
    var length = 0L
        private set
    val powers = FramePowers(sampleRate)
    var peak = 0.0
        private set

    fun silence(seconds: Double) {
        val n = pyRoundInt(maxOf(0.0, seconds) * sampleRate)
        if (n != 0L) {
            items.add(Item.Silence(n))
            length += n
        }
    }

    fun chime(audio: FloatArray) {
        if (audio.isNotEmpty()) {
            items.add(Item.Chime(audio))
            length += audio.size
        }
    }

    /** Adds speech and returns its (start, end) in samples. */
    fun speech(audio: FloatArray): Pair<Long, Long> {
        val start = length
        if (audio.isNotEmpty()) {
            spool.write(audio)
            powers.add(audio)
            var piecePeak = 0f
            for (v in audio) piecePeak = maxOf(piecePeak, abs(v))
            peak = maxOf(peak, piecePeak.toDouble())
            items.add(Item.Speech(audio.size))
            length += audio.size
        }
        return start to length
    }

    /** Writes the mixed timeline as a 16-bit WAV, the speech scaled by [speechGain] (in float, as numpy does). */
    fun writeWav(file: File, speechGain: Double) {
        val gain = speechGain.toFloat()
        spool.rewind()
        WavWriter(file, length, sampleRate).use { out ->
            for (item in items) {
                when (item) {
                    is Item.Silence -> out.writeSilence(item.count)
                    is Item.Chime -> for (s in item.audio) out.write(floatToInt16(s))
                    is Item.Speech -> repeat(item.count) { out.write(floatToInt16(spool.read() * gain)) }
                }
            }
        }
    }
}

/**
 * Synthesizes and assembles an episode into `<basename>.wav` (mono, 16-bit, at the engine's sample rate),
 * `<basename>.vtt` and `<basename>.chapters.json` in [outDir]. Outputs are written atomically.
 *
 * [progress] is called after each sentence (done, total, message) and once more before the WAV is written.
 * [cancelled] is checked before each sentence and before writing; when it returns true the render stops
 * with [RenderCancelledException] and leaves no files behind.
 *
 * Throws IllegalArgumentException for an episode with nothing to say or a bad basename, and
 * [TtsException] for a bad speed or an unknown voice (before anything is synthesized).
 */
fun renderEpisode(
    spec: EpisodeSpec,
    outDir: File,
    synth: SpeechSynthesizer,
    basename: String = "episode",
    progress: (done: Int, total: Int, message: String) -> Unit = { _, _, _ -> },
    cancelled: () -> Boolean = { false },
): EpisodeResult = renderEpisodeWithStats(spec, outDir, synth, basename, progress, cancelled).first

/** What the parity tests compare besides the result: the speech level and the gain applied to it. */
internal class RenderStats(val rms: Double, val peak: Double, val gain: Double)

internal fun renderEpisodeWithStats(
    spec: EpisodeSpec,
    outDir: File,
    synth: SpeechSynthesizer,
    basename: String,
    progress: (done: Int, total: Int, message: String) -> Unit,
    cancelled: () -> Boolean,
): Pair<EpisodeResult, RenderStats> {
    validateBasename(basename)
    outDir.mkdirs()
    if (!outDir.isDirectory) throw IOException("Cannot create the output directory $outDir")
    val speed = checkSpeed(spec.speed)
    val voices = resolveVoices(spec, synth)
    val sr = synth.sampleRate
    require(sr > 0) { "The speech engine reports a sample rate of $sr" }

    val lines = spec.chapters.flatMap { chapter ->
        chapter.segments.flatMap { segment ->
            segment.sentences.map { sentence ->
                val source = if (pyStrip(sentence.speak).isNotEmpty()) sentence.speak else sentence.text
                Line(sentence.text, normalizeForSpeech(source, spec.lexicon))
            }
        }
    }
    if (lines.none { it.spoken.isNotEmpty() }) {
        throw IllegalArgumentException("The episode has nothing to say: no sentence has speakable text")
    }
    val chapterHasSpeech = ArrayList<Boolean>()
    var index = 0
    for (chapter in spec.chapters) {
        val count = chapter.segments.sumOf { it.sentences.size }
        chapterHasSpeech.add(lines.subList(index, index + count).any { it.spoken.isNotEmpty() })
        index += count
    }

    val audioFile = File(outDir, "$basename.wav")
    val vttFile = File(outDir, "$basename.vtt")
    val chaptersFile = File(outDir, "$basename.chapters.json")
    val spoolFile = File(outDir, ".$basename.speech.tmp")
    val tmpWav = File(outDir, ".$basename.render.wav")
    val chimes = HashMap<String, FloatArray>()
    fun chimeOf(kind: String) = chimes.getOrPut(kind) { chime(sr, kind) }

    var calls = 0
    val total = lines.size
    val timings = ArrayList<SentenceTiming>()
    val marks = ArrayList<Triple<String, String, Long>>()  // id, title, start sample
    val pauseScale = 1.0 / speed
    try {
        FloatSpool(spoolFile).use { spool ->
            val timeline = Timeline(sr, spool)
            timeline.silence(LEAD_IN_S)
            var pending = 0.0
            if (spec.chime) {
                timeline.chime(chimeOf("intro"))
                pending = AFTER_INTRO_CHIME_S
            }

            var done = 0
            for ((chapter, hasSpeech) in spec.chapters.zip(chapterHasSpeech)) {
                if (hasSpeech) {
                    val start: Long
                    if (marks.isNotEmpty()) {
                        timeline.silence(CHAPTER_PAUSE_S / 2)
                        start = timeline.length
                        if (spec.chime) timeline.chime(chimeOf("chapter"))
                        pending = CHAPTER_PAUSE_S / 2
                    } else {
                        start = 0
                    }
                    marks.add(Triple(chapter.id, chapter.title, start))
                }
                var spokenInChapter = false
                for (segment in chapter.segments) {
                    if (spokenInChapter) pending = maxOf(pending, SEGMENT_PAUSE_S * pauseScale)
                    val voice = voices.getValue(segment.speaker)
                    for (sentence in segment.sentences) {
                        if (cancelled()) throw RenderCancelledException()
                        val line = lines[done]
                        val audio = if (line.spoken.isNotEmpty()) {
                            synthesizeLine(line.spoken, voice, speed, synth) { calls++ }
                        } else {
                            null
                        }
                        val start: Long
                        val end: Long
                        if (audio != null && audio.isNotEmpty()) {
                            timeline.silence(pending)
                            val span = timeline.speech(audio)
                            start = span.first
                            end = span.second
                            spokenInChapter = true
                            pending = SENTENCE_PAUSE_S * pauseScale
                        } else {
                            start = timeline.length
                            end = start
                        }
                        timings.add(
                            SentenceTiming(sentence.id, chapter.id, segment.id, segment.speaker,
                                start.toDouble() / sr, end.toDouble() / sr, sentence.text),
                        )
                        done++
                        val label = cpSlice(line.spoken.ifEmpty { line.text }, 0, 60)
                        progress(done, total, "Voicing sentence $done of $total: $label")
                    }
                }
            }

            if (spec.chime) {
                timeline.silence(BEFORE_OUTRO_CHIME_S)
                timeline.chime(chimeOf("outro"))
            }
            timeline.silence(LEAD_OUT_S)

            val length = timeline.length
            val chapters = marks.mapIndexed { i, (id, title, start) ->
                ChapterMark(id, title, start.toDouble() / sr, (if (i + 1 < marks.size) marks[i + 1].third else length).toDouble() / sr)
            }
            val rms = timeline.powers.rms()
            val gain = speechGain(rms, timeline.peak)

            if (cancelled()) throw RenderCancelledException()
            progress(total, total, "Writing the WAV file")
            timeline.writeWav(tmpWav, gain)
            Files.move(tmpWav.toPath(), audioFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

            atomicWrite(vttFile) { it.writeText(buildVtt(timings), Charsets.UTF_8) }
            val chaptersDoc = buildChaptersJson(chapters, title = spec.title, author = spec.artist,
                podcastName = spec.album, fileName = audioFile.name)
            atomicWrite(chaptersFile) { it.writeText(chaptersJsonText(chaptersDoc), Charsets.UTF_8) }

            val result = EpisodeResult(
                audioFile = audioFile,
                vttFile = vttFile,
                chaptersFile = chaptersFile,
                durationS = length.toDouble() / sr,
                sizeBytes = audioFile.length(),
                mime = "audio/wav",
                engine = synth.name,
                voices = voices,
                loudnessLufs = null,
                chapters = chapters,
                sentences = timings,
                cacheHits = 0,
                cacheMisses = calls,
            )
            return result to RenderStats(rms, timeline.peak, gain)
        }
    } finally {
        tmpWav.delete()
        spoolFile.delete()
    }
}

/**
 * One sentence: long ones are synthesized in pieces and joined with short pauses. Engine output is
 * rounded to 16 bits first, as Python's synthesis cache does with everything it hands out.
 */
private fun synthesizeLine(
    text: String,
    voice: String,
    speed: Double,
    synth: SpeechSynthesizer,
    onCall: () -> Unit,
): FloatArray {
    val sr = synth.sampleRate
    val parts = ArrayList<FloatArray>()
    for ((piece, pause) in splitForSynthesis(text, MAX_CHUNK_CHARS)) {
        onCall()
        val audio = trimSilence(quantize(asMonoFloat32(synth.synthesize(piece, voice, speed))), sr)
        if (audio.isNotEmpty()) {
            parts.add(fadeEdges(audio, sr))
            if (pause != 0.0) parts.add(FloatArray(pyRoundInt(pause / speed * sr).toInt()))
        }
    }
    while (parts.isNotEmpty() && parts.last().all { it == 0f }) parts.removeAt(parts.size - 1)  // no pause after the last piece
    val out = FloatArray(parts.sumOf { it.size })
    var pos = 0
    for (part in parts) {
        part.copyInto(out, pos)
        pos += part.size
    }
    return out
}
