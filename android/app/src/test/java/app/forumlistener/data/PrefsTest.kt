package app.forumlistener.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The settings, and how the app reads and writes its DataStores. DataStore runs parts of a read or
 * write on its caller's dispatcher while holding a lock on the store; a test's main thread drops
 * what's left when the test ends, which left the store locked for every test after it.
 */
class PrefsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun store(name: String) = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "$name.preferences_pb") }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `changes made one after another are all saved, in order`() = runBlocking {
        val prefs = AppPrefs(store("prefs"), scope)
        prefs.update { it.copy(captureMode = "visible") }
        prefs.update { it.copy(maxComments = 5000) }
        prefs.update { it.copy(captureMode = "full") }
        prefs.update { it.copy(topPeriod = "year") }
        val saved = withTimeout(10_000) { prefs.settings.first { it.topPeriod == "year" } }
        assertEquals(AppSettings(captureMode = "full", maxComments = 5000, topPeriod = "year"), saved)
    }

    @Test
    fun `the settings are read and saved even after another app's thread stopped while reading them`() = runBlocking {
        for (steps in 0..STEPS) {
            val store = store("prefs-$steps")
            val thread = Stopping(steps)
            AppPrefs(store, CoroutineScope(thread)) // a test's app
            thread.awaitStop() // the test ends
            val prefs = AppPrefs(store, scope) // the next test's
            prefs.update { it.copy(captureMode = "visible") }
            withTimeout(10_000) { prefs.settings.first { it.captureMode == "visible" } }
        }
    }

    @Test
    fun `a read whose caller's thread stops partway doesn't hold up later ones`() =
        stopsPartway(first = { it.readOnIo() }, then = { it.readOnIo() })

    @Test
    fun `an edit whose caller's thread stops partway doesn't hold up later ones`() {
        val key = stringPreferencesKey("k")
        stopsPartway(first = { store -> store.editOnIo { it[key] = "first" } }, then = { store -> store.editOnIo { it[key] = "second" } })
    }

    /** Starts [first] from a thread that stops after running a few of its steps (each number in turn), then runs [then]. */
    private fun stopsPartway(first: suspend (DataStore<Preferences>) -> Unit, then: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        for (steps in 0..STEPS) {
            val store = store("store-$steps")
            val thread = Stopping(steps)
            CoroutineScope(thread).launch(start = CoroutineStart.UNDISPATCHED) { first(store) }
            thread.awaitStop()
            withTimeout(10_000) { then(store) }
        }
    }

    /** Runs the first [steps] things it's given straight away, then nothing more: a test's main thread when the test ends. */
    private class Stopping(private val steps: Int) : CoroutineDispatcher() {
        private val ran = AtomicInteger()
        @Volatile private var dropped = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (ran.getAndIncrement() < steps) block.run() else dropped = true
        }

        /** Until it has left something undone, or what runs on it has had time to finish without stopping. */
        suspend fun awaitStop() {
            withTimeoutOrNull(200) { while (!dropped) delay(1) }
        }
    }

    private companion object {
        /** More than the times DataStore comes back to its caller during a read or an edit. */
        const val STEPS = 6
    }
}
