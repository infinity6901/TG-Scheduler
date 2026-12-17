package com.infinity.dailygroupmessenger.bot.pythonengine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Base64
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.runtime.BotRunner
import com.infinity.dailygroupmessenger.runtimeapi.IBotHostBridge
import com.infinity.dailygroupmessenger.runtimeapi.IBotRuntimeEvents
import com.infinity.dailygroupmessenger.runtimeapi.IBotRuntimeService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** Runs untrusted bot source in the separately installed, permission-minimal runtime APK. */
class PythonBotRunner(override val botId: String) : BotRunner {
    override var onTerminated: (() -> Unit)? = null

    private val _status = MutableStateFlow(BotRunState(botId = botId))
    override val status: StateFlow<BotRunState> = _status.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopping = AtomicBoolean(false)
    private val terminated = AtomicBoolean(false)
    private val active = AtomicBoolean(false)
    private val finished = CompletableDeferred<String?>()
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var service: IBotRuntimeService? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var hostBridge: IBotHostBridge? = null
    @Volatile private var hostBridgeStub: HostBridge? = null
    @Volatile private var bound = false
    @Volatile private var logSink: (String, String) -> Unit = { _, _ -> }

    override suspend fun start(
        context: Context?,
        config: BotConfig,
        workDir: File,
        onLog: (String, String) -> Unit
    ) {
        if (active.get()) return
        val ctx = context?.applicationContext
            ?: throw IllegalArgumentException("Context required to start the Python runtime")
        require(botId.matches(BOT_ID_PATTERN)) { "Bot id contains unsupported path characters" }
        val script = File(workDir, "script.py")
        require(script.isFile) { "No .py script imported for this bot" }
        val source = script.readText(Charsets.UTF_8)
        require(source.toByteArray(Charsets.UTF_8).size <= MAX_SCRIPT_BYTES) {
            "Python script is larger than the 512 KiB runtime limit"
        }

        val env = buildEnv(config)
        val envJson = buildJsonObject { env.forEach { (key, value) -> put(key, value) } }.toString()
        require(envJson.toByteArray(Charsets.UTF_8).size <= MAX_ENV_BYTES) {
            "Bot environment exceeds the 128 KiB runtime limit"
        }

        appContext = ctx
        logSink = onLog
        stopping.set(false)
        terminated.set(false)
        active.set(true)
        updateStatus(BotStatus.STARTING)
        log("INFO", "Starting Python bot '${config.name}' in the isolated runtime companion.")
        // Lease a free process slot. A slot runs exactly one bot at a time, and each bot prefers
        // the slot its id hashes to so a restart usually lands on the same interpreter.
        val slotIndex = RuntimeCompanion.slots.lease(botId)
        if (slotIndex == null) {
            active.set(false)
            val message = "All ${RuntimeCompanion.SLOT_SERVICE_CLASSES.size} Python runtime slots are in use; " +
                "stop another Python bot first."
            updateStatus(BotStatus.ERROR, message)
            throw IllegalStateException(message)
        }
        val slotComponent = RuntimeCompanion.SLOT_SERVICE_CLASSES[slotIndex]
        val remote: IBotRuntimeService
        try {
            remote = bindToSlot(ctx, slotComponent)
            service = remote
            val scopedBridge = createHostBridge(config)
            hostBridgeStub = scopedBridge
            hostBridge = scopedBridge
        } catch (e: Throwable) {
            active.set(false)
            unbindRuntime()
            updateStatus(BotStatus.ERROR, e.message ?: e.javaClass.simpleName)
            throw e
        }
        val eventSink = object : IBotRuntimeEvents.Stub() {
            override fun onLog(level: String, text: String) = log(level, text)
            override fun onStarted() {
                updateStatus(BotStatus.RUNNING)
                // The companion has imported legacy data before it emits onStarted. The helper
                // copy is now authoritative, so remove the old host-app copy.
                scope.launch {
                    File(ctx.filesDir, "bots/$botId/data").deleteRecursively()
                }
            }
            override fun onFinished(errorMessage: String?) {
                finished.complete(errorMessage)
                active.set(false)
                hostBridgeStub?.revoke()
                if (errorMessage != null && !stopping.get()) {
                    log("ERROR", "Python runtime failed: $errorMessage")
                    updateStatus(BotStatus.ERROR, errorMessage)
                    finishUnexpectedly()
                } else if (!stopping.get()) {
                    log("WARN", "Python script returned; bot stopped.")
                    updateStatus(BotStatus.ERROR, "Script exited")
                    finishUnexpectedly()
                }
                unbindRuntime()
            }
        }

        try {
            val pipe = ParcelFileDescriptor.createPipe()
            val readSide = pipe[0]
            val writeSide = pipe[1]
            val transferError = AtomicReference<Throwable?>(null)
            val transfer = scope.launch {
                try {
                    writeWorkspaceArchive(workDir, writeSide)
                } catch (t: Throwable) {
                    transferError.set(t)
                    runCatching { writeSide.close() }
                }
            }
            try {
                remote.startBot(botId, config.name, source, envJson, readSide, hostBridge!!, eventSink)
            } catch (e: Throwable) {
                runCatching { readSide.close() }
                runCatching { writeSide.close() }
                transfer.cancel()
                throw e
            } finally {
                runCatching { readSide.close() }
            }
            transfer.join()
            transferError.get()?.let { throw IllegalStateException("Could not transfer the bot workspace", it) }
        } catch (e: Throwable) {
            active.set(false)
            hostBridgeStub?.revoke()
            hostBridgeStub = null
            hostBridge = null
            unbindRuntime()
            updateStatus(BotStatus.ERROR, e.message ?: e.javaClass.simpleName)
            throw e
        }
    }

