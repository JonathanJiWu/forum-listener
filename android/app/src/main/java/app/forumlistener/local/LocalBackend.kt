package app.forumlistener.local

import android.content.Context
import java.io.File

/**
 * Phone-only mode in one place: the library on this phone, the job runner, the voices and the
 * API v1 handler the app talks to (through [LocalInterceptor]). Created the first time the app
 * uses phone-only mode; starts any jobs the app was stopped in the middle of.
 */
class LocalBackend(
    context: Context,
    keys: ClaudeKeyStore,
    appVersion: String,
    deviceName: () -> String,
    voices: PhoneVoices = AndroidSpeech(context),
    root: File = File(context.applicationContext.filesDir, LocalMode.DIRECTORY),
    /** Tests point Claude calls at a mock server; null is Anthropic's API. */
    claudeBaseUrl: String? = null,
    /** Tests run jobs themselves; the app starts them as soon as they are queued. */
    startJobs: Boolean = true,
) {
    private val appContext = context.applicationContext
    val store: LocalStore = LocalStore(root)
    val services: LocalServices = LocalServices(store)
    val engine: LocalEngine = LocalEngine(store, services, keys, maxCostUsd = { server.maxCostUsd() }, baseUrl = claudeBaseUrl)
    val runner: LocalJobRunner = LocalJobRunner(store, services, engine, voices) {
        RunSettings(server.maxCostUsd(), server.currentVoice(), server.secondVoice(), server.speed())
    }
    val jobs: LocalJobs = LocalJobs(appContext, store) { runner }
    val server: LocalServer = LocalServer(store, services, engine, jobs, voices, keys, appVersion, deviceName)

    init {
        jobs.onFinished = { notifyFinished(appContext, store, it) }
        store.requeueInterruptedJobs()
        if (startJobs) jobs.wake() else jobs.paused = true
    }

    /** The audio of an episode made on this phone, if it's there. */
    fun audioFile(episodeId: String): File? =
        store.getEpisode(episodeId)?.let { store.episodeFile(it, it.audioFile) }?.takeIf { it.isFile }
}
