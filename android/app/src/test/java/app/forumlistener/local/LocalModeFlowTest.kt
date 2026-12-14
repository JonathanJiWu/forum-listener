package app.forumlistener.local

import android.app.Application
import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.forumlistener.AppContainer
import app.forumlistener.playback.PlaybackService
import app.forumlistener.ui.Launch
import app.forumlistener.ui.ListenerRoot
import app.forumlistener.ui.PlainBox
import app.forumlistener.ui.browse.BrowserController
import app.forumlistener.ui.common.LocalContainer
import app.forumlistener.ui.common.LocalSnackbar
import app.forumlistener.ui.theme.ListenerTheme
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The app on its own, without a computer: choosing it, the home screen, and adding a Claude key. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class LocalModeFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val launches = MutableStateFlow<List<Launch>>(emptyList())
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        shadowOf(context as Application).declareComponentUnbindable(ComponentName(context, PlaybackService::class.java))
        File(context.filesDir, LocalMode.DIRECTORY).deleteRecursively()
        container = AppContainer(context, PlainBox()) { FakeVoices() }
        runBlocking { container.session.clear() }
    }

    private fun show() {
        val browser = BrowserController(compose.activity, container)
        compose.setContent {
            val snackbar = remember { SnackbarHostState() }
            CompositionLocalProvider(LocalContainer provides container, LocalSnackbar provides snackbar) {
                ListenerTheme { ListenerRoot(browser, launches) }
            }
        }
    }

    private fun waitFor(text: String, substring: Boolean = false) {
        try {
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: Throwable) {
            println(compose.onRoot(useUnmergedTree = true).printToString())
            throw e
        }
    }

    /** Scrolls a screen's list (lazy, so its items off screen don't exist yet) to some text. */
    private fun scrollTo(text: String) {
        compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText(text, substring = true))
    }

    @Test
    fun `choosing this phone only opens the app without a server, and the key is added in Settings`() {
        show()
        waitFor("How do you want to use Forum Listener?")
        compose.onNodeWithText("Use on this phone only").performScrollTo().performClick()

        waitFor("Turn a Reddit thread into a digest you can listen to")
        assertTrue(container.isLocal)
        assertEquals(LocalMode.BASE_URL, container.session.pairing.value!!.serverUrl)

        compose.onNode(hasText("Settings") and isSelectable()).performClick()
        waitFor("On this phone only", substring = true)
        // Things only a computer has are not offered.
        assertTrue(compose.onAllNodesWithText("Paired devices").fetchSemanticsNodes().isEmpty())
        scrollTo("Claude API key")
        waitFor("Needed to make digests", substring = true)
        assertTrue(compose.onAllNodesWithText("Podcast feed", substring = true).fetchSemanticsNodes().isEmpty())

        scrollTo("Get a key")
        assertFalse(container.claudeKey.present)
        compose.onNodeWithContentDescription("Claude API key").performTextInput("sk-ant-api03-" + "x".repeat(60))
        compose.onAllNodes(hasText("Save") and hasClickAction() and isEnabled()).onFirst().performClick()
        waitFor("Saved on this phone. Digests are billed to it by Anthropic.")
        assertTrue(container.claudeKey.present)
        assertEquals("sk-ant-api03-" + "x".repeat(60), container.claudeKey.get())

        // The voices are the phone's own.
        scrollTo("United States English, voice 1")
    }
}
