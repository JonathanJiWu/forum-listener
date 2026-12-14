package app.forumlistener.ui.settings

import android.content.ClipData
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.forumlistener.AppContainer
import app.forumlistener.BuildConfig
import app.forumlistener.core.Format
import app.forumlistener.data.AppSettings
import app.forumlistener.data.api.ApiException
import app.forumlistener.data.api.Choice
import app.forumlistener.data.api.Device
import app.forumlistener.data.api.Job
import app.forumlistener.data.api.ServerSettings
import app.forumlistener.data.api.VoiceChoice
import app.forumlistener.local.ClaudeKeyStore
import app.forumlistener.local.LocalMode
import app.forumlistener.ui.common.Badge
import app.forumlistener.ui.common.ChoiceList
import app.forumlistener.ui.common.ConfirmDialog
import app.forumlistener.ui.common.Load
import app.forumlistener.ui.common.LocalContainer
import app.forumlistener.ui.common.LocalSnackbar
import app.forumlistener.ui.common.Notice
import app.forumlistener.ui.common.Panel
import app.forumlistener.ui.common.ScreenPadding
import app.forumlistener.ui.common.SectionTitle
import app.forumlistener.ui.common.SwitchRow
import app.forumlistener.ui.common.Tone
import app.forumlistener.ui.common.containerViewModel
import app.forumlistener.ui.common.friendly
import app.forumlistener.ui.common.load
import app.forumlistener.ui.common.openExternal
import app.forumlistener.ui.common.readingWidth
import app.forumlistener.ui.player.speedLabel
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SettingsViewModel(private val container: AppContainer) : ViewModel() {
    private val _server = MutableStateFlow<Load<ServerSettings>>(Load.Loading)
    /** The server's settings, shared with the web app's Settings page. */
    val server: StateFlow<Load<ServerSettings>> = _server.asStateFlow()
    private val _devices = MutableStateFlow<Load<List<Device>>>(Load.Loading)
    val devices: StateFlow<Load<List<Device>>> = _devices.asStateFlow()
    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()
    private val _storage = MutableStateFlow(0 to 0L)
    /** Episodes on this phone, and the bytes they take. */
    val storage: StateFlow<Pair<Int, Long>> = _storage.asStateFlow()
    private val _previewing = MutableStateFlow<String?>(null)
    /** The voice being previewed (loading or playing). */
    val previewing: StateFlow<String?> = _previewing.asStateFlow()
    private val _unpairOffline = MutableStateFlow(false)
    /** Unpairing failed because the server can't be reached: offer to forget it here anyway. */
    val unpairOffline: StateFlow<Boolean> = _unpairOffline.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages
    private var preview: MediaPlayer? = null
    /** Phone-only mode: the settings are this phone's own, and there are no other devices. */
    val local: Boolean = LocalMode.isLocal(container.session.pairing.value?.serverUrl)
    private val _hasKey = MutableStateFlow(false)
    /** Phone-only mode: whether a Claude API key is saved on this phone. */
    val hasKey: StateFlow<Boolean> = _hasKey.asStateFlow()

    init {
        refresh()
        if (local) viewModelScope.launch { _hasKey.value = withContext(Dispatchers.IO) { container.claudeKey.present } }
    }

    fun refresh() {
        viewModelScope.launch {
            val result = load { container.api.settings() }
            if (result is Load.Ready || _server.value !is Load.Ready) _server.value = result
        }
        if (!local) {
            viewModelScope.launch {
                val result = load { container.api.devices().devices }
                if (result is Load.Ready || _devices.value !is Load.Ready) _devices.value = result
            }
        }
        refreshStorage()
    }

    fun refreshStorage() {
        viewModelScope.launch {
            _storage.value = withContext(Dispatchers.IO) { container.downloads.all().size to container.downloads.usedBytes() }
        }
    }

    /** Saves server settings (the same ones the web app's Settings page changes). */
    fun save(values: Map<String, Any>) {
        if (_saving.value) return
        _saving.value = true
        viewModelScope.launch {
            try {
                val body = JsonObject(values.mapValues { (_, v) -> if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString()) })
                _server.value = Load.Ready(container.api.updateSettings(body))
                _messages.tryEmit(if (local) "Saved" else "Saved on the server")
            } catch (e: ApiException) {
                _messages.tryEmit(e.friendly())
            } finally {
                _saving.value = false
            }
        }
    }

    /** Phone-only mode: saves the Claude API key, sealed with a key that never leaves this phone. */
    fun saveKey(key: String, onSaved: () -> Unit) {
        val clean = key.trim()
        if (!ClaudeKeyStore.looksLikeKey(clean)) {
            _messages.tryEmit("That doesn't look like a Claude API key. They start with sk-ant-.")
            return
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { container.claudeKey.set(clean) }
                _hasKey.value = true
                onSaved()
                refresh()
                _messages.tryEmit("Saved the API key on this phone")
            } catch (e: Exception) {
                _messages.tryEmit("Couldn't save the key: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun removeKey() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { container.claudeKey.clear() }
            _hasKey.value = false
            refresh()
            _messages.tryEmit("Removed the API key from this phone")
        }
    }

    /** Phone-only mode: back to the first screen, to pair with a computer. The library stays on this phone. */
    fun leaveLocalMode() {
        stopPreview()
        container.player.stop()
        viewModelScope.launch { container.session.clear(null) }
    }

    fun update(change: (AppSettings) -> AppSettings) {
        viewModelScope.launch { container.prefs.update(change) }
    }

    fun removeDevice(device: Device) {
        viewModelScope.launch {
            try {
                container.api.removeDevice(device.id)
                _devices.value = load { container.api.devices().devices }
                _messages.tryEmit("Removed ${device.name}")
            } catch (e: ApiException) {
                _messages.tryEmit(e.friendly())
            }
        }
    }

    fun installVoiceModel(quality: String, onJob: (Job) -> Unit) {
        viewModelScope.launch {
            try {
                val job = container.api.installVoiceModel(quality)
                container.jobWatcher.watch(job)
                onJob(job)
            } catch (e: ApiException) {
                _messages.tryEmit(e.friendly())
            }
        }
    }

    /** Plays a few seconds of [voice], made by the server's speech engine. */
    fun preview(voice: String, speed: Double) {
        stopPreview()
        _previewing.value = voice
        viewModelScope.launch {
            try {
                val wav = container.api.voicePreview(voice, speed)
                val file = File(container.appContext.cacheDir, "voice-preview.wav")
                withContext(Dispatchers.IO) { file.writeBytes(wav) }
                if (_previewing.value != voice) return@launch
                // Don't talk over an episode.
                if (container.player.state.value?.isPlaying == true) container.player.toggle()
                preview = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                    )
                    setDataSource(file.path)
                    setOnCompletionListener { stopPreview() }
                    prepare()
                    start()
                }
            } catch (e: ApiException) {
                _previewing.value = null
                _messages.tryEmit(e.friendly())
            } catch (e: IOException) {
                _previewing.value = null
                _messages.tryEmit("Can't play the preview: ${e.message}")
            }
        }
    }

    fun stopPreview() {
        preview?.release()
        preview = null
        _previewing.value = null
    }

    fun deleteDownloads() {
        container.downloads.deleteAll()
        refreshStorage()
        _messages.tryEmit("Removed the downloaded episodes")
    }

    /** Tells the server to forget this phone, then forgets the server here. */
    fun unpair() {
        viewModelScope.launch {
            try {
                container.api.unpair()
                forget()
            } catch (e: ApiException) {
                when {
                    e.unreachable -> _unpairOffline.value = true
                    // 401: the server had already removed this phone, and the app signs out by itself.
                    e.status != 401 -> _messages.tryEmit(e.friendly())
                }
            }
        }
    }

    /** Forgets the server on this phone only (it keeps listing the phone until removed there). */
    fun forget() {
        _unpairOffline.value = false
        stopPreview()
        container.player.stop()
        container.downloads.deleteAll()
        viewModelScope.launch { container.session.clear(null) }
    }

    fun dismissUnpairOffline() {
        _unpairOffline.value = false
    }

    fun webUrl(path: String): String? = container.api.webUrl(path)

    override fun onCleared() {
        preview?.release()
        preview = null
    }
}

