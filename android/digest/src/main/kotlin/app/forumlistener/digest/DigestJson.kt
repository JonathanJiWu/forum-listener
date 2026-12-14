package app.forumlistener.digest

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

/**
 * The JSON of the Python server's models (pydantic's model_dump(mode="json")): snake_case names, every
 * field written (defaults and nulls too), unknown fields ignored when reading.
 *
 * Kotlin properties are camelCase (`authorKey` is "author_key"). Map keys are kept as they are.
 */
val DigestJson: Json = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}
