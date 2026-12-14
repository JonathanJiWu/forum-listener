package app.forumlistener.digest.pipeline

import app.forumlistener.digest.Parity
import app.forumlistener.digest.speech.speakableUsername
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pipeline speaks usernames with the speech package's rules, as the server does. */
class SpeakableTest {
    @Test
    fun `usernames are spoken as the server speaks them`() {
        // Every username in the pipeline cases, with the spoken form Python's speakable_username gave.
        val recorded = Parity.json("pipeline/speakable.json").jsonObject["speakable"]!!.jsonObject
        assertTrue(recorded.size > 50)
        for ((name, spoken) in recorded) {
            assertEquals(name, spoken.jsonPrimitive.contentOrNull, speakableUsername(name))
        }
    }

    @Test
    fun `the speech package's rules are the default`() {
        val saved = Speakable.username
        try {
            // A fresh default (other tests replace it with a recorded table).
            Speakable.username = ::speakableUsername
            assertEquals(speakableUsername("garlic_bread_gwen"), speakable("garlic_bread_gwen"))
        } finally {
            Speakable.username = saved
        }
    }
}