/** This phone's settings, and the server's (the same ones as the web app's Settings page). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onJob: (Job) -> Unit, vm: SettingsViewModel = containerViewModel { SettingsViewModel(it) }) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val pairing by container.session.pairing.collectAsStateWithLifecycle()
    val prefs by container.prefs.settings.collectAsStateWithLifecycle()
    val server by vm.server.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    val saving by vm.saving.collectAsStateWithLifecycle()
    val storage by vm.storage.collectAsStateWithLifecycle()
    val previewing by vm.previewing.collectAsStateWithLifecycle()
    val unpairOffline by vm.unpairOffline.collectAsStateWithLifecycle()
    val hasKey by vm.hasKey.collectAsStateWithLifecycle()
    val local = vm.local
    val snackbar = LocalSnackbar.current
    var confirmUnpair by remember { mutableStateOf(false) }
    var confirmLeaveLocal by remember { mutableStateOf(false) }
    var confirmDeleteDownloads by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Device?>(null) }

    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }
    LifecycleResumeEffect(Unit) {
        vm.refreshStorage()
        onPauseOrDispose { vm.stopPreview() }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).readingWidth(), contentPadding = ScreenPadding) {
            // ---------------------------------------------------------- this phone
            item {
                SectionTitle("This phone")
                val p = pairing
                if (local) {
                    Facts(
                        "Mode" to "On this phone only: digests are written by Claude with your API key and read by this phone's voices",
                        "App version" to BuildConfig.VERSION_NAME,
                    )
                } else if (p != null) {
                    Facts(
                        "Server" to p.serverUrl.trimEnd('/'),
                        "Name on the server" to p.deviceName,
                        "Server version" to (server.valueOrNull?.version ?: p.serverVersion).ifBlank { "unknown" },
                        "App version" to BuildConfig.VERSION_NAME,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    vm.webUrl("/")?.let { url -> OutlinedButton(onClick = { openExternal(context, url) }) { Text("Open the web app") } }
                    OutlinedButton(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                        )
                    }) { Text("Notifications") }
                    if (local) {
                        TextButton(onClick = { confirmLeaveLocal = true }) { Text("Use with a computer instead") }
                    } else {
                        TextButton(onClick = { confirmUnpair = true }) { Text("Unpair", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }

            // ------------------------------------------------------------- devices
            if (!local) item {
                SectionTitle("Paired devices")
                when (val d = devices) {
                    Load.Loading -> CircularProgressIndicator(Modifier.padding(8.dp))
                    is Load.Failed -> Text(d.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    is Load.Ready -> Column {
                        d.value.forEach { device -> DeviceRow(device, onRemove = { removing = device }) }
                        Text(
                            "To pair another phone, open Settings in the web app and choose “Pair a phone”.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ------------------------------------------------------------- capture
            item {
                SectionTitle("Capturing threads")
                Text("How the built-in browser reads a thread. The same choices as the browser extension.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Label("Mode")
                ChoiceList(
                    listOf(
                        Choice("full", "Full", "Loads the thread and its hidden replies from Reddit, one paced request at a time."),
                        Choice("visible", "Visible", "Reads only the comments shown on the page. No extra requests; the app marks it as partial."),
                    ),
                    selected = prefs.captureMode,
                    onSelect = { mode -> vm.update { it.copy(captureMode = mode) } },
                )
                Label("Most comments per capture")
                Chips(
                    AppSettings.MAX_COMMENT_CHOICES.map { n -> n to if (n == 0) "Unlimited" else Format.count(n) },
                    selected = prefs.maxComments,
                    onSelect = { n -> vm.update { it.copy(maxComments = n) } },
                )
                Hint("Highest-scoring branches are loaded first. A capture also stops after 150 requests to Reddit.")
                Label("Pause between Reddit requests")
                Chips(
                    (AppSettings.DELAY_CHOICES + prefs.delayMs).distinct().sorted().map { ms -> ms to seconds(ms) },
                    selected = prefs.delayMs,
                    onSelect = { ms -> vm.update { it.copy(delayMs = ms) } },
                )
                Hint("The default, 1 s, is about one request per second. Longer pauses are gentler on Reddit.")
            }

            // ------------------------------------------------------------ playback
            item {
                SectionTitle("Listening")
                Label("Skip back")
                Chips(listOf(10, 15, 30).map { it to "$it s" }, selected = prefs.skipBackS, onSelect = { s -> vm.update { it.copy(skipBackS = s) } })
                Label("Skip forward")
                Chips(listOf(15, 30, 45, 60).map { it to "$it s" }, selected = prefs.skipForwardS, onSelect = { s -> vm.update { it.copy(skipForwardS = s) } })
                Label("Playback speed")
                Chips(AppSettings.SPEEDS.map { it to speedLabel(it) }, selected = prefs.playbackSpeed, onSelect = { s -> container.player.setSpeed(s) })
                Hint("You can also change it in the player. This is how fast the phone plays; the voices' own speed is set on the server below.")
            }

            // ----------------------------------------------------------- downloads
            if (!local) item {
                SectionTitle("Downloads")
                SwitchRow(
                    label = "Download on Wi-Fi only",
                    checked = prefs.downloadOnWifiOnly,
                    onChange = { on -> vm.update { it.copy(downloadOnWifiOnly = on) } },
                    hint = "Downloads wait for Wi-Fi instead of using mobile data.",
                )
                val (count, bytes) = storage
                Text(
                    if (count == 0) "No episodes are downloaded." else "${Format.plural(count, "episode")} on this phone, ${Format.bytes(bytes)}.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (count > 0) {
                    TextButton(onClick = { confirmDeleteDownloads = true }) {
                        Text("Remove all downloads", color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            // -------------------------------------------------------------- server
            item {
                HorizontalDivider(Modifier.padding(top = 24.dp))
                if (local) {
                    SectionTitle("Digests and voices")
                    ClaudeKey(hasKey, onSave = vm::saveKey, onRemove = vm::removeKey)
                } else {
                    SectionTitle("On the server")
                    Hint("These settings are shared with the web app and every paired phone.")
                }
            }
            when (val s = server) {
                Load.Loading -> item { CircularProgressIndicator(Modifier.padding(16.dp)) }
                is Load.Failed -> item {
                    Notice(Tone.Warning) {
                        Text(s.message)
                        TextButton(onClick = vm::refresh) { Text("Try again") }
                    }
                }
                is Load.Ready -> {
                    item { AnalysisSettings(s.value, saving, local, onSave = vm::save) }
                    item {
                        VoiceSettings(
                            s.value,
                            local = local,
                            saving = saving,
                            previewing = previewing,
                            onSave = vm::save,
                            onPreview = { voice -> vm.preview(voice, s.value.speed) },
                            onStopPreview = vm::stopPreview,
                        )
                    }
                    if (!local) {
                        item { VoiceModel(s.value, onInstall = { q -> vm.installVoiceModel(q, onJob) }, onFollow = onJob) }
                        item { Feed(s.value) }
                    }
                    item {
                        SectionTitle("Usage")
                        Facts(
                            "API cost so far" to "${Format.usd(s.value.costs.usd)} (${Format.plural(s.value.costs.calls, "call")})",
                            "Tokens" to "${Format.count(s.value.costs.inputTokens.toInt())} in, ${Format.count(s.value.costs.outputTokens.toInt())} out",
                        )
                    }
                }
            }
        }
    }

    if (confirmUnpair) {
        ConfirmDialog(
            title = "Unpair this phone?",
            text = "It stops syncing with ${pairing?.serverUrl?.trimEnd('/') ?: "the server"}, and the episodes downloaded on it are removed. " +
                "Your library stays on the server.",
            confirm = "Unpair",
            onConfirm = vm::unpair,
            onDismiss = { confirmUnpair = false },
            destructive = true,
        )
    }
    if (confirmLeaveLocal) {
        ConfirmDialog(
            title = "Use with a computer?",
            text = "You'll go back to the first screen to pair with Forum Listener on your computer. Your digests and episodes stay " +
                "on this phone: choose “Use on this phone only” there to come back to them.",
            confirm = "Continue",
            onConfirm = vm::leaveLocalMode,
            onDismiss = { confirmLeaveLocal = false },
        )
    }
    if (unpairOffline) {
        ConfirmDialog(
            title = "Can't reach the server",
            text = "Forget it on this phone anyway? The server keeps listing this phone until you remove it in the web app's Settings.",
            confirm = "Forget it here",
            onConfirm = vm::forget,
            onDismiss = vm::dismissUnpairOffline,
            destructive = true,
        )
    }
    if (confirmDeleteDownloads) {
        ConfirmDialog(
            title = "Remove all downloads?",
            text = "The episodes stay on the server; you can download them again.",
            confirm = "Remove",
            onConfirm = vm::deleteDownloads,
            onDismiss = { confirmDeleteDownloads = false },
            destructive = true,
        )
    }
    removing?.let { device ->
        ConfirmDialog(
            title = "Remove ${device.name}?",
            text = "It has to be paired again to connect.",
            confirm = "Remove",
            onConfirm = { vm.removeDevice(device) },
            onDismiss = { removing = null },
            destructive = true,
        )
    }
}

@Composable
private fun DeviceRow(device: Device, onRemove: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(device.name, style = MaterialTheme.typography.bodyLarge)
                if (device.current) {
                    Spacer(Modifier.width(8.dp))
                    Badge("this phone")
                }
            }
            Text(
                listOfNotNull(
                    device.platform.replaceFirstChar { it.titlecase(Locale.US) },
                    device.createdAt?.let { "paired ${Format.ago(it)}" },
                    device.lastSeenAt?.let { "last used ${Format.ago(it)}" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!device.current) TextButton(onClick = onRemove) { Text("Remove", color = MaterialTheme.colorScheme.error) }
    }
}

/** Phone-only mode: the Claude API key that pays for this phone's digests. */
@Composable
private fun ClaudeKey(hasKey: Boolean, onSave: (String, () -> Unit) -> Unit, onRemove: () -> Unit) {
    val context = LocalContext.current
    var key by rememberSaveable { mutableStateOf("") }
    Label("Claude API key")
    Text(
        if (hasKey) "Saved on this phone. Digests are billed to it by Anthropic."
        else "Needed to make digests: Claude reads the thread and writes the digest. Roughly \$0.50 to \$2 a digest, billed by Anthropic; you see the estimate first.",
        style = MaterialTheme.typography.bodyMedium,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = key,
            onValueChange = { key = it.trim().take(400) },
            singleLine = true,
            placeholder = { Text(if (hasKey) "Replace the key" else "sk-ant-…") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onDone = { if (key.isNotEmpty()) onSave(key) { key = "" } }),
            modifier = Modifier.weight(1f).semantics { contentDescription = "Claude API key" },
        )
        Spacer(Modifier.width(12.dp))
        Button(onClick = { onSave(key) { key = "" } }, enabled = key.isNotEmpty()) { Text("Save") }
    }
    Row {
        TextButton(onClick = { openExternal(context, "https://console.anthropic.com/settings/keys") }) { Text("Get a key") }
        if (hasKey) TextButton(onClick = onRemove) { Text("Remove the key", color = MaterialTheme.colorScheme.error) }
    }
    Hint("The key is sealed with a key kept in this phone's secure hardware, and is sent only to Anthropic's API.")
}

