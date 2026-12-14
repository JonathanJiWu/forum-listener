package app.forumlistener.digest.pipeline

import app.forumlistener.digest.llm.ConsolidateRequest
import app.forumlistener.digest.llm.Engine
import app.forumlistener.digest.llm.EngineError
import app.forumlistener.digest.llm.ExtractRequest
import app.forumlistener.digest.llm.Usage
import app.forumlistener.digest.schema.ConsolidationOutput
import app.forumlistener.digest.schema.ExtractionOutput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Extraction runs several calls at once with Python's semantics: progress counts every finished part, a failure
 * stops new calls and lets the running ones finish before it goes up, and so does cancelling.
 */
class ParallelExtractionTest {
    /** Reached consolidation: extraction is over. */
    private class Extracted : RuntimeException()

    /** Extracts nothing (every comment is noise), slowly; fails on [failOn]. */
    private class SlowEngine(
        private val failOn: String? = null,
        private val delayMs: Long = 150,
        override val deterministic: Boolean = false,
    ) : Engine {
        override val name: String = "slow"
        val running = AtomicInteger()
        val maxRunning = AtomicInteger()
        val started: MutableList<String> = CopyOnWriteArrayList()

        override fun extract(req: ExtractRequest): Pair<ExtractionOutput, Usage> {
            started.add(req.chunk.id)
            maxRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                if (req.chunk.id == failOn) {
                    Thread.sleep(20)
                    throw EngineError("The extract call failed: boom")
                }
                Thread.sleep(delayMs)
                val output = ExtractionOutput(mutableListOf(), mutableListOf(), req.chunk.commentIds.toMutableList())
                return output to Usage(model = "claude-test-model", inputTokens = 10, outputTokens = 5, costUsd = 0.001)
            } finally {
                running.decrementAndGet()
            }
        }

        override fun consolidate(req: ConsolidateRequest): Pair<ConsolidationOutput, Usage> = throw Extracted()
    }

    private val snapshot = loadSnapshot("cmv_remote_work")

    private fun pipeline(engine: Engine, reporter: Reporter = Reporter()) = Pipeline(engine, reporter = reporter, concurrency = 4).also {
        it.chunkMaxTokens = 300
        it.chunkMinTokens = 100
    }

    private val chunks: Int by lazy { triage(snapshot, 2000, 300, 100).chunks.size }

    @Test
    fun progressCountsEveryPart() {
        assertTrue("enough parts to run four at once", chunks >= 8)
        val engine = SlowEngine(delayMs = 30)
        val events = Events()
        try {
            pipeline(engine, events.reporter()).run(snapshot, DigestOptions())
            fail("expected to stop at consolidation")
        } catch (e: Extracted) {
            // extraction finished
        }
        assertEquals(chunks, engine.started.size)
        assertTrue("several calls at once", engine.maxRunning.get() in 2..4)
        val done = events.json().map { it.toString() }
            .mapNotNull { Regex("Reading comments: (\\d+) of (\\d+) parts done").find(it) }
            .onEach { assertEquals(chunks.toString(), it.groupValues[2]) }
            .map { it.groupValues[1].toInt() }
        assertEquals((0..chunks).toList(), done.sorted())
        val records = events.json().count { it.toString().startsWith("[\"record\",\"extract\"") }
        assertEquals(chunks, records)
    }

    @Test
    fun aFailureStopsNewCallsAndWaitsForRunningOnes() {
        val engine = SlowEngine(failOn = "k2", delayMs = 300)
        try {
            pipeline(engine).run(snapshot, DigestOptions())
            fail("expected the engine's error")
        } catch (e: EngineError) {
            assertEquals("The extract call failed: boom", e.message)
        }
        assertEquals("no call is still running when the error goes up", 0, engine.running.get())
        assertTrue("queued parts don't start: ${engine.started}", engine.started.size < chunks)
        assertTrue(engine.maxRunning.get() <= 4)
    }

    @Test
    fun cancellingStopsNewCalls() {
        val engine = SlowEngine(delayMs = 200)
        val checks = AtomicInteger()
        val reporter = Reporter(cancelled = { checks.incrementAndGet() > 6 })
        try {
            pipeline(engine, reporter).run(snapshot, DigestOptions())
            fail("expected Cancelled")
        } catch (e: Cancelled) {
            assertEquals("Cancelled.", e.message)
        }
        assertEquals(0, engine.running.get())
        assertTrue("started: ${engine.started}", engine.started.size < chunks)
    }

    @Test
    fun aDeterministicEngineRunsOneCallAtATime() {
        val engine = SlowEngine(delayMs = 5, deterministic = true)
        try {
            pipeline(engine).run(snapshot, DigestOptions())
        } catch (e: Extracted) {
            // extraction finished
        }
        assertEquals(1, engine.maxRunning.get())
        assertEquals(chunks, engine.started.size)
    }
}
