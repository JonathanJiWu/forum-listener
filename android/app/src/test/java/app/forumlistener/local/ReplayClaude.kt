package app.forumlistener.local

import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest

/** The Python pipeline's fixtures (android/digest/src/test/resources/parity). */
internal object Parity {
    val dir: File = File(System.getProperty("parity.dir") ?: "../digest/src/test/resources/parity").absoluteFile

    fun json(path: String): JsonObject = Json.parseToJsonElement(File(dir, path).readText()).jsonObject

    /**
     * [value] with nulls left out and numbers written one way (1.0 and 1 are equal), so JSON written by
     * Python and by Kotlin compare equal when they mean the same.
     */
    fun normalized(value: JsonElement, drop: Set<String> = emptySet()): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filter { (k, v) -> v !is JsonNull && k !in drop }.mapValues { normalized(it.value, drop) })
        is JsonArray -> JsonArray(value.map { normalized(it, drop) })
        is JsonPrimitive -> when {
            value is JsonNull || value.isString || value.booleanOrNull != null -> value
            else -> JsonPrimitive(BigDecimal(value.content).stripTrailingZeros().toPlainString())
        }
    }
}

/**
 * A stand-in for the Claude API that answers with what the Python pipeline's recording engine answered,
 * found by the hash of the prompt (as tools/parity_pipeline.py stores it). A prompt the phone builds
 * differently from the server finds nothing, and gets a 400.
 */
internal class ReplayClaude(case: JsonObject, private val model: String = "claude-test-model") : Dispatcher() {
    private val answers = ConcurrentHashMap<String, JsonObject>()
    val requests = CopyOnWriteArrayList<JsonObject>()
    val headers = CopyOnWriteArrayList<Map<String, String>>()
    val unknown = CopyOnWriteArrayList<String>()
    val stages = CopyOnWriteArrayList<String>()

    init {
        for (call in case["calls"]!!.jsonArray) {
            val c = call.jsonObject
            answers[c["prompt"]!!.jsonPrimitive.content] = c
        }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        return when {
            request.method == "GET" && path.endsWith("/v1/models") -> json(
                200,
                buildJsonObject {
                    put("data", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "model"); put("id", model); put("display_name", "Claude Test Opus")
                            put("created_at", "2026-01-01T00:00:00Z")
                        })
                    })
                    put("has_more", false); put("first_id", model); put("last_id", model)
                },
            )
            request.method == "POST" && path.endsWith("/v1/messages") -> messages(request)
            else -> json(404, error("not_found_error", "No route for ${request.method} $path"))
        }
    }

    private fun messages(request: RecordedRequest): MockResponse {
        headers += listOf("authorization", "x-api-key", "anthropic-version", "anthropic-beta", "content-type")
            .associateWith { request.headers[it].orEmpty() }
        val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        requests += body
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        val stable = content[0].jsonObject["text"]!!.jsonPrimitive.content
        val variable = content[1].jsonObject["text"]!!.jsonPrimitive.content
        val call = STAGES.firstNotNullOfOrNull { answers[sha256Hex(it, stable, variable)] }
        if (call == null) {
            unknown += variable.take(200)
            return json(400, error("invalid_request_error", "No recorded answer for this prompt."))
        }
        stages += call["stage"]!!.jsonPrimitive.content
        val text = call["output"]!!.toString()
        val usage = call["usage"]!!.jsonObject
        fun tokens(key: String) = usage[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        val apiUsage = buildJsonObject {
            put("input_tokens", tokens("input_tokens"))
            put("output_tokens", tokens("output_tokens"))
            put("cache_creation_input_tokens", tokens("cache_write_tokens"))
            put("cache_read_input_tokens", tokens("cache_read_tokens"))
        }
        val stream = body["stream"]?.jsonPrimitive?.booleanOrNull == true
        return if (stream) sse(text, apiUsage) else json(
            200,
            buildJsonObject {
                put("id", "msg_replay"); put("type", "message"); put("role", "assistant"); put("model", model)
                put("content", buildJsonArray {
                    add(buildJsonObject { put("type", "thinking"); put("thinking", "Reading the request."); put("signature", "c2ln") })
                    add(buildJsonObject { put("type", "text"); put("text", text) })
                })
                put("stop_reason", "end_turn"); put("stop_sequence", JsonNull)
                put("usage", apiUsage)
            },
        )
    }

    /** The same answer as a stream of server-sent events, a thinking block first, the text in pieces. */
    private fun sse(text: String, usage: JsonObject): MockResponse {
        val events = StringBuilder()
        fun event(type: String, data: JsonObject) {
            events.append("event: ").append(type).append('\n').append("data: ").append(data.toString()).append("\n\n")
        }
        val startUsage = JsonObject(usage + ("output_tokens" to JsonPrimitive(1)))
        event("message_start", buildJsonObject {
            put("type", "message_start")
            put("message", buildJsonObject {
                put("id", "msg_replay"); put("type", "message"); put("role", "assistant"); put("model", model)
                put("content", JsonArray(emptyList())); put("stop_reason", JsonNull); put("stop_sequence", JsonNull)
                put("usage", startUsage)
            })
        })
        event("ping", buildJsonObject { put("type", "ping") })
        event("content_block_start", buildJsonObject {
            put("type", "content_block_start"); put("index", 0)
            put("content_block", buildJsonObject { put("type", "thinking"); put("thinking", ""); put("signature", "") })
        })
        event("content_block_delta", buildJsonObject {
            put("type", "content_block_delta"); put("index", 0)
            put("delta", buildJsonObject { put("type", "thinking_delta"); put("thinking", "Reading the request.") })
        })
        event("content_block_delta", buildJsonObject {
            put("type", "content_block_delta"); put("index", 0)
            put("delta", buildJsonObject { put("type", "signature_delta"); put("signature", "c2ln") })
        })
        event("content_block_stop", buildJsonObject { put("type", "content_block_stop"); put("index", 0) })
        event("content_block_start", buildJsonObject {
            put("type", "content_block_start"); put("index", 1)
            put("content_block", buildJsonObject { put("type", "text"); put("text", "") })
        })
        text.chunked(500).forEach { piece ->
            event("content_block_delta", buildJsonObject {
                put("type", "content_block_delta"); put("index", 1)
                put("delta", buildJsonObject { put("type", "text_delta"); put("text", piece) })
            })
        }
        event("content_block_stop", buildJsonObject { put("type", "content_block_stop"); put("index", 1) })
        event("message_delta", buildJsonObject {
            put("type", "message_delta")
            put("delta", buildJsonObject { put("stop_reason", "end_turn"); put("stop_sequence", JsonNull) })
            put("usage", buildJsonObject { put("output_tokens", usage["output_tokens"]!!) })
        })
        event("message_stop", buildJsonObject { put("type", "message_stop") })
        return MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "text/event-stream")
            .body(events.toString())
            .build()
    }

    private fun json(code: Int, body: JsonObject) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body.toString()).build()

    private fun error(type: String, message: String) = buildJsonObject {
        put("type", "error")
        put("error", buildJsonObject { put("type", type); put("message", message) })
    }

    companion object {
        val STAGES = listOf("extract", "consolidate", "merge", "write", "section", "script", "judge", "revise")

        /** listener.util.sha256_hex: each part, then a zero byte. */
        fun sha256Hex(vararg parts: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                md.update(part.toByteArray(Charsets.UTF_8))
                md.update(0)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