@Composable
private fun AnalysisSettings(s: ServerSettings, saving: Boolean, local: Boolean, onSave: (Map<String, Any>) -> Unit) {
    SectionTitle("Analysis")
    if (!local) AnalysisEngine(s, saving, onSave)
    Label("Cost limit per digest (US$)")
    var text by rememberSaveable(s.maxCostUsd) { mutableStateOf(trimNumber(s.maxCostUsd)) }
    val value = text.toDoubleOrNull()
    val valid = value != null && value in 0.0..1000.0
    val save: () -> Unit = { value?.takeIf { valid && it != s.maxCostUsd }?.let { onSave(mapOf("max_cost_usd" to it)) } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.filter { c -> c.isDigit() || c == '.' }.take(7) },
            singleLine = true,
            isError = !valid,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
            modifier = Modifier.width(140.dp).semantics { contentDescription = "Cost limit per digest in US dollars" },
        )
        Spacer(Modifier.width(12.dp))
        Button(onClick = save, enabled = valid && value != s.maxCostUsd && !saving) { Text("Save") }
    }
    Hint(if (valid) "A digest stops if it would cost more. 0 means no limit." else "Enter an amount from 0 to 1,000.")
}

@Composable
private fun AnalysisEngine(s: ServerSettings, saving: Boolean, onSave: (Map<String, Any>) -> Unit) {
    Label("Who writes the digest")
    ChoiceList(
        listOf(
            Choice("auto", "Automatic", "Claude when an API key is set, otherwise offline."),
            Choice("anthropic", "Claude", "Needs ANTHROPIC_API_KEY on the server."),
            Choice("heuristic", "Offline rules", "Free; quotes commenters instead of summarizing."),
        ),
        selected = when (s.llm) {
            "claude" -> "anthropic"
            "offline", "none" -> "heuristic"
            "" -> "auto"
            else -> s.llm
        },
        onSelect = { onSave(mapOf("llm" to it)) },
        enabled = !saving,
    )
    Hint("Now using: ${if (s.llmEngine == "anthropic") "Claude" else "offline rules"}. API key: ${if (s.hasApiKey) "set" else "not set"}.")
}

