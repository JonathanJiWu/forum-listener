package app.forumlistener.digest.llm

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest

// A stand-in for the Claude API on a MockWebServer: the Models API, and the Messages API answering with canned
// server-sent events (a thinking block, then the text in pieces), the way the API streams.

internal const val TEST_MODEL = "claude-test-model"

internal fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(
    linkedMapOf(
        *pairs.map { (key, value) ->
            key to when (value) {
                null -> JsonNull
                is JsonElement -> value
                is String -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> error("Can't write $value as JSON")
            }
        }.toTypedArray(),
    ),
)

/** The API's usage object. */
internal fun apiUsage(input: Long = 1200, output: Long = 300, cacheWrite: Long = 0, cacheRead: Long = 0): JsonObject = obj(
    "input_tokens" to input, "output_tokens" to output, "cache_creation_input_tokens" to cacheWrite,
    "cache_read_input_tokens" to cacheRead,
)

/** A model listing entry. */
internal fun modelInfo(id: String, displayName: String, createdAt: String): JsonObject =
    obj("type" to "model", "id" to id, "display_name" to displayName, "created_at" to createdAt)

/**
 * A streamed answer: [text] as one text block (none when null), after a thinking block; the stop reason, its
 * details and the usage as the API sends them.
 */
internal fun streamed(
    text: String?,
    model: String = TEST_MODEL,
    stopReason: String = "end_turn",
    stopDetails: JsonObject? = null,
    usage: JsonObject = apiUsage(),
): MockResponse {
    val events = StringBuilder()
    fun event(type: String, data: JsonObject) {
        events.append("event: ").append(type).append('\n').append("data: ").append(data.toString()).append("\n\n")
    }
    val startUsage = JsonObject(usage + ("output_tokens" to JsonPrimitive(1)))
    event(
        "message_start",
        obj(
            "type" to "message_start",
            "message" to obj(
                "id" to "msg_test", "type" to "message", "role" to "assistant", "model" to model,
                "content" to JsonArray(emptyList()), "stop_reason" to null, "stop_sequence" to null, "usage" to startUsage,
            ),
        ),
    )
    event("ping", obj("type" to "ping"))
    event(
        "content_block_start",
        obj("type" to "content_block_start", "index" to 0, "content_block" to obj("type" to "thinking", "thinking" to "", "signature" to "")),
    )
    event(
        "content_block_delta",
        obj("type" to "content_block_delta", "index" to 0, "delta" to obj("type" to "thinking_delta", "thinking" to "Reading the request.")),
    )
    event(
        "content_block_delta",
        obj("type" to "content_block_delta", "index" to 0, "delta" to obj("type" to "signature_delta", "signature" to "c2ln")),
    )
    event("content_block_stop", obj("type" to "content_block_stop", "index" to 0))
    if (text != null) {
        event("content_block_start", obj("type" to "content_block_start", "index" to 1, "content_block" to obj("type" to "text", "text" to "")))
        for (piece in text.chunked(500).ifEmpty { listOf("") }) {
            event(
                "content_block_delta",
                obj("type" to "content_block_delta", "index" to 1, "delta" to obj("type" to "text_delta", "text" to piece)),
            )
        }
        event("content_block_stop", obj("type" to "content_block_stop", "index" to 1))
    }
    val delta = LinkedHashMap<String, JsonElement>()
    delta["stop_reason"] = JsonPrimitive(stopReason)
    delta["stop_sequence"] = JsonNull
    if (stopDetails != null) delta["stop_details"] = stopDetails
    event(
        "message_delta",
        obj("type" to "message_delta", "delta" to JsonObject(delta), "usage" to obj("output_tokens" to usage.getValue("output_tokens"))),
    )
    event("message_stop", obj("type" to "message_stop"))
    return MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body(events.toString()).build()
}

internal fun jsonResponse(code: Int, body: JsonObject, vararg headers: Pair<String, String>): MockResponse =
    MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").apply {
        for ((name, value) in headers) addHeader(name, value)
    }.body(body.toString()).build()

internal fun apiError(code: Int, type: String, message: String, vararg headers: Pair<String, String>): MockResponse =
    jsonResponse(code, obj("type" to "error", "error" to obj("type" to type, "message" to message)), *headers)

/** One request the fake API got. */
internal class Seen(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: JsonObject?)

/**
 * The fake API. [models]: the pages of the model listing. Each message request takes the next of [answers]
 * (a function of the request body), or [fallback]; with neither it gets a 400.
 */
internal class FakeClaude : Dispatcher() {
    val seen = CopyOnWriteArrayList<Seen>()
    var models: List<List<JsonObject>> = listOf(listOf(modelInfo(TEST_MODEL, "Claude Test Opus", "2026-01-01T00:00:00Z")))
    var modelsError: MockResponse? = null
    val answers = ConcurrentLinkedQueue<(JsonObject) -> MockResponse>()

    @Volatile
    var fallback: ((JsonObject) -> MockResponse)? = null

    val messages: List<Seen> get() = seen.filter { it.path.endsWith("/v1/messages") }
    val listings: List<Seen> get() = seen.filter { it.path.endsWith("/v1/models") }

    fun answer(response: MockResponse) {
        answers.add { response }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        val text = request.body?.utf8()
        val body = text?.takeIf { it.isNotEmpty() }?.let { Json.parseToJsonElement(it).jsonObject }
        // Every value of a repeated header, so a header sent twice shows.
        val headers = request.headers.names().associate { it.lowercase() to request.headers.values(it).joinToString(", ") }
        seen.add(Seen(request.method, path, request.url.encodedQuery, headers, body))
        return when {
            request.method == "GET" && path.endsWith("/v1/models") -> modelsError ?: listing(request.url.queryParameter("after_id"))
            request.method == "POST" && path.endsWith("/v1/messages") -> {
                if (body?.get("stream")?.jsonPrimitive?.booleanOrNull != true) {
                    return apiError(400, "invalid_request_error", "The test expects a streaming request.")
                }
                val answer = answers.poll() ?: fallback
                answer?.invoke(body) ?: apiError(400, "invalid_request_error", "No answer was set up for this request.")
            }
            else -> apiError(404, "not_found_error", "No route for ${request.method} $path")
        }
    }

    private fun listing(after: String?): MockResponse {
        val page = if (after == null) 0 else models.indexOfFirst { p -> p.lastOrNull()?.get("id")?.jsonPrimitive?.content == after } + 1
        val data = models.getOrElse(page) { emptyList() }
        return jsonResponse(
            200,
            obj(
                "data" to JsonArray(data), "has_more" to (page < models.size - 1),
                "first_id" to data.firstOrNull()?.get("id"), "last_id" to data.lastOrNull()?.get("id"),
            ),
        )
    }
}
