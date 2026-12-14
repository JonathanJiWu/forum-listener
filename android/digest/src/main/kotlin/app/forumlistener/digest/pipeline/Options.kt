package app.forumlistener.digest.pipeline

import app.forumlistener.digest.cpLen
import app.forumlistener.digest.pyStrip
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

// User-facing options for a digest, the preflight card (listener/pipeline/options.py).

val LENGTH_MINUTES = mapOf("quick" to 3, "standard" to 8, "deep" to 20)
const val WORDS_PER_MINUTE = 150

/** How many positions the digest keeps, before the minority quota. */
val LENGTH_POSITIONS = mapOf("quick" to 4, "standard" to 8, "deep" to 16)
val LENGTH_MINORITY_QUOTA = mapOf("quick" to 1, "standard" to 2, "deep" to 4)

private val LENGTHS = setOf("quick", "standard", "deep")
private val STYLES = setOf("narrator", "two_hosts")
private val NAMES = setOf("roles", "main", "always")
private val COVERAGES = setOf("top", "all")
private val REVIEW_GATES = setOf("auto_hold", "always_review")

/** Thrown for options that pydantic would reject; the message names the field. */
class InvalidOptions(message: String) : IllegalArgumentException(message)

@Serializable
data class DigestOptions(
    var length: String = "standard",
    var style: String = "narrator",
    var names: String = "main",
    var coverage: String = "top",
    var maxComments: Int = 2000,
    var focus: String? = null,
    var reviewGate: String = "auto_hold",
    var economy: Boolean = false,
    var makeAudio: Boolean = true,
) {
    init {
        oneOf("length", length, LENGTHS)
        oneOf("style", style, STYLES)
        oneOf("names", names, NAMES)
        oneOf("coverage", coverage, COVERAGES)
        oneOf("review_gate", reviewGate, REVIEW_GATES)
        if (maxComments !in 50..100_000) throw InvalidOptions("max_comments must be between 50 and 100000.")
        if (focus != null && cpLen(focus!!) > 500) throw InvalidOptions("focus must be at most 500 characters.")
        focus = focus?.let(::pyStrip)?.ifEmpty { null }
    }

    val targetMinutes: Int get() = LENGTH_MINUTES.getValue(length)
    val targetWords: Int get() = targetMinutes * WORDS_PER_MINUTE
    val positionBudget: Int get() = LENGTH_POSITIONS.getValue(length)
    val minorityQuota: Int get() = LENGTH_MINORITY_QUOTA.getValue(length)
    val commentBudget: Int? get() = if (coverage == "all") null else maxComments

    /** Options that affect extraction and consolidation (not writing). */
    fun analysisKey(): JsonObject = buildJsonObject {
        put("coverage", JsonPrimitive(coverage))
        put("max_comments", commentBudget?.let(::JsonPrimitive) ?: JsonNull)
    }

    fun writingKey(): JsonObject = buildJsonObject {
        put("length", JsonPrimitive(length))
        put("style", JsonPrimitive(style))
        put("names", JsonPrimitive(names))
        put("focus", focus?.let(::JsonPrimitive) ?: JsonNull)
    }

    companion object {
        private fun oneOf(field: String, value: String, allowed: Set<String>) {
            if (value !in allowed) throw InvalidOptions("$field must be one of ${allowed.joinToString(", ")}.")
        }
    }
}