@Composable
private fun VoiceSettings(
    s: ServerSettings,
    local: Boolean,
    saving: Boolean,
    previewing: String?,
    onSave: (Map<String, Any>) -> Unit,
    onPreview: (String) -> Unit,
    onStopPreview: () -> Unit,
) {
    val context = LocalContext.current
    SectionTitle("Voices")
    if (!local) {
        Label("Speech engine")
        val engineLabels = mapOf("kokoro" to "Kokoro (natural, local)", "espeak" to "eSpeak NG (robotic, tiny)", "tone" to "Test tones (no speech)")
        ChoiceList(
            listOf(Choice("auto", "Best available", "Now: ${engineLabels[s.ttsEngine] ?: s.ttsEngine}")) +
                s.engines.map { e -> Choice(e.name, engineLabels[e.name] ?: e.name, listOfNotNull(e.detail.ifBlank { null }, if (e.auto) "in use" else null).joinToString(" · ")) },
            selected = s.tts,
            onSelect = { onSave(mapOf("tts" to it)) },
            enabled = !saving,
            disabled = s.engines.filterNot { it.available }.mapTo(HashSet()) { it.name },
        )
    } else {
        Hint("Episodes are read by this phone's text-to-speech voices. More voices (and better ones) can be downloaded in Android's settings.")
        TextButton(onClick = {
            runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }) { Text("Text-to-speech settings") }
    }
    if (s.voices.isEmpty()) {
        Hint(if (local) "No English voice is installed. Add one in Android's text-to-speech settings." else "Voices appear here once a speech engine is installed.")
    } else {
        VoicePicker("Narrator / first host", s.voice, s.voices, previewing, enabled = !saving, onPick = { onSave(mapOf("voice" to it)) }, onPreview, onStopPreview)
        VoicePicker("Second host", s.voiceB, s.voices, previewing, enabled = !saving, onPick = { onSave(mapOf("voice_b" to it)) }, onPreview, onStopPreview)
    }
    Label("Speaking speed: ${speedLabel(s.speed.toFloat())}")
    var speed by remember(s.speed) { mutableFloatStateOf(s.speed.toFloat()) }
    Slider(
        value = speed,
        onValueChange = { speed = (Math.round(it * 20) / 20f) },
        onValueChangeFinished = {
            val rounded = Math.round(speed * 20) / 20.0
            if (rounded != s.speed) onSave(mapOf("speed" to rounded))
        },
        valueRange = 0.5f..2f,
        steps = 29,
        enabled = !saving,
        modifier = Modifier.semantics { contentDescription = "Speaking speed" },
    )
    Hint("1× is normal. This is the voices' speed in new episodes; the player has its own speed control.")
}

