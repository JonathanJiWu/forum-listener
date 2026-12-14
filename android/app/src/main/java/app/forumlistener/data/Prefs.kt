package app.forumlistener.data

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.forumlistener.core.RedditUrls
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * This phone's own settings. The capture settings match the browser extension's (mode, comment
 * cap, pause between Reddit requests), with the same defaults and limits.
 */
data class AppSettings(
    val captureMode: String = "full",
    val maxComments: Int = 2000,
    val delayMs: Int = 1000,
    val playbackSpeed: Float = 1.0f,
    val skipBackS: Int = 15,
    val skipForwardS: Int = 30,
    val downloadOnWifiOnly: Boolean = false,
    val notificationsAsked: Boolean = false,
    /** The period of the top posts the Browse page's Deep answers picks open (Reddit's `t=`). */
    val topPeriod: String = RedditUrls.DEFAULT_TOP_PERIOD,
) {
    companion object {
        val MAX_COMMENT_CHOICES = listOf(500, 2000, 5000, 0) // 0: no cap
        const val MIN_DELAY_MS = 500
        const val MAX_DELAY_MS = 60_000
        val DELAY_CHOICES = listOf(500, 1000, 2000, 5000)
        val SPEEDS = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.75f, 2.0f)
    }
}

class AppPrefs(private val store: DataStore<Preferences>, scope: CoroutineScope) {
    val settings: StateFlow<AppSettings> = store.data.map(::read)
        .flowOn(Dispatchers.IO) // see editOnIo
        .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    /** Changes waiting to be saved, in the order they were made. */
    private val changes = Channel<(AppSettings) -> AppSettings>(Channel.UNLIMITED)

    init {
        // Saved one at a time on the app's scope, so leaving the screen that made a change doesn't
        // cancel it, and off the main thread (see editOnIo).
        scope.launch(Dispatchers.IO) {
            for (change in changes) {
                try {
                    store.edit { p -> write(p, change(read(p))) }
                } catch (e: IOException) {
                    Log.w("AppPrefs", "Couldn't save the settings", e)
                }
            }
        }
    }

    /**
     * Saves a change in the background. It applies to the settings as saved, not to [settings],
     * which can still lag behind a change made just before.
     */
    fun update(change: (AppSettings) -> AppSettings) {
        changes.trySend(change)
    }

    private fun read(p: Preferences) = AppSettings(
        captureMode = p[CAPTURE_MODE]?.takeIf { it == "full" || it == "visible" } ?: "full",
        maxComments = p[MAX_COMMENTS]?.takeIf { it in AppSettings.MAX_COMMENT_CHOICES } ?: 2000,
        delayMs = (p[DELAY_MS] ?: 1000).coerceIn(AppSettings.MIN_DELAY_MS, AppSettings.MAX_DELAY_MS),
        playbackSpeed = (p[SPEED] ?: 1.0f).coerceIn(0.5f, 2.0f),
        skipBackS = p[SKIP_BACK] ?: 15,
        skipForwardS = p[SKIP_FORWARD] ?: 30,
        downloadOnWifiOnly = p[WIFI_ONLY] ?: false,
        notificationsAsked = p[NOTIFICATIONS_ASKED] ?: false,
        topPeriod = RedditUrls.topPeriodOrDefault(p[TOP_PERIOD]),
    )

    private fun write(p: MutablePreferences, s: AppSettings) {
        p[CAPTURE_MODE] = s.captureMode
        p[MAX_COMMENTS] = s.maxComments
        p[DELAY_MS] = s.delayMs.coerceIn(AppSettings.MIN_DELAY_MS, AppSettings.MAX_DELAY_MS)
        p[SPEED] = s.playbackSpeed
        p[SKIP_BACK] = s.skipBackS
        p[SKIP_FORWARD] = s.skipForwardS
        p[WIFI_ONLY] = s.downloadOnWifiOnly
        p[NOTIFICATIONS_ASKED] = s.notificationsAsked
        p[TOP_PERIOD] = RedditUrls.topPeriodOrDefault(s.topPeriod)
    }

    private companion object {
        val CAPTURE_MODE = stringPreferencesKey("capture_mode")
        val MAX_COMMENTS = intPreferencesKey("capture_max_comments")
        val DELAY_MS = intPreferencesKey("capture_delay_ms")
        val SPEED = floatPreferencesKey("playback_speed")
        val SKIP_BACK = intPreferencesKey("skip_back_s")
        val SKIP_FORWARD = intPreferencesKey("skip_forward_s")
        val WIFI_ONLY = booleanPreferencesKey("download_wifi_only")
        val NOTIFICATIONS_ASKED = booleanPreferencesKey("notifications_asked")
        val TOP_PERIOD = stringPreferencesKey("browse_top_period")
    }
}

/**
 * [edit] on the IO dispatcher. DataStore runs parts of a read or write on the dispatcher it was
 * called from while holding a lock on the store: the first read's, and the write lock while an edit
 * makes its change. From the main thread they wait for the UI, and if that dispatcher never runs them
 * (a test's main thread drops what's left when the test ends) the store stays locked for good: no
 * later read or write of it ever ends.
 */
internal suspend fun DataStore<Preferences>.editOnIo(transform: suspend (MutablePreferences) -> Unit): Preferences =
    withContext(Dispatchers.IO) { edit(transform) }

/** The stored preferences, read on the IO dispatcher (see [editOnIo]). */
internal suspend fun DataStore<Preferences>.readOnIo(): Preferences = withContext(Dispatchers.IO) { data.first() }
