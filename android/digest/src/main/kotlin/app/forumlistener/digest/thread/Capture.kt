package app.forumlistener.digest.thread

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Loading and checking capture bundles (listener/reddit/capture.py; the format is docs/capture-format.md).
// The messages of CaptureException are shown to the user and are the same as the Python ones.

/** A capture or imported file could not be understood (Python's CaptureError). The message is for the user. */
class CaptureException(message: String) : Exception(message)

const val BUNDLE_FORMAT = "forum-listener.capture.v1"

/** Captures saved before the product was renamed from Reddit Listener say this. They are read the same way. */
val LEGACY_BUNDLE_FORMATS: List<String> = listOf("reddit-listener.capture.v1")

const val MAX_BUNDLE_BYTES: Int = 64 * 1024 * 1024

/** A gzip body is refused if it inflates past this. */
const val MAX_INFLATED_BYTES: Int = 256 * 1024 * 1024

private const val TOO_LARGE = "The file is larger than 64 MB."
private const val GZIP_FAILED = "The file looks gzip-compressed but could not be decompressed."
private const val INFLATED_TOO_LARGE = "The capture is larger than 256 MB once decompressed."

internal val EMPTY_DICT = JsonObject(emptyMap())
internal val EMPTY_LIST = JsonArray(emptyList())

/**
 * Runs ported code, turning an exception that Python would raise other than CaptureError into the message
 * the server shows for it (services.import_capture: "The capture could not be read (KeyError: 'id').").
 */
internal inline fun <T> python(block: () -> T): T = try {
    block()
} catch (e: PyCrash) {
    throw CaptureException("The capture could not be read (${e.type}: ${e.detail}).")
}

/** parse_bytes(): JSON, gzip-compressed or not, as Python's json module reads it. */
fun parseBytes(data: ByteArray): JsonElement = python { parseBytes(data, MAX_BUNDLE_BYTES, MAX_INFLATED_BYTES) }

/** load_bundle_bytes(): [parseBytes] then [coerceBundle]. */
fun loadBundleBytes(data: ByteArray, source: String = "file_import"): JsonObject = python {
    coerce(parseBytes(data, MAX_BUNDLE_BYTES, MAX_INFLATED_BYTES), source)
}

/** coerce_bundle(): accepts a capture bundle or a raw saved thread (`/comments/{id}.json`); returns a valid bundle. */
fun coerceBundle(obj: JsonElement, source: String = "file_import"): JsonObject = python { coerce(obj, source) }

internal fun parseBytes(data: ByteArray, maxBundleBytes: Int, maxInflatedBytes: Int): JsonElement {
    if (data.size > maxBundleBytes) throw CaptureException(TOO_LARGE)
    var bytes = data
    if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) bytes = gunzip(bytes, maxInflatedBytes)
    val text = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        throw CaptureException("The file is not valid JSON (UnicodeDecodeError).")
    }
    return try {
        parsePythonJson(if (text.startsWith("﻿")) text.substring(1) else text) // utf-8-sig
    } catch (e: JsonSyntaxError) {
        throw CaptureException("The file is not valid JSON (JSONDecodeError).")
    }
}

/**
 * zlib.decompressobj(wbits=31).decompress(data, max + 1): the first gzip member, as far as the data goes
 * (a cut-off file gives what was there; whatever follows the member is ignored). The header, the CRC and
 * the length are checked as zlib checks them.
 */
internal fun gunzip(data: ByteArray, maxInflated: Int): ByteArray {
    val empty = ByteArray(0)
    val headerCrc = CRC32()
    var pos = 0
    fun has(n: Int) = pos + n <= data.size
    fun take(n: Int) {
        headerCrc.update(data, pos, n)
        pos += n
    }
    fun u8(at: Int) = data[at].toInt() and 0xff
    fun u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
    fun u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

    take(2) // the magic number, already checked
    if (!has(2)) return empty
    val method = u8(pos)
    val flags = u8(pos + 1)
    if (method != 8) throw CaptureException(GZIP_FAILED) // unknown compression method
    if (flags and 0xe0 != 0) throw CaptureException(GZIP_FAILED) // unknown header flags set
    take(2)
    if (!has(6)) return empty
    take(6) // mtime, extra flags, OS
    if (flags and 4 != 0) { // FEXTRA
        if (!has(2)) return empty
        val length = u16(pos)
        take(2)
        if (!has(length)) return empty
        take(length)
    }
    for (flag in intArrayOf(8, 16)) { // FNAME, FCOMMENT: zero-terminated
        if (flags and flag == 0) continue
        var end = pos
        while (end < data.size && data[end] != 0.toByte()) end++
        if (end >= data.size) return empty
        take(end + 1 - pos)
    }
    if (flags and 2 != 0) { // FHCRC
        if (!has(2)) return empty
        if (u16(pos).toLong() != (headerCrc.value and 0xffff)) throw CaptureException(GZIP_FAILED)
        pos += 2
    }

    val inflater = Inflater(true)
    try {
        inflater.setInput(data, pos, data.size - pos)
        // At most max + 1 bytes are inflated (one more than allowed tells that the body is too large).
        val limit = maxInflated.toLong() + 1
        var out = ByteArray(minOf(maxOf(data.size.toLong() * 4, 1024L), limit).toInt())
        var size = 0
        val crc = CRC32()
        while (!inflater.finished() && size < limit) {
            if (size == out.size) out = out.copyOf(minOf(out.size.toLong() * 2, limit).toInt())
            val n = try {
                inflater.inflate(out, size, out.size - size)
            } catch (e: DataFormatException) {
                throw CaptureException(GZIP_FAILED)
            }
            if (n == 0) break // more input needed: the file was cut off
            crc.update(out, size, n)
            size += n
        }
        if (size > maxInflated) throw CaptureException(INFLATED_TOO_LARGE)
        if (inflater.finished()) {
            val trailer = data.size - inflater.remaining
            if (trailer + 4 <= data.size && u32(trailer) != crc.value) throw CaptureException(GZIP_FAILED)
            if (trailer + 8 <= data.size && u32(trailer + 4) != (size.toLong() and 0xffffffffL)) {
                throw CaptureException(GZIP_FAILED)
            }
        }
        return if (size == out.size) out else out.copyOf(size)
    } finally {
        inflater.end()
    }
}

