package app.forumlistener.local

import app.forumlistener.data.api.ApiJson
import app.forumlistener.data.api.BrowseStart
import app.forumlistener.data.api.Costs
import app.forumlistener.data.api.Device
import app.forumlistener.data.api.DeviceList
import app.forumlistener.data.api.DigestEnvelope
import app.forumlistener.data.api.EditResponse
import app.forumlistener.data.api.ErrorBody
import app.forumlistener.data.api.JobDetail
import app.forumlistener.data.api.JobEnvelope
import app.forumlistener.data.api.JobList
import app.forumlistener.data.api.Library
import app.forumlistener.data.api.LinkCheck
import app.forumlistener.data.api.MeResponse
import app.forumlistener.data.api.Progress
import app.forumlistener.data.api.RecentThread
import app.forumlistener.data.api.ServerInfo
import app.forumlistener.data.api.ServerSettings
import app.forumlistener.data.api.SnapshotRef
import app.forumlistener.data.api.ThreadRef
import app.forumlistener.data.api.TtsEngine
import app.forumlistener.data.api.VersionList
import app.forumlistener.data.api.VoiceModel
import app.forumlistener.core.RedditUrls
import app.forumlistener.digest.thread.CaptureException
import app.forumlistener.digest.thread.MAX_BUNDLE_BYTES
import java.io.File
import java.io.FileInputStream
import java.io.InterruptedIOException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.serializer
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import okio.source

/** An API error: [status] and the `detail` shown to the user (and, for an edit conflict, the digest as it is now). */
class HttpError(val status: Int, val detail: String, val extra: Pair<String, JsonElement>? = null) : RuntimeException(detail)

/** Sends this app's API v1 requests for [LocalMode.HOST] to [server]; everything else goes to the network. */
class LocalInterceptor(private val server: () -> LocalServer) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!LocalMode.isLocal(request.url)) return chain.proceed(request)
        return server().handle(request)
    }
}

/**
 * API v1 (listener/web/api.py), answered on the phone. The same endpoints, status codes and
 * error messages; only what needs a computer is missing (other devices, the voice download, the
 * podcast feed and the web app).
 */