    override suspend fun stop(timeoutMs: Long) {
        stopping.set(true)
        updateStatus(BotStatus.STOPPING)
        if (!active.get()) {
            unbindRuntime()
            updateStatus(BotStatus.STOPPED)
            return
        }
        stopActiveBot(timeoutMs)
    }

    private suspend fun stopActiveBot(timeoutMs: Long) {
        connections.forEach { runCatching { it.disconnect() } }
        connections.clear()
        runCatching { service?.stopBot(botId) }
        val error = runCatching {
            withTimeout(timeoutMs.coerceAtLeast(1_000L)) { finished.await() }
        }.exceptionOrNull()
        active.set(false)
        hostBridgeStub?.revoke()
        hostBridgeStub = null
        hostBridge = null
        unbindRuntime()
        if (error != null) {
            val message = "Runtime did not confirm stop before timeout: ${error.message.orEmpty()}".trim()
            log("WARN", message)
            updateStatus(BotStatus.STOPPED, message)
        } else {
            updateStatus(BotStatus.STOPPED)
            log("INFO", "Stopped.")
        }
    }

    override fun onNetworkAvailable() = Unit

    private suspend fun bindToSlot(context: Context, slotComponent: String): IBotRuntimeService =
        suspendCancellableCoroutine { continuation ->
            check(context.packageManager.checkSignatures(context.packageName, RUNTIME_PACKAGE) == PackageManager.SIGNATURE_MATCH) {
                "Install the matching TG Scheduler Python Runtime companion APK"
            }
            val connection = newServiceConnection(continuation)
            runtimeConnection = connection
            val intent = Intent().setComponent(ComponentName(RUNTIME_PACKAGE, slotComponent))
            try {
                bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                check(bound) { "Python runtime companion is not installed" }
            } catch (e: Throwable) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(e))
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { unbindRuntime() }
            awaitRuntimeConnection(continuation)
        }

    private fun newServiceConnection(continuation: kotlinx.coroutines.CancellableContinuation<IBotRuntimeService>) =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val remote = IBotRuntimeService.Stub.asInterface(binder)
                service = remote
                if (continuation.isActive) continuation.resume(remote)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service = null
                hostBridgeStub?.revoke()
                if (active.get() && !stopping.get()) onRuntimeDisconnected()
            }
        }

    private fun onRuntimeDisconnected() {
        val message = "Isolated Python runtime process disconnected"
        log("ERROR", message)
        RuntimeCompanion.slots.release(botId)
        updateStatus(BotStatus.ERROR, message)
        finishUnexpectedly()
        finished.complete(message)
    }

    private fun awaitRuntimeConnection(continuation: kotlinx.coroutines.CancellableContinuation<IBotRuntimeService>) {
        scope.launch {
            try {
                withTimeout(BIND_TIMEOUT_MS) {
                    while (continuation.isActive && service == null) kotlinx.coroutines.delay(25)
                }
            } catch (e: Throwable) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(
                    IllegalStateException("Could not connect to the Python runtime companion", e)
                ))
                unbindRuntime()
            }
        }
    }

    @Volatile private var runtimeConnection: ServiceConnection? = null

    private fun unbindRuntime() {
        RuntimeCompanion.slots.release(botId)
        val context = appContext ?: return
        val connection = runtimeConnection ?: return
        runtimeConnection = null
        if (bound) runCatching { context.unbindService(connection) }
        bound = false
        service = null
    }

    private fun createHostBridge(config: BotConfig): HostBridge =
        HostBridge(config.id, config.botToken.trim().takeIf { it.isNotBlank() })

    private inner class HostBridge(private val bridgeBotId: String, private val bridgeBotToken: String?) : IBotHostBridge.Stub() {
        private val revoked = AtomicBoolean(false)

        override fun httpRequest(
            method: String,
            url: String,
            headersJson: String,
            bodyBase64: String,
            timeoutMs: Int
        ): String {
            requireActive()
            require(url.length <= MAX_URL_CHARS) { "URL is too long" }
            require(headersJson.length <= MAX_HEADERS_CHARS) { "HTTP headers are too large" }
            val verb = method.uppercase()
            require(verb in ALLOWED_METHODS) { "Unsupported HTTP method" }
            require(bodyBase64.length <= MAX_BASE64_DATA_CHARS) { "HTTP request body exceeds 192 KiB" }
            val headers = json.parseToJsonElement(headersJson).jsonObject
            val parsedUrl = URI(url).toURL()
            require(parsedUrl.protocol.equals("https", ignoreCase = true)) {
                "Only HTTPS URLs are supported"
            }
            require(parsedUrl.host in ALLOWED_HTTP_HOSTS) {
                "Host ${parsedUrl.host} is not in the HTTP destination allowlist"
            }
            val headerMap = headers.entries.associate { (key, value) -> key to value.jsonPrimitive.content }.toMap()
            val bodyBytes = if (verb in BODY_METHODS && bodyBase64.isNotEmpty()) {
                val body = Base64.decode(bodyBase64, Base64.DEFAULT)
                require(body.size <= MAX_DATA_BYTES) { "HTTP request body exceeds 192 KiB" }
                body
            } else ByteArray(0)
            return executeHttp(parsedUrl, verb, headerMap, bodyBytes, timeoutMs.coerceIn(1_000, MAX_HTTP_TIMEOUT_MS))
        }

        override fun telegramCall(method: String, paramsJson: String): String {
            requireActive()
            require(method.matches(TELEGRAM_METHOD)) { "Invalid Telegram method" }
            val token = bridgeBotToken
                ?: throw IllegalStateException("No bot token configured for this bot (add one in the bot editor)")
            // Validate before building the URL: a malformed token would otherwise be echoed back in the
            // URI exception message, across Binder, into the bot's log.
            require(TOKEN_FORMAT.matches(token)) { "Bot token has an invalid format" }
            require(paramsJson.length <= MAX_HEADERS_CHARS) { "Telegram params are too large" }
            val url = URI("https://api.telegram.org/bot$token/$method").toURL()
            val bodyBytes = paramsJson.toByteArray(Charsets.UTF_8)
            return executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), bodyBytes, MAX_HTTP_TIMEOUT_MS)
        }

        private fun executeHttp(
            url: URL,
            verb: String,
            headers: Map<String, String>,
            bodyBytes: ByteArray,
            timeoutMs: Int
        ): String {
            val connection = url.openConnection() as? HttpURLConnection
                ?: throw IllegalArgumentException("Only HTTPS URLs are supported")
            connections += connection
            return try {
                connection.requestMethod = verb
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
                if (bodyBytes.isNotEmpty()) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(bodyBytes) }
                }
                val status = connection.responseCode
                val response = runCatching { connection.inputStream }.getOrElse { connection.errorStream }
                val bytes = response?.use(::readCapped) ?: ByteArray(0)
                val responseHeaders = buildMap<String, String> {
                    connection.headerFields.forEach { (key, values) ->
                        if (key != null) put(key, values.orEmpty().joinToString(","))
                    }
                }
                val responseHeadersJson = json.encodeToString(responseHeaders)
                require(responseHeadersJson.length <= MAX_HEADERS_CHARS) { "HTTP response headers are too large" }
                buildJsonObject {
                    put("status", status)
                    put("headers", json.parseToJsonElement(responseHeadersJson))
                    put("body", Base64.encodeToString(bytes, Base64.NO_WRAP))
                }.toString()
            } finally {
                connections.remove(connection)
                connection.disconnect()
            }
        }

        private fun requireActive() {
            check(!revoked.get() && active.get()) { "Bot runtime capability has been revoked" }
        }

        fun revoke() { revoked.set(true) }
    }

    private fun buildEnv(config: BotConfig): Map<String, String> = LinkedHashMap<String, String>().apply {
        putAll(config.envVars)
        this["BOT_ID"] = config.id
        this["BOT_NAME"] = config.name
        this["BOT_WORK_DIR"] = "bot://work/"
        this["BOT_DATA_DIR"] = "bot://data/"
        this["BOT_EXTRA_DIR"] = "bot://extra/"
        // NOTE: BOT_TOKEN is deliberately NOT injected into the runtime environment. Bots call
        // bot_runtime.telegram() instead; the host resolves the token inside this process via
        // HostBridge.telegramCall so the token never travels into the companion APK.
    }

    private fun readCapped(stream: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            require(out.size() + count <= MAX_DATA_BYTES) { "HTTP response exceeds the 192 KiB limit" }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun writeWorkspaceArchive(workDir: File, descriptor: ParcelFileDescriptor) {
        var total = 0L
        var entries = 0
        ZipOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(descriptor)).use { zip ->
            listOf("data" to File(workDir, "data"), "extra" to File(workDir, "extra")).forEach { (prefix, root) ->
                root.mkdirs()
                val rootPath = root.canonicalFile.toPath()
                fun add(file: File) {
                    entries += 1
                    require(entries <= MAX_ARCHIVE_ENTRIES) { "Bot workspace contains too many files" }
                    require(!java.nio.file.Files.isSymbolicLink(file.toPath())) {
                        "Bot workspace cannot contain symbolic links"
                    }
                    val canonical = file.canonicalFile.toPath()
                    require(canonical.startsWith(rootPath)) { "Bot workspace entry escapes its root" }
                    val relative = rootPath.relativize(canonical).toString().replace('\\', '/')
                    val entryName = if (relative.isEmpty()) "$prefix/" else "$prefix/$relative" +
                        if (file.isDirectory) "/" else ""
                    zip.putNextEntry(ZipEntry(entryName))
                    if (file.isFile) {
                        total += file.length()
                        require(total <= MAX_ARCHIVE_BYTES) { "Bot data and extras exceed 32 MiB" }
                        file.inputStream().use { it.copyTo(zip) }
                    } else if (file.isDirectory) {
                        file.listFiles()?.sortedBy { it.name }?.forEach(::add)
                            ?: error("Cannot read bot workspace directory")
                    }
                    zip.closeEntry()
                }
                add(root)
            }
        }
    }

    private fun finishUnexpectedly() {
        if (terminated.compareAndSet(false, true) && !stopping.get()) onTerminated?.invoke()
    }

    private fun updateStatus(status: String, error: String? = null) {
        val current = _status.value
        _status.value = current.copy(
            status = status,
            startedAtEpochMs = if (status == BotStatus.RUNNING && current.startedAtEpochMs == null) {
                System.currentTimeMillis()
            } else current.startedAtEpochMs,
            lastError = when {
                error != null -> error
                status == BotStatus.RUNNING -> null
                else -> current.lastError
            }
        )
    }

    private fun log(level: String, text: String) {
        _status.value = _status.value.copy(lastLogLine = text)
        runCatching { logSink(level, text) }
    }

    private companion object {
        const val RUNTIME_PACKAGE = RuntimeCompanion.PACKAGE_NAME
        const val RUNTIME_SERVICE = RuntimeCompanion.SERVICE_NAME
        const val BIND_TIMEOUT_MS = 15_000L
        const val MAX_SCRIPT_BYTES = 512 * 1024
        /** Bodies cross Binder as base64 text (~1 MiB transaction buffer): keep them well below it. */
        const val MAX_DATA_BYTES = 192 * 1024
        const val MAX_ENV_BYTES = 128 * 1024
        const val MAX_BASE64_DATA_CHARS = 270_000
        const val MAX_HEADERS_CHARS = 32 * 1024
        const val MAX_ARCHIVE_BYTES = 32L * 1024 * 1024
        const val MAX_ARCHIVE_ENTRIES = 4096
        const val MAX_URL_CHARS = 8_192
        const val MAX_HTTP_TIMEOUT_MS = 60_000
        val BOT_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")
        val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "DELETE", "HEAD")
        val BODY_METHODS = setOf("POST", "PUT", "DELETE")
        /** HTTPS hosts the runtime may contact directly via ``bot_runtime.http_request``. */
        val ALLOWED_HTTP_HOSTS = setOf("api.telegram.org")
        /** Telegram Bot API method names are alphanumeric/underscore. */
        val TELEGRAM_METHOD = Regex("^[A-Za-z0-9_]+$")
        val TOKEN_FORMAT = Regex("""\d{1,20}:[A-Za-z0-9_-]{20,80}""")
    }
}
