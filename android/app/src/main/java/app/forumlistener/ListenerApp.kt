package app.forumlistener

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.forumlistener.data.AppPrefs
import app.forumlistener.data.Downloads
import app.forumlistener.data.JobWatcher
import app.forumlistener.data.PositionStore
import app.forumlistener.data.ProgressSync
import app.forumlistener.data.api.JobEvents
import app.forumlistener.data.api.ListenerApi
import app.forumlistener.data.session.KeystoreSecretBox
import app.forumlistener.data.session.SecretBox
import app.forumlistener.data.session.SessionStore
import app.forumlistener.local.AndroidSpeech
import app.forumlistener.local.ClaudeKeyStore
import app.forumlistener.local.LocalBackend
import app.forumlistener.local.LocalInterceptor
import app.forumlistener.local.LocalJobService
import app.forumlistener.local.LocalMode
import app.forumlistener.local.PhoneVoices
import app.forumlistener.playback.PlayerConnection
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient

private val Context.sessionStore by preferencesDataStore("session")
private val Context.prefsStore by preferencesDataStore("prefs")
private val Context.positionsStore by preferencesDataStore("positions")

class ListenerApp : Application() {
    lateinit var container: AppContainer
        private set

    @Volatile var inForeground = false
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this, KeystoreSecretBox())
        JobWatcher.createChannels(this)
        LocalJobService.createChannel(this)
        if (container.isLocal) {
            // Phone-only mode: open the library and pick up any job the app was stopped in the middle of.
            container.scope.launch(Dispatchers.IO) { container.local }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                inForeground = true
            }

            override fun onStop(owner: LifecycleOwner) {
                inForeground = false
            }
        })
    }
}

/**
 * Everything the screens and services share, created once per process. [phoneVoices] reads
 * episodes in phone-only mode (tests pass a fake: Robolectric has no speech engine).
 */
class AppContainer(
    context: Context,
    secretBox: SecretBox,
    private val phoneVoices: (Context) -> PhoneVoices = ::AndroidSpeech,
) {
    val appContext: Context = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val session = SessionStore(appContext.sessionStore, secretBox).also {
        // Tiny (a few keys); read once so the first screen knows whether this phone is paired.
        runBlocking { it.load() }
    }
    val prefs = AppPrefs(appContext.prefsStore, scope)

    /** The Claude API key for phone-only mode, sealed with the Android Keystore. */
    val claudeKey = ClaudeKeyStore(File(File(appContext.filesDir, LocalMode.DIRECTORY), "claude-key"), secretBox)

    /** Phone-only mode: the library, jobs and API v1 on this phone (opened when first used). */
    val local: LocalBackend by lazy {
        LocalBackend(appContext, claudeKey, BuildConfig.VERSION_NAME, deviceName = {
            session.pairing.value?.deviceName?.ifBlank { null } ?: android.os.Build.MODEL.orEmpty()
        }, voices = phoneVoices(appContext))
    }

    /** True when the app runs on its own, without a computer. */
    val isLocal: Boolean get() = LocalMode.isLocal(session.credentials())

    /** The audio of an episode made on this phone (phone-only mode), or null. */
    fun localAudioFile(episodeId: String): File? = if (isLocal) local.audioFile(episodeId) else null

    /** For API calls: the token is added by ListenerApi itself. In phone-only mode the phone answers them. */
    val http: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(LocalInterceptor { local.server })
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    /** For audio (streaming and downloads): adds the token to requests for the paired server only. */
    val mediaClient: OkHttpClient = http.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val creds = session.credentials()
            val sameServer = creds != null && request.url.host == creds.baseUrl.host && request.url.port == creds.baseUrl.port
            chain.proceed(if (sameServer) request.newBuilder().header("Authorization", "Bearer ${creds.token}").build() else request)
        })
        .build()

    val api = ListenerApi(http, credentials = { session.credentials() }, onUnauthorized = { detail ->
        scope.launch { if (session.pairing.value != null) session.clear(detail) }
    })
    val jobEvents = JobEvents(api, http)
    val positions = PositionStore(appContext.positionsStore)
    val progressSync = ProgressSync(api, positions, appContext)
    val downloads = Downloads(appContext, prefs)
    val jobWatcher = JobWatcher(appContext) { isLocal }
    val player by lazy { PlayerConnection(appContext, this) }
}
