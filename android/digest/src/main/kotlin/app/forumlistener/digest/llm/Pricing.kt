package app.forumlistener.digest.llm

import app.forumlistener.digest.pipeline.pyFloat
import app.forumlistener.digest.pipeline.pyLower
import app.forumlistener.digest.pipeline.pyUpper
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyStrip

/**
 * Approximate list prices per million tokens, keyed by model family (listener/llm/pricing.py).
 *
 * Prices change; these are the same figures the server uses for estimates and per-stage cost logs.
 * LISTENER_PRICE_<FAMILY>="input,output" (USD per million tokens) overrides them, as on the server.
 */
object Pricing {
    /** family: (input, output) USD per million tokens. */
    val PRICES: Map<String, Pair<Double, Double>> = linkedMapOf(
        "opus" to (4.0 to 20.0),
        "sonnet" to (2.0 to 10.0),
        "haiku" to (0.10 to 0.50),
    )
    val CACHE_READ_FACTOR: Map<String, Double> = mapOf("opus" to 0.05, "sonnet" to 0.05, "haiku" to 0.10)
    const val CACHE_WRITE_FACTOR = 1.25
    const val BATCH_FACTOR = 0.5

    /** Where price overrides come from (the environment, as on the server); tests replace it. */
    @Volatile
    var environment: (String) -> String? = System::getenv

    fun family(model: String?): String {
        val name = pyLower(model ?: "")
        for (fam in PRICES.keys) {
            if (fam in name) return fam
        }
        return "opus"
    }

    fun prices(model: String?): Pair<Double, Double> {
        val fam = family(model)
        val override = environment("LISTENER_PRICE_${pyUpper(fam)}")
        if (!override.isNullOrEmpty()) {
            val parts = override.split(",").map { pyFloat(pyStrip(it)) }
            if (parts.size == 2 && parts.all { it != null }) return parts[0]!! to parts[1]!!
        }
        return PRICES.getValue(fam)
    }

    fun cost(
        model: String?,
        inputTokens: Int,
        outputTokens: Int,
        cacheRead: Int = 0,
        cacheWrite: Int = 0,
        batch: Boolean = false,
    ): Double {
        val (inp, out) = prices(model)
        val fam = family(model)
        val usd = (
            inputTokens * inp + outputTokens * out + cacheRead * inp * CACHE_READ_FACTOR.getValue(fam) +
                cacheWrite * inp * CACHE_WRITE_FACTOR
            ) / 1_000_000
        return pyRound(usd * (if (batch) BATCH_FACTOR else 1.0), 6)
    }

    fun estimate(model: String?, inputTokens: Int, outputTokens: Int, cachedFraction: Double = 0.0): Double {
        val cached = (inputTokens * cachedFraction).toInt()
        return cost(model, inputTokens = inputTokens - cached, outputTokens = outputTokens, cacheRead = cached)
    }
}