class LocalServer(
    val store: LocalStore,
    val services: LocalServices,
    private val engine: LocalEngine,
    private val jobs: LocalJobs,
    private val speech: LocalSpeech,
    private val keys: ClaudeKeyStore,
    private val appVersion: String,
    private val deviceName: () -> String,
) {
    private val jsonType = "application/json".toMediaType()

    fun handle(request: Request): Response = try {
        route(request)
    } catch (e: HttpError) {
        val body = if (e.extra == null) encode(ErrorBody.serializer(), ErrorBody(e.detail))
        else ApiJson.encodeToString(JsonObject.serializer(), JsonObject(mapOf("detail" to JsonPrimitive(e.detail), e.extra)))
        respond(request, e.status, body.toResponseBody(jsonType))
    } catch (e: InterruptedIOException) {
        throw e
    } catch (e: Exception) {
        respond(request, 500, encode(ErrorBody.serializer(), ErrorBody("Something went wrong on this phone (${e.javaClass.simpleName}: ${e.message}).")).toResponseBody(jsonType))
    }

    // ---------------------------------------------------------------------- routing
    private fun route(request: Request): Response {
        val segments = request.url.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "api" || segments[1] != "v1") throw HttpError(404, "Not Found")
        val path = segments.drop(2)
        val method = request.method
        val r = Call(request, path)
        return when {
            path == listOf("info") -> r.get { ok(ServerInfo("forum-listener", appVersion, 1, "", false)) }
            path == listOf("pair") -> throw HttpError(403, "This app works on its own on this phone; there's no server to pair with.")
            path == listOf("me") -> r.get { ok(MeResponse(thisDevice())) }
            path == listOf("unpair") -> r.post { noContent() }
            path == listOf("devices") -> r.get { ok(DeviceList(listOf(thisDevice()))) }
            path.size == 2 && path[0] == "devices" -> r.delete { throw HttpError(404, "That device isn't paired.") }
            path == listOf("browse") -> r.get { ok(browse()) }
            path == listOf("browse", "favorites") -> r.put {
                val names = r.json().listAt("favorites").map { (it as? JsonPrimitive)?.content.orEmpty() }
                if (names.size > 200) throw HttpError(422, "favorites: List should have at most 200 items after validation")
                try {
                    services.setFavorites(names)
                } catch (e: IllegalArgumentException) {
                    throw HttpError(422, e.message.orEmpty())
                }
                ok(browse())
            }
            path == listOf("links") -> r.post { ok(checkLink(r.json().strAt("url").orEmpty())) }
            path == listOf("captures") -> r.post { capture(this) }
            path.size >= 2 && path[0] == "snapshots" -> snapshotRoutes(r, path[1], path.drop(2), method)
            path.size == 2 && path[0] == "threads" -> r.delete {
                store.getThread(path[1]) ?: throw HttpError(404, "That thread isn't in your library.")
                store.deleteThread(path[1])
                noContent()
            }
            path == listOf("jobs") -> r.get {
                val active = request.url.queryParameter("active") == "true"
                val limit = (request.url.queryParameter("limit")?.toIntOrNull() ?: 30).coerceIn(1, 100)
                ok(JobList(store.listJobs(activeOnly = active, limit = limit).map { jobPayload(store, it, withTitle = true) }))
            }
            path.size >= 2 && path[0] == "jobs" -> jobRoutes(r, path[1], path.drop(2))
            path == listOf("library") -> r.get {
                val q = request.url.queryParameter("q").orEmpty().trim().ifEmpty { null }
                val limit = (request.url.queryParameter("limit")?.toIntOrNull() ?: 100).coerceIn(1, 300)
                ok(Library(store.listDigests(query = q, limit = limit).map { libraryItem(store, it) }, store.listJobs(activeOnly = true).size))
            }
            path.size >= 2 && path[0] == "digests" -> digestRoutes(r, path[1], path.drop(2))
            path.size >= 2 && path[0] == "episodes" -> episodeRoutes(r, path[1], path.drop(2))
            path == listOf("settings") -> when (method) {
                "GET" -> r.ok(settings())
                "PATCH" -> {
                    val values = r.jsonOrNull() ?: throw HttpError(400, "The request body must be a JSON object.")
                    val cleaned = try {
                        services.cleanPreferences(values, speech.voiceNames())
                    } catch (e: IllegalArgumentException) {
                        throw HttpError(422, e.message.orEmpty())
                    }
                    services.savePreferences(cleaned)
                    r.ok(settings())
                }
                else -> methodNotAllowed()
            }
            path == listOf("settings", "voice-preview") -> r.get {
                val speed = request.url.queryParameter("speed")?.toDoubleOrNull() ?: 1.0
                if (speed !in 0.5..2.0) throw HttpError(422, "speed must be between 0.5 and 2.")
                val voice = request.url.queryParameter("voice").orEmpty().ifEmpty { currentVoice() }
                val wav = try {
                    speech.previewWav(voice, speed)
                } catch (e: SpeechException) {
                    throw HttpError(400, e.message.orEmpty())
                }
                respond(request, 200, wav.toResponseBody("audio/wav".toMediaType()), Headers.headersOf("Cache-Control", "private, max-age=600"))
            }
            path == listOf("settings", "voice-model") -> r.post {
                throw HttpError(409, "This phone reads episodes with its own voices; there's no voice model to download.")
            }
            else -> throw HttpError(404, "Not Found")
        }
    }

    private fun snapshotRoutes(r: Call, id: String, rest: List<String>, method: String): Response = when (rest) {
        emptyList<String>() -> r.get {
            val (meta, snap) = snapshot(id)
            val options = engine.options(services.lastOptions())
            ok(snapshotPayload(store, meta, snap, engine.apiOptions(options), engine.estimate(snap, options), engine.name, maxCostUsd()))
        }
        listOf("estimate") -> r.post {
            val (_, snap) = snapshot(id)
            ok(engine.estimate(snap, options(r.json())))
        }
        listOf("digests") -> r.post {
            val options = options(r.json())
            if (!keys.present) {
                throw HttpError(409, "Add your Claude API key in Settings first: this phone writes digests with Claude, billed to your key.")
            }
            val jobId = try {
                services.startDigest(id, engine.optionsJson(options))
            } catch (e: NoSuchElementException) {
                throw HttpError(404, "That capture doesn't exist.")
            }
            services.rememberOptions(engine.optionsJson(options))
            jobs.wake()
            ok(JobEnvelope(jobPayload(store, store.getJob(jobId)!!)), 202)
        }
        else -> if (method in setOf("GET", "POST")) throw HttpError(404, "Not Found") else methodNotAllowed()
    }

    private fun jobRoutes(r: Call, id: String, rest: List<String>): Response {
        fun job() = store.getJob(id) ?: throw HttpError(404, "That job doesn't exist.")
        return when (rest) {
            emptyList<String>() -> r.get {
                val row = job()
                val after = request.url.queryParameter("after")?.toLongOrNull() ?: 0
                ok(JobDetail(jobPayload(store, row, withTitle = true), store.jobLogs(id, after).map(::logPayload)))
            }
            listOf("events") -> r.get {
                job()
                val after = (request.header("Last-Event-ID") ?: request.url.queryParameter("after"))?.toLongOrNull() ?: 0
                respond(
                    request, 200, EventStream(id, after),
                    Headers.headersOf("Cache-Control", "no-cache", "X-Accel-Buffering", "no"),
                )
            }
            listOf("cancel") -> r.post {
                store.requestCancel(id) ?: throw HttpError(404, "That job doesn't exist.")
                ok(JobEnvelope(jobPayload(store, job())))
            }
            listOf("retry") -> r.post {
                job()
                val newId = services.retryJob(id)
                jobs.wake()
                ok(JobEnvelope(jobPayload(store, store.getJob(newId)!!)), 202)
            }
            else -> throw HttpError(404, "Not Found")
        }
    }

    private fun digestRoutes(r: Call, id: String, rest: List<String>): Response {
        val versionParam = r.request.url.queryParameter("version")?.toIntOrNull()
        return when (rest) {
            emptyList<String>() -> when (r.request.method) {
                "GET" -> r.ok(digestResponse(id, versionParam))
                "DELETE" -> {
                    store.getDigestRow(id) ?: throw HttpError(404, "That digest doesn't exist.")
                    store.deleteDigest(id)
                    r.noContent()
                }
                else -> methodNotAllowed()
            }
            listOf("edits") -> r.post {
                val body = r.json()
                val (meta, _) = digest(id)
                val base = body.intAt("base_version")
                if (base != null && base != meta.row.currentVersion) {
                    throw HttpError(
                        409,
                        "The digest changed on another device (it's now version ${meta.row.currentVersion}). Your screen has been refreshed.",
                        "digest" to ApiJson.encodeToJsonElement(app.forumlistener.data.api.Digest.serializer(), digestResponse(id)),
                    )
                }
                val action = body.strAt("action") ?: throw HttpError(422, "action: Field required")
                val checked = try {
                    services.applyEdit(engine, id, action, body.strAt("sentence_id"), body.strAt("section_id"), body.strAt("text"))
                } catch (e: LocalServices.MissingParameter) {
                    throw HttpError(422, "This edit needs a ${e.name}.")
                } catch (e: EditException) {
                    throw HttpError(422, e.message.orEmpty())
                } catch (e: NoSuchElementException) {
                    throw HttpError(404, "That digest doesn't exist.")
                }
                ok(EditResponse(checked, digestResponse(id)))
            }
            listOf("rewrite") -> r.post {
                val body = r.json()
                val sectionId = body.strAt("section_id") ?: throw HttpError(422, "section_id: Field required")
                val instruction = body.strAt("instruction").orEmpty()
                if (instruction.codePointCount(0, instruction.length) > 500) {
                    throw HttpError(422, "instruction: String should have at most 500 characters")
                }
                val (_, doc) = digest(id)
                if (doc.sections.none { it.id == sectionId }) throw HttpError(422, "That section is no longer in the digest; refresh and try again.")
                if (doc.engine == "heuristic") throw HttpError(409, "Rewriting a section needs the Claude engine.")
                if (!keys.present) throw HttpError(409, "Add your Claude API key in Settings to rewrite sections.")
                val jobId = services.startSectionRewrite(id, sectionId, instruction)
                jobs.wake()
                ok(JobEnvelope(jobPayload(store, store.getJob(jobId)!!)), 202)
            }
            listOf("script") -> r.post {
                val jobId = try {
                    services.startScriptRebuild(id)
                } catch (e: NoSuchElementException) {
                    throw HttpError(404, "That digest doesn't exist.")
                }
                jobs.wake()
                ok(JobEnvelope(jobPayload(store, store.getJob(jobId)!!)), 202)
            }
            listOf("audio") -> r.post {
                val approve = r.jsonOrNull()?.boolAt("approve") == true
                val jobId = try {
                    if (approve) {
                        store.getDigestRow(id) ?: throw NoSuchElementException(id)
                        services.approveDigest(id)
                    } else {
                        services.startAudio(id)
                    }
                } catch (e: NoSuchElementException) {
                    throw HttpError(404, "That digest doesn't exist.")
                }
                jobs.wake()
                ok(JobEnvelope(jobPayload(store, store.getJob(jobId)!!)), 202)
            }
            listOf("versions") -> r.get {
                val (meta, _) = digest(id)
                ok(VersionList(store.listDigestVersions(id).map { versionPayload(it, meta.row.currentVersion) }))
            }
            listOf("restore") -> r.post {
                val version = r.json().intAt("version")
                if (version == null || version < 1) throw HttpError(422, "version: Input should be greater than or equal to 1")
                try {
                    services.restoreVersion(id, version)
                } catch (e: NoSuchElementException) {
                    throw HttpError(404, "That version doesn't exist.")
                }
                ok(DigestEnvelope(digestResponse(id)))
            }
            listOf("export.md") -> r.get {
                val (_, doc) = digest(id, versionParam)
                respond(request, 200, engine.toMarkdown(doc).toResponseBody("text/markdown; charset=utf-8".toMediaType()))
            }
            else -> throw HttpError(404, "Not Found")
        }
    }

    private fun episodeRoutes(r: Call, id: String, rest: List<String>): Response {
        fun episode() = store.getEpisode(id) ?: throw HttpError(404, "That episode doesn't exist.")
        return when (rest) {
            emptyList<String>() -> when (r.request.method) {
                "GET" -> {
                    val ep = episode()
                    val current = store.getDigestRow(ep.digestId)?.currentVersion
                    r.ok(episodePayload(store, ep, current, speech::label))
                }
                "DELETE" -> {
                    episode()
                    store.deleteEpisode(id)
                    r.noContent()
                }
                else -> methodNotAllowed()
            }
            listOf("audio") -> r.get { audio(request, episode()) }
            listOf("progress") -> when (r.request.method) {
                "GET" -> {
                    episode()
                    r.ok(progressPayload(store.getPlayback(id), id))
                }
                "PUT" -> {
                    episode()
                    val body = r.json()
                    val position = body.doubleAt("position_s") ?: throw HttpError(422, "position_s: Field required")
                    if (position < 0) throw HttpError(422, "position_s: Input should be greater than or equal to 0")
                    val row = services.saveProgress(id, position, body.boolAt("finished") == true, deviceName())
                    r.ok(progressPayload(row, id))
                }
                else -> methodNotAllowed()
            }
            listOf("feed") -> r.post {
                episode()
                val inFeed = r.json().boolAt("in_feed") ?: throw HttpError(422, "in_feed: Field required")
                store.setEpisodeInFeed(id, inFeed)
                ok(episodeSummary(store, episode()))
            }
            else -> throw HttpError(404, "Not Found")
        }
    }

    // ----------------------------------------------------------------- endpoints
    private fun thisDevice() = Device(LocalMode.DEVICE_ID, deviceName(), "android", current = true)

    private fun browse(): BrowseStart {
        val favorites = services.favorites()
        val taken = favorites.mapTo(HashSet()) { it.lowercase() }
        return BrowseStart(
            favorites = favorites,
            suggestions = DeepAnswers.SUGGESTIONS.filter { it.lowercase() !in taken },
            deepAnswers = DeepAnswers.PICKS,
            recent = store.listThreads().take(12).map { RecentThread(it.id, it.title, it.subreddit, it.url) },
        )
    }

    private fun checkLink(raw: String): LinkCheck {
        if (raw.length > 4000) throw HttpError(422, "url: String should have at most 4000 characters")
        val link = RedditUrls.parse(raw.trim()) ?: throw HttpError(422, "That doesn't look like a link to a Reddit thread.")
        val thread = link.postId?.let { store.getThread(it) }
        val snapshots = if (thread != null) store.listSnapshots(thread.id) else emptyList()
        val digests = if (thread != null) store.listDigests(threadId = thread.id, limit = 5) else emptyList()
        return LinkCheck(
            kind = link.kind.name.lowercase(), postId = link.postId, commentId = link.commentId, subreddit = link.subreddit,
            url = link.url, needsBrowser = link.needsBrowser, sort = link.sort,
            thread = thread?.let { ThreadRef(it.id, it.title, it.subreddit) },
            snapshots = snapshots.take(5).map { SnapshotRef(it.id, it.capturedAt, it.commentCount) },
            digests = digests.map { libraryItem(store, it) },
        )
    }

    private fun capture(r: Call): Response {
        val body = r.request.body ?: throw HttpError(400, "The request had no capture in it.")
        if (body.contentLength() > MAX_BUNDLE_BYTES) throw HttpError(413, "The capture is larger than 64 MB.")
        val bytes = Buffer().also { body.writeTo(it) }.readByteArray()
        if (bytes.size > MAX_BUNDLE_BYTES) throw HttpError(413, "The capture is larger than 64 MB.")
        if (bytes.isEmpty()) throw HttpError(400, "The request had no capture in it.")
        val result = try {
            services.importCapture(bytes, source = "android_app")
        } catch (e: CaptureException) {
            throw HttpError(422, e.message.orEmpty())
        }
        return r.ok(captureResultPayload(result), 201)
    }

    private fun snapshot(id: String) = try {
        val meta = store.getSnapshot(id) ?: throw NoSuchElementException(id)
        meta to services.loadSnapshot(id)
    } catch (e: NoSuchElementException) {
        throw HttpError(404, "That capture doesn't exist (it may have been deleted).")
    }

    private fun options(body: JsonObject): app.forumlistener.digest.pipeline.DigestOptions {
        val values = body["options"] as? JsonObject ?: JsonObject(emptyMap())
        return try {
            engine.optionsFrom(values)
        } catch (e: IllegalArgumentException) {
            throw HttpError(422, e.message ?: "Some options are invalid.")
        }
    }

    private fun digest(id: String, version: Int? = null) = try {
        services.loadDigest(id, version)
    } catch (e: NoSuchElementException) {
        throw HttpError(404, "That digest doesn't exist (it may have been deleted).")
    }

    private fun digestResponse(id: String, version: Int? = null): app.forumlistener.data.api.Digest {
        val (meta, doc) = digest(id, version)
        return digestPayload(store, meta, doc)
    }

    private fun audio(request: Request, ep: EpisodeRow): Response {
        val file = store.episodeFile(ep, ep.audioFile)?.takeIf { it.isFile } ?: throw HttpError(404, "That file is missing.")
        val type = ep.mime.ifEmpty { "audio/mpeg" }.toMediaType()
        val total = file.length()
        val common = listOf("Accept-Ranges" to "bytes", "Cache-Control" to "private, max-age=86400")
        val range = request.header("Range")?.let { parseRange(it, total) }
        if (range == null) {
            return respond(request, 200, FileBody(file, 0, total, type), headers(common))
        }
        if (range.first > range.last) {
            return respond(request, 416, ByteArray(0).toResponseBody(null), headers(common + ("Content-Range" to "bytes */$total")))
        }
        val length = range.last - range.first + 1
        return respond(request, 206, FileBody(file, range.first, length, type),
            headers(common + ("Content-Range" to "bytes ${range.first}-${range.last}/$total")))
    }

    private fun settings(): ServerSettings {
        val costs = store.costSummary()
        val voices = speech.voiceChoices()
        return ServerSettings(
            llm = services.preference("llm") ?: "auto",
            llmEngine = "anthropic",
            hasApiKey = keys.present,
            tts = "android",
            ttsEngine = "android",
            engines = listOf(TtsEngine("android", available = voices.isNotEmpty(), auto = true, detail = "This phone's text-to-speech voices")),
            voice = currentVoice(),
            voiceB = secondVoice(),
            voices = voices,
            speed = speed(),
            maxCostUsd = maxCostUsd(),
            voiceModel = VoiceModel(ready = voices.isNotEmpty()),
            voiceModelJob = null,
            feedUrl = "",
            serverUrl = "",
            costs = Costs(costs.calls, costs.inputTokens, costs.outputTokens, Math.round(costs.usd * 1_000_000) / 1_000_000.0),
            version = appVersion,
        )
    }

    fun currentVoice(): String = services.preference("voice")?.takeIf { it in speech.voiceNames() } ?: speech.defaultVoice().orEmpty()
    fun secondVoice(): String = services.preference("voice_b")?.takeIf { it in speech.voiceNames() } ?: speech.secondVoice(currentVoice()).orEmpty()
    fun speed(): Double = services.preference("speed")?.toDoubleOrNull()?.coerceIn(0.5, 2.0) ?: 1.0
    fun maxCostUsd(): Double = services.preference("max_cost_usd")?.toDoubleOrNull() ?: DEFAULT_MAX_COST_USD

    private fun progressPayload(row: PlaybackRow?, episodeId: String) =
        if (row == null) Progress(episodeId)
        else Progress(episodeId, row.positionS, row.durationS, row.finished, row.device, row.updatedAt)

    // --------------------------------------------------------------- job events
    /** Server-sent events for a job: `log` lines, `job` states and `end` (common.job_event_stream). */
    private inner class EventStream(private val jobId: String, after: Long) : ResponseBody() {
        private val events = EventSource(jobId, after).buffer()
        override fun contentType(): MediaType = "text/event-stream".toMediaType()
        override fun contentLength(): Long = -1
        override fun source(): BufferedSource = events
    }

    private inner class EventSource(private val jobId: String, after: Long) : Source {
        private val pending = Buffer().writeUtf8("retry: 2000\n\n")
        private var lastLog = after
        private var lastState: app.forumlistener.data.api.Job? = null
        private var ticks = 0
        private var ended = false
        @Volatile private var closed = false

        override fun read(sink: Buffer, byteCount: Long): Long {
            var polled = false
            while (pending.size == 0L) {
                if (ended || closed) return -1
                if (polled) {
                    try {
                        Thread.sleep(POLL_MS)
                    } catch (e: InterruptedException) {
                        throw InterruptedIOException("The job's events were interrupted.")
                    }
                    ticks += 1
                    if (ticks % 30 == 0) pending.writeUtf8(": keep-alive\n\n")
                }
                poll()
                polled = true
            }
            return pending.read(sink, minOf(byteCount, pending.size))
        }

        private fun poll() {
            val job = store.getJob(jobId)
            if (job == null) {
                pending.writeUtf8("event: end\ndata: {}\n\n")
                ended = true
                return
            }
            for (row in store.jobLogs(jobId, lastLog)) {
                lastLog = row.id
                pending.writeUtf8("id: ${row.id}\nevent: log\ndata: ${encode(app.forumlistener.data.api.LogLine.serializer(), logPayload(row))}\n\n")
            }
            val state = jobPayload(store, job)
            if (state != lastState) {
                lastState = state
                pending.writeUtf8("event: job\ndata: ${encode(app.forumlistener.data.api.Job.serializer(), state)}\n\n")
            }
            if (state.finished) {
                pending.writeUtf8("event: end\ndata: {}\n\n")
                ended = true
            }
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {
            closed = true
        }
    }

    // ---------------------------------------------------------------- plumbing
    private inner class Call(val request: Request, val path: List<String>) {
        private var cached: JsonObject? = null
        private var read = false

        fun jsonOrNull(): JsonObject? {
            if (!read) {
                read = true
                val bytes = request.body?.let { b -> Buffer().also { b.writeTo(it) }.readByteArray() } ?: ByteArray(0)
                cached = if (bytes.isEmpty()) null else try {
                    ApiJson.parseToJsonElement(bytes.decodeToString()) as? JsonObject
                } catch (e: Exception) {
                    throw HttpError(422, "The request body isn't valid JSON.")
                }
            }
            return cached
        }

        fun json(): JsonObject = jsonOrNull() ?: JsonObject(emptyMap())

        inline fun get(block: Call.() -> Response) = if (request.method == "GET" || request.method == "HEAD") block() else methodNotAllowed()
        inline fun post(block: Call.() -> Response) = if (request.method == "POST") block() else methodNotAllowed()
        inline fun put(block: Call.() -> Response) = if (request.method == "PUT") block() else methodNotAllowed()
        inline fun delete(block: Call.() -> Response) = if (request.method == "DELETE") block() else methodNotAllowed()

        inline fun <reified T> ok(value: T, status: Int = 200): Response =
            respond(request, status, encode(serializer<T>(), value).toResponseBody(jsonType))

        fun noContent(): Response = respond(request, 204, ByteArray(0).toResponseBody(null))
    }

    private fun methodNotAllowed(): Nothing = throw HttpError(405, "Method Not Allowed")

    private fun <T> encode(serializer: KSerializer<T>, value: T): String = ApiJson.encodeToString(serializer, value)

    private fun headers(pairs: List<Pair<String, String>>): Headers =
        Headers.headersOf(*pairs.flatMap { listOf(it.first, it.second) }.toTypedArray())

    private fun respond(request: Request, status: Int, body: ResponseBody, headers: Headers = Headers.headersOf()): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message(REASONS[status] ?: "")
            .headers(headers)
            .apply { body.contentType()?.let { header("Content-Type", it.toString()) } }
            .apply { if (body.contentLength() >= 0) header("Content-Length", body.contentLength().toString()) }
            .body(body)
            .sentRequestAtMillis(System.currentTimeMillis())
            .receivedResponseAtMillis(System.currentTimeMillis())
            .build()

    /** A file, or a part of it, as a response body (Range requests). */
    private class FileBody(private val file: File, private val start: Long, private val length: Long, private val type: MediaType) : ResponseBody() {
        override fun contentType() = type
        override fun contentLength() = length
        override fun source(): BufferedSource {
            val input = FileInputStream(file)
            input.channel.position(start)
            return LimitedSource(input.source(), length).buffer()
        }
    }

    private class LimitedSource(private val delegate: Source, private var remaining: Long) : Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (remaining <= 0) return -1
            val n = delegate.read(sink, minOf(byteCount, remaining))
            if (n > 0) remaining -= n
            return n
        }

        override fun timeout(): Timeout = delegate.timeout()
        override fun close() = delegate.close()
    }

    companion object {
        const val DEFAULT_MAX_COST_USD = 5.0
        private const val POLL_MS = 500L
        private val REASONS = mapOf(
            200 to "OK", 201 to "Created", 202 to "Accepted", 204 to "No Content", 206 to "Partial Content",
            400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict",
            413 to "Content Too Large", 416 to "Range Not Satisfiable", 422 to "Unprocessable Entity", 500 to "Internal Server Error",
        )

        /** `bytes=a-b`, `bytes=a-` or `bytes=-n` → the inclusive range (first > last when it can't be satisfied), or null to send it all. */
        internal fun parseRange(header: String, total: Long): LongRange? {
            val spec = header.trim().removePrefix("bytes=").takeIf { header.trim().startsWith("bytes=") && ',' !in it } ?: return null
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val a = spec.substring(0, dash).trim()
            val b = spec.substring(dash + 1).trim()
            return when {
                a.isEmpty() -> {
                    val n = b.toLongOrNull() ?: return null
                    if (n <= 0 || total == 0L) 1L..0L else maxOf(0, total - n)..(total - 1)
                }
                else -> {
                    val start = a.toLongOrNull() ?: return null
                    val end = if (b.isEmpty()) total - 1 else (b.toLongOrNull() ?: return null).coerceAtMost(total - 1)
                    if (start >= total || end < start) 1L..0L else start..end
                }
            }
        }
    }
}

internal fun JsonElement?.isTrue(): Boolean = (this as? JsonPrimitive)?.booleanOrNull == true