// ----------------------------------------------------------------------------------------- coerce_bundle
private fun isListing(obj: JsonElement?): Boolean =
    obj is JsonObject && pyEqStr(obj["kind"], "Listing") && obj["data"] is JsonObject

/** The children of the post listing of a [post_listing, comment_listing] pair. */
private fun postListingChildren(pair: JsonArray): JsonElement =
    ((pair[0] as JsonObject)["data"] as JsonObject)["children"] ?: EMPTY_LIST

private fun isThreadResponse(obj: JsonElement?): Boolean {
    if (obj !is JsonArray || obj.size != 2 || !isListing(obj[0]) || !isListing(obj[1])) return false
    return pyIter(postListingChildren(obj)).any { it is JsonObject && pyEqStr(it["kind"], "t3") }
}

/** _post_of(): the data of the first t3 in the post listing. */
private fun postOf(pair: JsonArray): JsonElement {
    for (child in pyIter(postListingChildren(pair))) {
        if (child is JsonObject && pyEqStr(child["kind"], "t3")) return pyOr(child["data"], EMPTY_DICT)
    }
    throw CaptureException("The thread file has no post in it.")
}

/** `a or b` where b may be missing (None). */
internal fun pyOrElse(value: JsonElement?, default: JsonElement?): JsonElement? = if (truthy(value)) value else default

internal fun coerce(obj: JsonElement, source: String): JsonObject {
    if (isThreadResponse(obj)) {
        val post = postOf(obj as JsonArray)
        val permalink = pyOrElse(pyGet(post, "permalink"), JsonPrimitive("/comments/${pyStr(pyGet(post, "id"))}/"))
        return JsonObject(
            linkedMapOf(
                "format" to JsonPrimitive(BUNDLE_FORMAT),
                "source" to JsonPrimitive(source),
                "captured_at" to JsonNull,
                "url" to JsonPrimitive("https://www.reddit.com${pyStr(permalink)}"),
                "requested_url" to JsonNull,
                "post_id" to (pyGet(post, "id") ?: JsonNull),
                "focus_comment_id" to JsonNull,
                "sort" to JsonNull,
                "listings" to JsonArray(listOf(obj)),
                "more_children" to EMPTY_LIST,
                "unexpanded" to EMPTY_LIST,
                "stats" to EMPTY_DICT,
                "client" to JsonObject(
                    linkedMapOf("name" to JsonPrimitive("file"), "version" to JsonPrimitive("0"), "mode" to JsonPrimitive("full")),
                ),
            ),
        )
    }
    if (obj is JsonObject && (pyEqStr(obj["format"], BUNDLE_FORMAT) || LEGACY_BUNDLE_FORMATS.any { pyEqStr(obj["format"], it) })) {
        val listings = obj["listings"]
        if (listings !is JsonArray || listings.isEmpty()) throw CaptureException("The capture has no thread data (empty 'listings').")
        for ((n, pair) in listings.withIndex()) {
            if (!isThreadResponse(pair)) {
                throw CaptureException("listings[$n] is not a Reddit thread response ([post_listing, comment_listing]).")
            }
        }
        val more = pyOrElse(obj["more_children"], EMPTY_LIST)
        if (more !is JsonArray) throw CaptureException("'more_children' must be a list.")
        val post = postOf(listings[0] as JsonArray)
        val bundle = LinkedHashMap(obj)
        val postId = pyGet(post, "id") ?: JsonNull
        bundle.putIfAbsent("post_id", postId)
        bundle["more_children"] = more
        bundle.putIfAbsent("unexpanded", EMPTY_LIST)
        bundle.putIfAbsent("stats", EMPTY_DICT)
        bundle.putIfAbsent("client", EMPTY_DICT)
        bundle.putIfAbsent("source", JsonPrimitive(source))
        if (!truthy(bundle["post_id"])) throw CaptureException("The capture does not say which post it is (missing post_id).")
        if (pyStr(bundle["post_id"]) != pyStr(pyGet(post, "id"))) {
            throw CaptureException("The capture's post_id does not match the post in its first listing.")
        }
        return JsonObject(bundle)
    }
    if (obj is JsonObject && truthy(obj["format"])) throw CaptureException("Unsupported capture format ${pyRepr(obj["format"])}.")
    if (isListing(obj)) {
        throw CaptureException(
            "This looks like a single Reddit listing, not a thread. Save the JSON from " +
                "reddit.com/comments/<id>.json, which contains both the post and its comments.",
        )
    }
    throw CaptureException(
        "Not a Reddit thread file. Use the capture extension, or open reddit.com/comments/<id>.json " +
            "in your logged-in browser and save the page.",
    )
}
