package app.forumlistener.local

import android.util.Base64
import app.forumlistener.data.api.Credentials
import app.forumlistener.data.session.SecretBox
import java.io.File
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Phone-only mode: the app runs without a Listener server. The phone answers API v1 itself
 * ([LocalServer], an OkHttp interceptor), keeps its library in its own files ([LocalStore]),
 * writes digests with the user's own Claude API key and records episodes with Android's voices.
 *
 * The app "pairs" with [BASE_URL], an address that can't exist on any network (`.invalid` is
 * reserved), so every screen keeps talking API v1 and nothing else changes.
 */
object LocalMode {
    const val HOST = "on-this-phone.invalid"
    const val BASE_URL = "http://$HOST/"
    const val TOKEN = "on-this-phone"
    const val DEVICE_ID = "this-phone"
    /** The folder (in the app's private files) that holds the library and the sealed key. */
    const val DIRECTORY = "on-this-phone"

    val baseUrl: HttpUrl = BASE_URL.toHttpUrl()

    fun isLocal(url: HttpUrl?): Boolean = url?.host == HOST
    fun isLocal(serverUrl: String?): Boolean = isLocal(serverUrl?.toHttpUrlOrNull())
    fun isLocal(credentials: Credentials?): Boolean = isLocal(credentials?.baseUrl)
}

/**
 * The user's Claude API key, sealed with a key that never leaves this phone's keystore. It is
 * sent only to the Claude API. [present] can be read on any thread.
 */
class ClaudeKeyStore(private val file: File, private val box: SecretBox) {
    @Volatile private var cached: String? = null
    @Volatile private var loaded = false

    val present: Boolean get() = get() != null

    /** A key was saved (it may no longer open, if the keystore was reset). */
    val saved: Boolean get() = file.isFile

    @Synchronized
    fun get(): String? {
        if (loaded) return cached
        cached = try {
            if (file.isFile) box.open(Base64.decode(file.readText(), Base64.NO_WRAP)).decodeToString().ifBlank { null } else null
        } catch (e: Exception) {
            null // the keystore key is gone (e.g. the app's data moved to a new phone): type the key again
        }
        loaded = true
        return cached
    }

    @Synchronized
    fun set(key: String) {
        val clean = key.trim()
        require(looksLikeKey(clean)) { "That doesn't look like a Claude API key (they start with sk-ant-)." }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(Base64.encodeToString(box.seal(clean.encodeToByteArray()), Base64.NO_WRAP))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
        cached = clean
        loaded = true
    }

    @Synchronized
    fun clear() {
        file.delete()
        cached = null
        loaded = true
    }

    companion object {
        fun looksLikeKey(text: String): Boolean =
            text.startsWith("sk-ant-") && text.length in 20..400 && text.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
}
