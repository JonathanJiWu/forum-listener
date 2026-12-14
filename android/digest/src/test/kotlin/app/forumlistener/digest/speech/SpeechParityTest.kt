package app.forumlistener.digest.speech

import app.forumlistener.digest.Parity
import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The speech text rules give exactly what listener/tts/speech.py gives (fixtures: tools/parity_speech.py). */
class SpeechParityTest {
    private fun fixture(name: String): JsonElement = Parity.json("speech/$name")

    private val JsonElement.str: String get() = jsonPrimitive.content
    private val JsonElement.strOrNull: String? get() = if (this is JsonNull) null else jsonPrimitive.content

    private fun lexiconOf(value: JsonElement): Map<String, String> =
        value.jsonObject.entries.associate { (k, v) -> k to v.str }

    /** Collects mismatches and fails once with the first few of them and the count. */
    private class Mismatches(private val what: String) {
        private val items = ArrayList<String>()
        var checked = 0

        fun check(input: Any?, expected: Any?, actual: Any?) {
            checked++
            if (expected != actual) items.add("${repr(input)}\n    python: ${repr(expected)}\n    kotlin: ${repr(actual)}")
        }

        fun assertNone() {
            if (items.isNotEmpty()) {
                fail("$what: ${items.size} of $checked differ\n" + items.take(25).joinToString("\n"))
            }
            println("$what: $checked cases match")
        }

        private fun repr(value: Any?): String = when (value) {
            null -> "null"
            is String -> "\"" + value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")
                .replace("\t", "\\t") + "\""
            else -> value.toString()
        }
    }

    @Test
    fun normalizeForSpeechMatchesPython() {
        val doc = fixture("normalize.json").jsonObject
        val default = Mismatches("normalize_for_speech")
        for (case in doc.getValue("default").jsonArray) {
            val (text, expected) = case.jsonArray.map { it.str }
            default.check(text, expected, normalizeForSpeech(text))
        }
        default.assertNone()
        val withLexicon = Mismatches("normalize_for_speech with a lexicon")
        for (group in doc.getValue("with_lexicon").jsonArray) {
            val lexicon = lexiconOf(group.jsonObject.getValue("lexicon"))
            for (case in group.jsonObject.getValue("cases").jsonArray) {
                val (text, expected) = case.jsonArray.map { it.str }
                withLexicon.check("$text with $lexicon", expected, normalizeForSpeech(text, lexicon))
            }
        }
        withLexicon.assertNone()
    }

    @Test
    fun splitForSynthesisMatchesPython() {
        val m = Mismatches("split_for_synthesis")
        for (case in fixture("split.json").jsonArray) {
            val o = case.jsonObject
            val text = o.getValue("text").str
            val limit = o.getValue("max_chars").jsonPrimitive.int
            val expected = o.getValue("pieces").jsonArray.map { p -> p.jsonArray[0].str to p.jsonArray[1].jsonPrimitive.double }
            m.check("$text (max $limit)", expected, splitForSynthesis(text, limit))
        }
        m.assertNone()
    }

    @Test
    fun namesMatchPython() {
        val doc = fixture("names.json").jsonObject
        val users = Mismatches("speakable_username")
        for (case in doc.getValue("usernames").jsonArray) {
            val name = case.jsonArray[0].str
            users.check(name, case.jsonArray[1].strOrNull, speakableUsername(name))
        }
        users.assertNone()
        val subs = Mismatches("speakable_subreddit")
        for (case in doc.getValue("subreddits").jsonArray) {
            val name = case.jsonArray[0].str
            subs.check(name, case.jsonArray[1].str, speakableSubreddit(name))
        }
        for (group in doc.getValue("subreddits_with_lexicon").jsonArray) {
            val lexicon = lexiconOf(group.jsonObject.getValue("lexicon"))
            for (case in group.jsonObject.getValue("cases").jsonArray) {
                val name = case.jsonArray[0].str
                subs.check("$name with $lexicon", case.jsonArray[1].str, speakableSubreddit(name, lexicon))
            }
        }
        subs.assertNone()
        val domains = Mismatches("spoken_domain")
        for (case in doc.getValue("domains").jsonArray) {
            val host = case.jsonArray[0].str
            domains.check(host, case.jsonArray[1].str, spokenDomain(host))
        }
        domains.assertNone()
    }

    @Test
    fun htmlUnescapeMatchesPython() {
        val m = Mismatches("html.unescape")
        for (case in fixture("html.json").jsonArray) {
            val (text, expected) = case.jsonArray.map { it.str }
            m.check(text, expected, htmlUnescape(text))
        }
        m.assertNone()
    }