@Composable
private fun VoicePicker(
    label: String,
    selected: String,
    voices: List<VoiceChoice>,
    previewing: String?,
    enabled: Boolean,
    onPick: (String) -> Unit,
    onPreview: (String) -> Unit,
    onStopPreview: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Label(label)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(voices.firstOrNull { it.name == selected }?.label?.ifBlank { null } ?: selected.ifBlank { "Default" }, modifier = Modifier.weight(1f))
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                voices.forEach { v ->
                    DropdownMenuItem(
                        text = { Text(v.label.ifBlank { v.name }) },
                        onClick = { open = false; if (v.name != selected) onPick(v.name) },
                        trailingIcon = if (v.name == selected) ({ Badge("chosen") }) else null,
                    )
                }
            }
        }
        val playing = previewing == selected && selected.isNotEmpty()
        IconButton(onClick = { if (playing) onStopPreview() else onPreview(selected) }, enabled = selected.isNotEmpty()) {
            Icon(
                if (playing) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                contentDescription = if (playing) "Stop the preview" else "Preview this voice",
            )
        }
    }
}

@Composable
private fun VoiceModel(s: ServerSettings, onInstall: (String) -> Unit, onFollow: (Job) -> Unit) {
    SectionTitle("Kokoro voice model")
    val model = s.voiceModel
    Text(
        if (model.ready) "Installed${model.quality?.let { " ($it)" } ?: ""}."
        else "Kokoro isn't installed yet. It runs on the server's computer and is free; the download is a one-time 120–355 MB.",
        style = MaterialTheme.typography.bodyMedium,
    )
    val job = s.voiceModelJob
    if (job != null && !job.finished) {
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = { onFollow(job) }) { Text("Downloading now: follow progress") }
        return
    }
    val labels = mapOf("small" to "Small (fastest, 92 MB)", "standard" to "Standard (recommended, 177 MB)", "high" to "High (largest, 326 MB)")
    var quality by rememberSaveable { mutableStateOf("standard") }
    ChoiceList(
        model.qualities.map { q -> Choice(q, labels[q] ?: q) },
        selected = quality,
        onSelect = { quality = it },
    )
    Button(onClick = { onInstall(quality) }) { Text(if (model.ready) "Download another model" else "Download Kokoro") }
}

@Composable
private fun Feed(s: ServerSettings) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    SectionTitle("Podcast feed")
    Text(
        "Add this private address to a podcast app (“Add by URL”) to get every new episode there. Anyone with the address " +
            "can listen, so keep it to yourself. The podcast app has to be able to reach the server too.",
        style = MaterialTheme.typography.bodyMedium,
    )
    OutlinedButton(
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Podcast feed", s.feedUrl)))
                snackbar.showSnackbar("Copied the feed address")
            }
        },
        enabled = s.feedUrl.isNotBlank(),
    ) { Text("Copy the feed address") }
}

@Composable
private fun Facts(vararg rows: Pair<String, String>) {
    Panel(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { (k, v) ->
                Column {
                    Text(k, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(v, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(choices: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { (value, label) ->
            FilterChip(selected = value == selected, onClick = { onSelect(value) }, label = { Text(label) })
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
}

private fun seconds(ms: Int): String = if (ms % 1000 == 0) "${ms / 1000} s" else "%.1f s".format(Locale.US, ms / 1000.0)

private fun trimNumber(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