    @Test
    fun lexiconResourceIsACopyOfThePythonFile() {
        val python = File(Parity.repoDir, "listener/data/lexicon.json").readBytes()
        val resource = javaClass.classLoader.getResourceAsStream("app/forumlistener/digest/speech/lexicon.json")!!
            .use { it.readBytes() }
        assertArrayEquals("Run python tools/parity_speech.py", python, resource)
        val lexicon = loadDefaultLexicon()
        assertEquals("not the A-hole", lexicon["NTA"])
        assertTrue(lexicon.keys.none { it.startsWith("_") || it.isEmpty() })
    }

    @Test
    fun tablesMatchPython() {
        val t = fixture("tables.json").jsonObject
        fun strings(key: String) = t.getValue(key).jsonArray.map { it.str }
        fun stringMap(key: String) = t.getValue(key).jsonObject.mapValues { it.value.str }
        fun pairMap(key: String) = t.getValue(key).jsonObject.mapValues { (_, v) -> v.jsonArray[0].str to v.jsonArray[1].str }

        assertEquals(t.getValue("char_map").jsonObject.entries.associate { (k, v) -> k.toInt() to v.strOrNull }, CHAR_MAP)
        assertEquals(pairMap("fractions"), FRACTIONS)
        assertEquals(stringMap("latin_special"), LATIN_SPECIAL.entries.associate { (k, v) -> cpString(k) to v })
        assertEquals(stringMap("domain_names"), DOMAIN_NAMES)
        assertEquals(strings("strip_subdomains").toSet(), STRIP_SUBDOMAINS)
        assertEquals(t.getValue("url_trailing").str, URL_TRAILING)
        assertEquals(t.getValue("tlds").str, TLDS)
        assertEquals(strings("vowels").toSet(), VOWELS.map { it.toString() }.toSet())
        assertEquals(strings("digraphs"), DIGRAPHS)
        assertEquals(strings("no_vowel_words").toSet(), NO_VOWEL_WORDS)
        assertEquals(strings("impossible_bigrams").toSet(), IMPOSSIBLE_BIGRAMS)
        assertEquals(stringMap("month_abbreviations"), MONTH_ABBREVIATIONS)
        assertEquals(strings("ones"), ONES)
        assertEquals(strings("tens"), TENS)
        assertEquals(strings("decade_plural"), DECADE_PLURAL)
        assertEquals(strings("months"), MONTHS)
        assertEquals(stringMap("genders"), GENDERS)
        assertEquals(
            t.getValue("currencies").jsonObject.mapValues { (_, v) -> v.jsonArray.map { it.strOrNull } },
            CURRENCIES.mapValues { (_, c) -> listOf(c.one, c.many, c.subOne, c.subMany) },
        )
        assertEquals(stringMap("currency_prefixes"), CURRENCY_PREFIXES)
        assertEquals(stringMap("magnitudes"), MAGNITUDES)
        assertEquals(stringMap("iso_codes"), ISO_CODES)
        assertEquals(pairMap("units"), UNITS)
        assertEquals(stringMap("per_words"), PER_WORDS)
        assertEquals(pairMap("fraction_words").mapKeys { it.key.toInt() }, FRACTION_WORDS)
        assertEquals(strings("not_a_noun").toSet(), NOT_A_NOUN)
        assertEquals(t.getValue("allowed_punct").str.toSet(), ALLOWED_PUNCT.toSet())
        assertEquals(t.getValue("split_pauses").jsonArray.map { it.jsonPrimitive.double }, listOf(0.25, 0.15, 0.12, 0.05))
        // Key order matters where Python iterates the table.
        assertEquals(t.getValue("domain_names").jsonObject.keys.toList(), DOMAIN_NAMES.keys.toList())
    }

    /**
     * Python's Unicode database (15.1 for Python 3.13) and the JVM's (15.0 for Java 21; Android follows
     * its ICU) differ for characters added in between: the JVM treats those as unassigned. They are
     * counted and skipped; everything else must agree.
     */
    @Test
    fun unicodeDataMatchesPython() {
        val doc = fixture("unicode.json").jsonObject
        val categories = doc.getValue("categories").jsonArray.map { it.jsonArray[0].jsonPrimitive.int to it.jsonArray[1].str }
        val pythonCategory = IntArray(0x110000)
        val names = ArrayList<String>()
        for ((i, run) in categories.withIndex()) {
            val end = if (i + 1 < categories.size) categories[i + 1].first else 0x110000
            val index = names.indexOf(run.second).let { if (it < 0) { names.add(run.second); names.size - 1 } else it }
            for (cp in run.first until end) pythonCategory[cp] = index
        }
        val newInPython = HashSet<Int>()
        var categoryDiffs = 0
        val categorySamples = ArrayList<String>()
        for (cp in 0 until 0x110000) {
            val python = names[pythonCategory[cp]]
            val jvm = pyCategory(cp)
            if (python == jvm) continue
            if (jvm == "Cn") {
                newInPython.add(cp)
            } else {
                categoryDiffs++
                if (categorySamples.size < 20) categorySamples.add("U+%04X python %s jvm %s".format(cp, python, jvm))
            }
        }
        assertEquals("general categories differ: $categorySamples", 0, categoryDiffs)
        println("unicode: Python ${doc.getValue("unidata_version").str}; ${newInPython.size} code points are " +
            "assigned in Python but not on this JVM (Java ${System.getProperty("java.version")}); skipped below")
        assertTrue("too many unassigned code points: ${newInPython.size}", newInPython.size < 1000)

        for (key in listOf("isupper_toggles", "islower_toggles")) {
            val toggles = doc.getValue(key).jsonArray.map { it.jsonPrimitive.int }
            var state = false
            var next = 0
            val diffs = ArrayList<String>()
            for (cp in 0 until 0x110000) {
                if (next < toggles.size && toggles[next] == cp) {
                    state = !state
                    next++
                }
                if (cp in newInPython || cp in 0xD800..0xDFFF) continue
                val jvm = if (key == "isupper_toggles") pyIsUpper(cpString(cp)) else pyIsLower(cpString(cp))
                if (jvm != state) diffs.add("U+%04X".format(cp))
            }
            assertEquals("$key differ at $diffs", emptyList<String>(), diffs.take(20))
        }

        val cleanup = Mismatches("unicode cleanup of single code points")
        for (run in doc.getValue("cleanup").jsonArray) {
            val first = run.jsonArray[0].jsonPrimitive.int
            val count = run.jsonArray[1].jsonPrimitive.int
            val out = run.jsonArray[2].strOrNull  // null: the code point itself
            for (cp in first until first + count) {
                if (cp in newInPython) continue
                val expected = out ?: cpString(cp)
                cleanup.check("U+%04X".format(cp), expected, unicodeCleanup(cpString(cp)))
            }
        }
        cleanup.assertNone()

        val case = Mismatches("lower, upper, casefold, title")
        for (row in doc.getValue("case").jsonArray) {
            val cp = row.jsonArray[0].jsonPrimitive.int
            if (cp in newInPython) continue
            val ch = cpString(cp)
            val expected = (1..4).map { row.jsonArray[it].strOrNull ?: ch }
            case.check("U+%04X".format(cp), expected, listOf(pyLower(ch), pyUpper(ch), pyCasefold(ch), pyTitle(ch)))
        }
        case.assertNone()

        val ignorable = BooleanArray(0x110000)
        for (range in doc.getValue("case_ignorable").jsonArray) {
            for (cp in range.jsonArray[0].jsonPrimitive.int..range.jsonArray[1].jsonPrimitive.int) ignorable[cp] = true
        }
        val caseIgnorable = Mismatches("Case_Ignorable")
        for (cp in 0 until 0x110000) {
            if (cp in newInPython || cp in 0xD800..0xDFFF) continue
            caseIgnorable.check("U+%04X".format(cp), ignorable[cp], pyIsCaseIgnorable(cp))
        }
        caseIgnorable.assertNone()

        val sigma = Mismatches("lower and title of a capital sigma in context")
        for (row in doc.getValue("sigma").jsonArray) {
            val (text, lower, title) = row.jsonArray.map { it.str }
            sigma.check(text, listOf(lower, title), listOf(pyLower(text), pyTitle(text)))
        }
        sigma.assertNone()
    }

    @Test
    fun examplesFromThePythonTests() {
        // From tests/test_speech.py (the fixtures hold these too); here as a readable summary.
        assertEquals("", normalizeForSpeech("😂😂"))
        assertEquals("The Ask Historians subreddit is great.", normalizeForSpeech("r/AskHistorians is great."))
        assertEquals("the G P U (500 dollars)", normalizeForSpeech("the GPU", mapOf("GPU" to "G P U (\$500)")))
        assertEquals(listOf(300, 300, 300, 100), splitForSynthesis("x".repeat(1000), 300).map { it.first.length })
        assertEquals(emptyList<Pair<String, Double>>(), splitForSynthesis("   ", 300))
        assertEquals("Some User", speakableUsername("u/Some_User123"))
        assertEquals(null, speakableUsername("xkq7vzp"))
        assertEquals("Explain Like I'm Five", speakableSubreddit("explainlikeimfive"))
        assertEquals("Wikipedia", spokenDomain("en.wikipedia.org"))
    }
}
