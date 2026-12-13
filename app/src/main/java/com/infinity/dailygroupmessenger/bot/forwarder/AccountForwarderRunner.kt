package com.infinity.dailygroupmessenger.bot.forwarder

import android.content.Context
import com.infinity.dailygroupmessenger.bot.data.TargetList
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.runtime.BotRunner
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.tdlib.AccountLocks
import com.infinity.dailygroupmessenger.tdlib.TdAccountSession
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * Forwards new posts of source channels to a target (usually the queue poster bot) as the user's own
 * Telegram account, using the same TDLib session as the daily sender. The account can only be open in one
 * client at a time, so this runner holds the account lock while it runs and steps aside (closing its
 * client) whenever a login, logout or scheduled send asks for the account via [AccountLocks.requestYield].
 */
class AccountForwarderRunner(override val botId: String) : BotRunner, ForwarderControl {

    override var onTerminated: (() -> Unit)? = null

    private val _status = MutableStateFlow(BotRunState(botId = botId))
    override val status: StateFlow<BotRunState> = _status.asStateFlow()

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var log: (String, String) -> Unit = { _, _ -> }

    @Volatile
    private var stopping = false

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private class Pending(val chatId: Long, var lastMs: Long) {
        val messages = ArrayList<TdApi.Message>()
    }

    private data class LiveLoopContext(
        val session: TdAccountSession,
        val config: ForwarderConfig,
        val sources: Map<Long, String>,
        val targetIds: List<Long>,
        val albums: MutableMap<Long, Pending>,
        val statePath: File,
        val incoming: Channel<TdApi.Message>
    )

    private sealed class Task {
        data class Backfill(val request: BackfillRequest) : Task()
        data class Reset(val chatIds: List<Long>) : Task()
    }

    private val tasks = Channel<Task>(Channel.UNLIMITED)
    private val queuedTasks = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile private var paused = false
    @Volatile private var cancelJob = false
    @Volatile private var currentJob: String? = null
    @Volatile private var sourceDescs: List<SourceDesc> = emptyList()
    @Volatile private var liveSession: TdAccountSession? = null
    @Volatile private var liveCfg: ForwarderConfig? = null
    @Volatile private var joinsJob: Job? = null
    @Volatile private var joinsStop = false
    @Volatile private var joinsInfo = ""
    private val cSent = java.util.concurrent.atomic.AtomicInteger(0)
    private val cSkipped = java.util.concurrent.atomic.AtomicInteger(0)
    private val cFailed = java.util.concurrent.atomic.AtomicInteger(0)
    private val cCovered = java.util.concurrent.atomic.AtomicInteger(0)

    private class FatalForwarderException(message: String) : Exception(message)

    private var baseConfig = ForwarderConfig()
    private var settingsPath: File? = null

    /** Settings changed from chat, on top of [baseConfig]. */
    @Volatile private var overrides: Map<String, String> = emptyMap()
    @Volatile private var restartRequested = false

    private fun effectiveConfig(): ForwarderConfig = ForwarderSettings.effective(baseConfig, overrides)

    private val overridesSerializer = MapSerializer(String.serializer(), String.serializer())

    private fun loadOverrides(file: File): Map<String, String> =
        runCatching { json.decodeFromString(overridesSerializer, file.readText()) }.getOrDefault(emptyMap())
            .filterKeys { it in ForwarderSettings.KEYS && it != "dry_run" }

    /** `dry_run` is deliberately not saved: a restart always goes back to real forwarding. */
    private fun saveOverrides() {
        val file = settingsPath ?: return
        runCatching {
            val toSave = overrides.filterKeys { it != "dry_run" }
            if (toSave.isEmpty()) file.delete() else file.writeText(json.encodeToString(overridesSerializer, toSave))
        }
    }

    /** Source chat id -> its username, so links back to the source channel are allowed. */
    private var sourceInfo: Map<Long, FwdSource> = emptyMap()

    /** True while catching up on past posts; those use the longer backfill delay. */
    private var backfilling = false

    /** Ensures `backfillAllOnStart` only queues once per bot start, not on every reconnect. */
    private var startupBackfillQueued = false

    override suspend fun start(context: Context?, config: BotConfig, workDir: File, onLog: (String, String) -> Unit) {
        if (scope != null) return
        log = onLog
        val ctx = context ?: throw IllegalArgumentException("Android context is required")
        val decoded = runCatching { json.decodeFromString(ForwarderConfig.serializer(), config.moduleConfigJson) }
            .getOrElse { throw IllegalArgumentException("Forwarder settings are unreadable: ${it.message}") }
        val cfg = if (config.engine == BotEngineType.SAVED_MESSAGES_SHARER && decoded.sources.isEmpty()) {
            decoded.copy(sources = listOf("me"))
        } else {
            decoded
        }
        require(cfg.accountId.isNotBlank()) { "Choose the account to forward with" }
        require(cfg.sources.isNotEmpty()) { "Add at least one source channel" }
        require(cfg.target.isNotBlank()) { "Set the target (e.g. your group, channel, or bot)" }

        baseConfig = cfg
        settingsPath = File(workDir, "forwarder_settings.json").also { it.parentFile?.mkdirs() }
        overrides = settingsPath?.takeIf { it.exists() }?.let(::loadOverrides).orEmpty()
        restartRequested = false
        startupBackfillQueued = false
        stopping = false
        _status.value = BotRunState(botId = botId, status = BotStatus.STARTING)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        val statePath = File(workDir, "forwarder_state.json").also { it.parentFile?.mkdirs() }
        job = s.launch { runLoop(ctx.applicationContext, cfg, statePath) }
    }

    override suspend fun stop(timeoutMs: Long) {
        stopping = true
        _status.value = _status.value.copy(status = BotStatus.STOPPING)
        val j = job
        j?.cancel()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000L) + 20_000L) { j?.join() }
        scope?.coroutineContext?.get(Job)?.cancel()
        scope = null
        job = null
        _status.value = BotRunState(botId = botId, status = BotStatus.STOPPED)
    }

    override fun onNetworkAvailable() = Unit

    // ---------------------------------------------------------------------------------------------

    private suspend fun runLoop(ctx: Context, cfg: ForwarderConfig, statePath: File) {
        val mutex = AccountLocks.of(cfg.accountId)
        val owner = Any()
        try {
            while (currentCoroutineContext().isActive) {
                // Wait for any login / send that has priority, then take the account.
                if (AccountLocks.isYieldRequested(cfg.accountId) || !mutex.tryLock(owner)) {
                    _status.value = _status.value.copy(status = BotStatus.RECONNECTING, lastError = null)
                    delay(2_000L)
                    continue
                }
                try {
                    runSession(ctx, cfg, statePath)
                } finally {
                    if (mutex.holdsLock(owner)) mutex.unlock(owner)
                }
                // Session ended because the account was requested elsewhere: wait until it is free again.
                while (AccountLocks.isYieldRequested(cfg.accountId) && currentCoroutineContext().isActive) delay(1_000L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FatalForwarderException) {
            fail(e.message ?: "Forwarder failed", fatal = true)
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName, fatal = false)
        }
    }

    private fun fail(message: String, fatal: Boolean) {
        log("ERROR", message)
        _status.value = BotRunState(
            botId = botId, status = BotStatus.ERROR, lastError = message, lastLogLine = message, fatal = fatal
        )
        if (!stopping) onTerminated?.invoke()
    }

    private suspend fun runSession(ctx: Context, baseCfg: ForwarderConfig, statePath: File) {
        val cfg = ForwarderSettings.effective(baseCfg, overrides)
        val store = ConfigStore(ctx)
        val appCfg = store.loadConfig()
        val account = appCfg.accounts.firstOrNull { it.id == cfg.accountId }
            ?: throw FatalForwarderException("The selected account no longer exists")
        if (!account.authorized) throw FatalForwarderException("Account \"${account.name}\" is not logged in; log in first")
        val apiId = if (account.apiId != 0) account.apiId else appCfg.defaultApiId
        val apiHash = account.apiHash.ifBlank { appCfg.defaultApiHash }
        if (apiId == 0 || apiHash.isBlank()) throw FatalForwarderException("API ID / API Hash missing for \"${account.name}\"")

        val session = TdAccountSession(
            baseDir = store.tdlibDirFor(account.id),
            apiId = apiId,
            apiHash = apiHash,
            dbEncryptionKey = store.getOrCreateDbKey(account.id, account.name)
        )
        val incoming = Channel<TdApi.Message>(Channel.UNLIMITED)
        session.updateListener = { obj -> if (obj is TdApi.UpdateNewMessage) incoming.trySend(obj.message) }
        try {
            session.start()
            if (!session.waitUntilReady(60_000L)) {
                if (session.needsLogin()) throw FatalForwarderException("Telegram session expired; log in again")
                throw IllegalStateException("Could not connect to Telegram")
            }
            // Result ignored on purpose: it reports an error once all chats are already loaded.
            session.sendRequest(TdApi.LoadChats(TdApi.ChatListMain(), 200))

            val sources = resolveAll(session, cfg.sources)
            sourceInfo = sources.mapValues { (chatId, ref) -> FwdSource(usernameOf(session, chatId, ref), chatId) }
            sourceDescs = sources.map { (chatId, ref) ->
                SourceDesc(chatId, titleOf(session, chatId, ref), sourceInfo[chatId]?.username.orEmpty())
            }
            val targetIds = resolveTargets(session, cfg)
            if (sources.isEmpty()) throw FatalForwarderException("None of the source channels could be found (is the account a member?)")
            log("INFO", "Forwarding ${sources.size} source(s) as ${account.name}.")
            liveSession = session
            liveCfg = cfg
            _status.value = BotRunState(
                botId = botId, status = BotStatus.RUNNING, startedAtEpochMs = System.currentTimeMillis()
            )

            var state = loadState(statePath)
            backfilling = true
            try {
                state = catchUp(session, cfg, sources, targetIds, state, statePath)
            } finally {
                backfilling = false
            }
            if (cfg.backfillAllOnStart && !startupBackfillQueued) {
                startupBackfillQueued = true
                submitBackfill(BackfillRequest(spec = "all", dryRun = cfg.dryRun))
            }
            eventLoop(session, cfg, sources, targetIds, incoming, state, statePath)
        } finally {
            liveSession = null
            liveCfg = null
            session.updateListener = null
            incoming.close()
            withContext(NonCancellable) { runCatching { session.close() } }
        }
    }

    private suspend fun resolveAll(session: TdAccountSession, refs: List<String>): Map<Long, String> {
        val out = LinkedHashMap<Long, String>()
        for (ref in refs) {
            val id = resolveChat(session, ref)
            if (id == null) log("WARN", "Source not found: $ref") else out[id] = ref
        }
        return out
    }

    private fun isSavedMessagesRef(ref: String): Boolean =
        ref.trim().lowercase() in setOf("me", "saved", "saved_messages")

    private suspend fun resolveChat(session: TdAccountSession, raw: String): Long? {
        val ref = raw.trim()
        if (ref.isEmpty()) return null
        if (isSavedMessagesRef(ref)) {
            val me = session.sendRequest(TdApi.GetMe()) as? TdApi.User ?: return null
            val chat = session.sendRequest(TdApi.CreatePrivateChat(me.id, false)) as? TdApi.Chat
            return chat?.id
        }
        val numeric = ref.toLongOrNull()
        val res = if (numeric != null) {
            session.sendRequest(TdApi.GetChat(numeric))
        } else {
            val username = ref.replace(TME_PREFIX, "").removePrefix("@").trim('/')
            session.sendRequest(TdApi.SearchPublicChat(username))
        }
        return (res as? TdApi.Chat)?.id
    }

    // ---- catch-up / backfill --------------------------------------------------------------------

    private suspend fun catchUp(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        sources: Map<Long, String>,
        targetIds: List<Long>,
        initial: ForwarderState,
        statePath: File
    ): ForwarderState {
        var state = initial
        for ((chatId, ref) in sources) {
            state = catchUpSource(session, cfg, chatId, ref, targetIds, state, statePath)
        }
        saveState(statePath, state)
        return state
    }

    private suspend fun catchUpSource(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        chatId: Long,
        ref: String,
        targetIds: List<Long>,
        initial: ForwarderState,
        statePath: File
    ): ForwarderState {
        val lastSeen = initial.lastSeen[chatId.toString()]
        var state = initial
        if (lastSeen != null) state = forwardNewHistory(session, cfg, chatId, targetIds, state, statePath, lastSeen)
        val catchUp = initialCatchUpMessages(session, cfg, chatId, state, lastSeen)
        state = catchUp.state
        val wanted = catchUp.messages
        val messages = if (cfg.backfillOnStart > 0 && lastSeen != null) {
            val extra = fetchHistory(session, chatId, 0L, cfg.backfillOnStart)
            wanted + extra.filter { message -> wanted.none { it.id == message.id } }
        } else {
            wanted
        }
        if (messages.isNotEmpty()) state = processHistory(session, cfg, targetIds, messages, state, statePath)
        if (wanted.isNotEmpty()) log("INFO", "Caught up $ref (${wanted.size} post(s) checked).")
        return state
    }

    private suspend fun forwardNewHistory(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        chatId: Long,
        targetIds: List<Long>,
        initial: ForwarderState,
        statePath: File,
        lastSeen: Long
    ): ForwarderState {
        var state = initial
        var cursor = lastSeen
        while (true) {
            val batch = fetchHistory(session, chatId, minIdExclusive = cursor, maxCount = CATCH_UP_MAX)
            if (batch.isEmpty()) break
            state = processHistory(session, cfg, targetIds, batch, state, statePath)
            val newest = batch.last().id
            if (batch.size < CATCH_UP_MAX || newest <= cursor) break
            cursor = newest
        }
        return state
    }

    private data class CatchUpHistory(val state: ForwarderState, val messages: List<TdApi.Message>)

    private suspend fun initialCatchUpMessages(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        chatId: Long,
        state: ForwarderState,
        lastSeen: Long?
    ): CatchUpHistory = when {
        lastSeen != null -> CatchUpHistory(state, emptyList())
        cfg.backfillOnStart > 0 -> CatchUpHistory(
            state,
            fetchHistory(session, chatId, 0L, cfg.backfillOnStart)
        )
        else -> {
            // First start: begin with new posts only, remember where "now" is.
            val newest = fetchHistory(session, chatId, 0L, 1).firstOrNull()
            val updatedState = newest?.let { state.withLastSeen(chatId, it.id) } ?: state
            CatchUpHistory(updatedState, emptyList())
        }
    }

    private suspend fun processHistory(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        targetIds: List<Long>,
        messages: List<TdApi.Message>,
        state: ForwarderState,
        statePath: File
    ): ForwarderState = processUnits(
        session,
        cfg,
        targetIds,
        ForwardGrouping.group(messages, { it.id }, { it.mediaAlbumId }),
        state,
        statePath
    )

    private suspend fun fetchHistory(
        session: TdAccountSession,
        chatId: Long,
        minIdExclusive: Long,
        maxCount: Int
    ): List<TdApi.Message> {
        val out = ArrayList<TdApi.Message>()
        var from = 0L
        var guard = 0
        while (out.size < maxCount && guard++ < 100) {
            val res = session.sendRequest(TdApi.GetChatHistory(chatId, from, 0, 50, false))
            val messages = (res as? TdApi.Messages)?.messages?.toList().orEmpty()
            if (messages.isEmpty()) break
            var reached = false
            for (m in messages) {
                if (m.id <= minIdExclusive) {
                    reached = true
                    break
                }
                out.add(m)
                if (out.size >= maxCount) break
            }
            if (reached) break
            from = messages.last().id
        }
        return out.sortedBy { it.id }
    }

    // ---- live loop ------------------------------------------------------------------------------

    private suspend fun eventLoop(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        sources: Map<Long, String>,
        targetIds: List<Long>,
        incoming: Channel<TdApi.Message>,
        initial: ForwarderState,
        statePath: File
    ) {
        var state = initial
        var lastRetryMs = System.currentTimeMillis()
        val albums = LinkedHashMap<Long, Pending>()
        var loop = LiveLoopContext(session, cfg, sources, targetIds, albums, statePath, incoming)
        while (currentCoroutineContext().isActive) {
            loop = loop.copy(config = effectiveConfig())
            if (restartRequested) {
                restartRequested = false
                log("INFO", "Restarting the forwarder to apply the changed sources/target.")
                _status.value = _status.value.copy(status = BotStatus.RECONNECTING, lastError = null)
                return
            }
            if (AccountLocks.isYieldRequested(cfg.accountId)) {
                log("INFO", "Account needed by another task; pausing the forwarder briefly.")
                _status.value = _status.value.copy(status = BotStatus.RECONNECTING)
                return
            }
            check(!session.closed) { "Telegram session closed unexpectedly" }

            val task = if (paused) null else tasks.tryReceive().getOrNull()
            if (task != null) {
                queuedTasks.decrementAndGet()
                state = runTask(loop, state, task)
            }
            if (paused) {
                delay(500L) // live posts stay queued in the channel until /resume
                continue
            }

            val msg = withTimeoutOrNull(1_000L) { incoming.receiveCatching().getOrNull() }
            val now = System.currentTimeMillis()
            if (msg != null) state = handleLiveMessage(loop, state, msg, now)
            if (state.failed.isNotEmpty() && now - lastRetryMs >= RETRY_FAILED_EVERY_MS) {
                lastRetryMs = now
                state = retryFailed(session, loop.config, targetIds, state, statePath)
            }
            val units = takeReadyAlbums(albums, now)
            state = processReadyAlbums(loop, units, state)
            if (_status.value.status == BotStatus.RECONNECTING) {
                _status.value = _status.value.copy(status = BotStatus.RUNNING)
            }
        }
    }

    private suspend fun handleLiveMessage(
        loop: LiveLoopContext,
        initial: ForwarderState,
        message: TdApi.Message,
        now: Long
    ): ForwarderState {
        if (!loop.sources.containsKey(message.chatId)) return initial
        if (message.mediaAlbumId != 0L) {
            bufferAlbumPart(loop.albums, message, now)
            return initial
        }
        return processUnits(loop.session, loop.config, loop.targetIds, listOf(listOf(message)), initial, loop.statePath)
    }

    private suspend fun processReadyAlbums(
        loop: LiveLoopContext,
        units: List<List<TdApi.Message>>,
        state: ForwarderState
    ): ForwarderState = if (units.isEmpty()) state else processUnits(
        loop.session,
        loop.config,
        loop.targetIds,
        units,
        state,
        loop.statePath
    )

    /** Re-fetches posts whose forward failed earlier and tries them again. */
    private suspend fun retryFailed(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        targetIds: List<Long>,
        initial: ForwarderState,
        statePath: File
    ): ForwarderState {
        var state = initial
        for ((chatKey, ids) in initial.failed) {
            val chatId = chatKey.toLongOrNull() ?: continue
            val res = session.sendRequest(TdApi.GetMessages(chatId, ids.toLongArray()))
            val messages = (res as? TdApi.Messages)?.messages?.filterNotNull().orEmpty()
            val missing = ids.filter { id -> messages.none { it.id == id } }
            if (missing.isNotEmpty()) state = state.markHandled(chatId, missing) // deleted meanwhile: give up
            if (messages.isEmpty()) continue
            log("INFO", "Retrying ${messages.size} post(s) that failed earlier.")
            val units = ForwardGrouping.group(messages, { it.id }, { it.mediaAlbumId })
            state = processUnits(session, cfg, targetIds, units, state, statePath)
        }
        saveState(statePath, state)
        return state
    }

    private fun bufferAlbumPart(albums: MutableMap<Long, Pending>, msg: TdApi.Message, now: Long) {
        val p = albums.getOrPut(msg.mediaAlbumId) { Pending(msg.chatId, now) }
        p.messages.add(msg)
        p.lastMs = now
    }

    /** Removes albums that stopped receiving parts and returns them as forwarding units. */
    private fun takeReadyAlbums(albums: MutableMap<Long, Pending>, now: Long): List<List<TdApi.Message>> {
        val ready = albums.filterValues { now - it.lastMs >= ALBUM_IDLE_MS }
        ready.keys.forEach { albums.remove(it) }
        return ready.values.map { p -> p.messages.sortedBy { it.id } }
    }

    // ---- filtering + forwarding -----------------------------------------------------------------

    private suspend fun processUnits(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        targetIds: List<Long>,
        units: List<List<TdApi.Message>>,
        initial: ForwarderState,
        statePath: File,
        redo: Boolean = false,
        persist: Boolean = true,
        delaySec: Int? = null
    ): ForwarderState {
        var state = initial
        for (unit in units) {
            if (unit.isEmpty()) continue
            val chatId = unit.first().chatId
            val ids = unit.map { it.id }
            if (!redo && ids.all { state.isHandled(chatId, it) }) continue
            val reason = ForwardFilter.skipReason(
                ForwardFilter.combine(unit.map { infoOf(it) }), cfg, sourceInfo[chatId] ?: FwdSource(chatId = chatId)
            )
            val sent = when {
                reason != null -> {
                    log("INFO", "Skipped post ${ids.first()}: $reason.")
                    cSkipped.incrementAndGet()
                    true
                }
                cfg.dryRun -> {
                    log("INFO", "Dry run: would forward ${ids.size} message(s) starting at ${ids.first()}.")
                    cSent.incrementAndGet()
                    true
                }
                else -> forward(session, cfg, targetIds, chatId, unit).also {
                    if (it) cSent.incrementAndGet() else cFailed.incrementAndGet()
                }
            }
            if (persist) {
                state = if (sent) {
                    state.markHandled(chatId, ids).withCovered(chatId, ids.min(), ids.max())
                } else {
                    state.markFailed(chatId, ids)
                }
                saveState(statePath, state)
            }
            val pauseSec = delaySec ?: if (backfilling) cfg.backfillDelaySec else cfg.forwardDelaySec
            if (reason == null && !cfg.dryRun && sent && pauseSec > 0) delay(pauseSec * 1000L)
        }
        return state
    }

    // ---- backfill jobs + control ---------------------------------------------------------------

    private suspend fun runTask(loop: LiveLoopContext, state: ForwarderState, task: Task): ForwarderState = when (task) {
        is Task.Backfill -> runBackfill(loop, state, task.request)
        is Task.Reset -> {
            val cleared = state.withoutProgress(task.chatIds)
            saveState(loop.statePath, cleared)
            log("INFO", "Forgot the saved progress of ${task.chatIds.size} source(s).")
            cleared
        }
    }

    private data class HistRef(val id: Long, val albumId: Long)

    private suspend fun runBackfill(loop: LiveLoopContext, initial: ForwarderState, req: BackfillRequest): ForwarderState {
        var state = initial
        val chosen = BackfillParser.matchSources(sourceDescs, req.source).filter { loop.sources.containsKey(it.chatId) }
        val description = BackfillParser.describe(req)
        if (chosen.isEmpty()) {
            log("WARN", "Backfill ($description): no source matches \"${req.source}\".")
            return state
        }
        val dry = req.dryRun || loop.config.dryRun
        val cfg = if (dry) loop.config.copy(dryRun = true) else loop.config
        val before = intArrayOf(cSent.get(), cSkipped.get(), cFailed.get(), cCovered.get())
        currentJob = description
        cancelJob = false
        backfilling = true
        log("INFO", "Backfill started: $description.")
        try {
            for (src in chosen) {
                if (stopJob()) break
                state = backfillSource(loop, state, req, cfg, dry, src)
            }
        } finally {
            backfilling = false
            currentJob = null
        }
        val head = if (cancelJob) "Backfill cancelled" else "Backfill finished"
        val verb = if (dry) "would forward" else "forwarded"
        log(
            "INFO",
            "$head: $verb ${cSent.get() - before[0]}, skipped ${cSkipped.get() - before[1]}, " +
                "failed ${cFailed.get() - before[2]}" +
                (if (cCovered.get() > before[3]) "; ${cCovered.get() - before[3]} already handled by an earlier run (add redo to repeat them)." else ".")
        )
        cancelJob = false
        return state
    }

    private suspend fun stopJob(): Boolean = cancelJob || restartRequested || !currentCoroutineContext().isActive

    private suspend fun backfillSource(
        loop: LiveLoopContext,
        initial: ForwarderState,
        req: BackfillRequest,
        cfg: ForwarderConfig,
        dry: Boolean,
        src: SourceDesc
    ): ForwarderState {
        var state = initial
        val refs = collectRefs(loop.session, src.chatId, req, state)
        val units = ForwardGrouping.group(refs, { it.id }, { it.albumId })
        log("INFO", "Backfill [${src.title}]: ${refs.size} post(s) to check.")
        var runLo = 0L
        var failed = false
        for (unit in units) {
            while (paused && !cancelJob) delay(500L)
            if (stopJob() || AccountLocks.isYieldRequested(loop.config.accountId)) {
                if (!cancelJob) log("INFO", "Backfill interrupted (account needed elsewhere); run it again, finished posts are skipped.")
                break
            }
            state = liveTick(loop, state)
            val ids = unit.map { it.id }
            val res = loop.session.sendRequest(TdApi.GetMessages(src.chatId, ids.toLongArray()))
            val messages = (res as? TdApi.Messages)?.messages?.filterNotNull().orEmpty().sortedBy { it.id }
            val failedBefore = cFailed.get()
            if (messages.isNotEmpty()) {
                state = processUnits(
                    loop.session, cfg, loop.targetIds, listOf(messages), state, loop.statePath,
                    redo = req.reset, persist = !dry, delaySec = cfg.backfillDelaySec
                )
            }
            if (cFailed.get() > failedBefore) failed = true
            if (!dry && !failed) {
                if (runLo == 0L) runLo = ids.min()
                state = state.withCovered(src.chatId, runLo, ids.max())
                saveState(loop.statePath, state)
            }
        }
        return state
    }

    /** Newest-first walk of a source's history, narrowed by the request; returns light references only. */
    private suspend fun collectRefs(
        session: TdAccountSession,
        chatId: Long,
        req: BackfillRequest,
        state: ForwarderState
    ): List<HistRef> {
        val out = ArrayList<HistRef>()
        var scanned = 0
        var from = 0L
        var pages = 0
        walk@ while (pages++ < MAX_HISTORY_PAGES && !stopJob()) {
            val res = session.sendRequest(TdApi.GetChatHistory(chatId, from, 0, 100, false))
            val page = (res as? TdApi.Messages)?.messages?.filterNotNull().orEmpty()
            if (page.isEmpty()) break
            for (m in page) {
                if ((req.toId > 0 && m.id > req.toId) || (req.toSec > 0 && m.date > req.toSec)) continue
                if ((req.fromId > 0 && m.id < req.fromId) || (req.fromSec > 0 && m.date < req.fromSec)) break@walk
                scanned++
                if (!req.isAll && scanned > req.limit) break@walk
                if (!req.reset && state.isCovered(chatId, m.id)) {
                    cCovered.incrementAndGet()
                    continue
                }
                out.add(HistRef(m.id, m.mediaAlbumId))
            }
            from = page.last().id
        }
        return out
    }

    /** Lets live posts through while a long backfill runs. */
    private suspend fun liveTick(loop: LiveLoopContext, initial: ForwarderState): ForwarderState {
        var state = initial
        val now = System.currentTimeMillis()
        while (true) {
            val m = loop.incoming.tryReceive().getOrNull() ?: break
            state = handleLiveMessage(loop, state, m, now)
        }
        return processReadyAlbums(loop, takeReadyAlbums(loop.albums, now), state)
    }

    override fun submitBackfill(request: BackfillRequest): String {
        if (sourceDescs.isEmpty()) return "The forwarder is not connected yet. Start it first."
        if (BackfillParser.matchSources(sourceDescs, request.source).isEmpty()) {
            return "No source matches \"${request.source}\"."
        }
        queuedTasks.incrementAndGet()
        tasks.trySend(Task.Backfill(request))
        val ahead = queuedTasks.get() - 1 + if (currentJob != null) 1 else 0
        val text = BackfillParser.describe(request)
        return if (ahead > 0) "Queued: $text ($ahead ahead)." else "Backfill starts now: $text."
    }

    override fun cancelBackfill(): String {
        var dropped = 0
        while (tasks.tryReceive().isSuccess) {
            queuedTasks.decrementAndGet()
            dropped++
        }
        val running = currentJob != null
        if (running) cancelJob = true
        return when {
            running && dropped > 0 -> "Cancelling the running backfill and dropping $dropped queued."
            running -> "Cancelling the running backfill."
            dropped > 0 -> "Dropped $dropped queued backfill(s)."
            else -> "No backfill is running."
        }
    }

    override fun setPaused(paused: Boolean): String {
        this.paused = paused
        return if (paused) "Forwarding paused; live posts wait until you resume." else "Forwarding resumed."
    }

    override fun resetProgress(source: String): String {
        val chosen = BackfillParser.matchSources(sourceDescs, source)
        if (chosen.isEmpty()) return "No source matches \"$source\"."
        queuedTasks.incrementAndGet()
        tasks.trySend(Task.Reset(chosen.map { it.chatId }))
        return "Forgetting the saved progress of ${chosen.size} source(s)."
    }

    override fun statusText(): String {
        val lines = ArrayList<String>()
        lines += "Sources: " + sourceDescs.joinToString(", ") { it.title.ifBlank { it.username } }.ifBlank { "(not connected)" }
        lines += if (paused) "Paused" else "Running"
        currentJob?.let { lines += "Backfill: $it" }
        if (joinsInfo.isNotEmpty()) lines += "Join approval: $joinsInfo"
        if (queuedTasks.get() > 0) lines += "Queued jobs: ${queuedTasks.get()}"
        lines += "Forwarded ${cSent.get()}, skipped ${cSkipped.get()}, failed ${cFailed.get()} since start"
        return lines.joinToString("\n")
    }

    // ---- chat commands ------------------------------------------------------------------------------

    private fun h(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    override suspend fun execute(command: FwdCommand, posterUsername: String): String = when (command) {
        FwdCommand.Status -> statusHtml()
        FwdCommand.Pause -> h(setPaused(true))
        FwdCommand.Resume -> h(setPaused(false))
        FwdCommand.Cancel -> h(cancelBackfill())
        FwdCommand.Restart -> {
            restartRequested = true
            "🔄 Restarting the forwarder."
        }
        is FwdCommand.Reset -> h(resetProgress(command.source))
        is FwdCommand.Backfill -> h(submitBackfill(command.request))
        is FwdCommand.SetSetting -> setSettingReply(command.key, command.value)
        is FwdCommand.Sources -> sourcesReply(command)
        is FwdCommand.Target -> targetReply(command.ref, posterUsername)
        is FwdCommand.Joins -> h(
            when (command.action) {
                "count" -> joinsCount()
                "approve" -> approveJoins(command.amount)
                else -> stopJoins()
            }
        )
        is FwdCommand.Invalid -> h(command.message)
    }

    private fun statusHtml(): String {
        val eff = effectiveConfig()
        val sb = StringBuilder("🔁 <b>Channel Forwarder</b>\n")
        statusText().lines().forEach { sb.append("• ").append(h(it)).append('\n') }
        sb.append("\n<b>Settings</b> (✎ = changed from chat)\n")
        for (key in ForwarderSettings.KEYS) {
            val mark = if (key in overrides) " ✎" else ""
            sb.append("• <code>").append(key).append("</code>: ").append(h(ForwarderSettings.display(eff, key))).append(mark).append('\n')
        }
        return sb.toString().trimEnd()
    }

    private suspend fun setSettingReply(rawKey: String?, value: String): String {
        if (rawKey == null) {
            return "<b>Settings</b>\n" + ForwarderSettings.KEYS.joinToString("\n") { "• <code>$it</code>" } +
                "\n\n<code>/fwd set key value</code> · <code>/fwd set key reset</code> restores the saved value."
        }
        if (rawKey !in ForwarderSettings.KEYS) return "Unknown setting <code>${h(rawKey)}</code>. Send <code>/fwd set</code> for the list."
        if (value.isBlank()) {
            return "<code>$rawKey</code> = ${h(ForwarderSettings.display(effectiveConfig(), rawKey))}"
        }
        if (value.trim().lowercase() in setOf("reset", "default")) {
            overrides = overrides - rawKey
            saveOverrides()
            if (rawKey in ForwarderSettings.RESTART_KEYS) restartRequested = true
            return "↩️ <code>$rawKey</code> is back to ${h(ForwarderSettings.display(effectiveConfig(), rawKey))}."
        }
        return when (val parsed = ForwarderSettings.parse(rawKey, value, effectiveConfig())) {
            is ForwarderSettings.Parsed.Error -> "⚠️ <code>$rawKey</code>: ${h(parsed.message)}. Nothing changed."
            is ForwarderSettings.Parsed.Ok -> applySetting(rawKey, parsed.value)
        }
    }

    /** Checks channel names against Telegram first (a wrong name changes nothing), then saves and applies. */
    private suspend fun applySetting(key: String, canonical: String): String {
        if (key == "sources" || key == "target" || key == "extra_targets") {
            val session = liveSession ?: return "⚠️ The forwarder is not connected yet, so channel names cannot be checked. Nothing changed."
            val refs = if (key == "target") listOf(canonical) else canonical.split(',').filter { it.isNotBlank() }
            val missing = refs.filter { resolveChat(session, it) == null }
            if (missing.isNotEmpty()) {
                return "⚠️ Could not find ${h(missing.joinToString(", "))} (is the account a member?). Nothing changed."
            }
        }
        overrides = overrides + (key to canonical)
        saveOverrides()
        if (key in ForwarderSettings.RESTART_KEYS) restartRequested = true
        val shown = h(ForwarderSettings.display(effectiveConfig(), key))
        return "✅ <code>$key</code> = $shown" + if (key in ForwarderSettings.RESTART_KEYS) "\nRestarting to apply it." else ""
    }

    private suspend fun sourcesReply(cmd: FwdCommand.Sources): String {
        val current = effectiveConfig().sources
        if (cmd.action == "list") {
            val named = sourceDescs.map { it.title.ifBlank { it.username } }
            val lost = current.size - sourceDescs.size
            return "<b>Sources</b>\n" + current.joinToString("\n") { "• ${h(it)}" } +
                (if (named.isNotEmpty()) "\n\nConnected: ${h(named.joinToString(", "))}" else "") +
                (if (lost > 0) "\n⚠️ $lost could not be found (is the account a member?)." else "")
        }
        val updated = when (cmd.action) {
            "add" -> current + cmd.refs.filter { r -> current.none { it.equals(r, true) } }
            "remove" -> current.filter { c -> cmd.refs.none { it.equals(c, true) } }
            else -> cmd.refs
        }.distinct()
        if (updated.isEmpty()) return "⚠️ At least one source is needed. Nothing changed."
        if (updated == current) return "Sources unchanged."
        return applySetting("sources", updated.joinToString(","))
    }

    private suspend fun targetReply(ref: String, posterUsername: String): String {
        if (ref.isBlank()) return "Target: ${h(effectiveConfig().target.ifBlank { "(none)" })}"
        val wanted = if (ref.equals("here", true)) {
            if (posterUsername.isBlank()) return "⚠️ This bot has no @username, so <code>here</code> cannot be used."
            "@" + posterUsername.removePrefix("@")
        } else {
            ref
        }
        return applySetting("target", wanted)
    }

    // ---- join requests ----------------------------------------------------------------------------

    private class TdJoinApi(private val session: TdAccountSession, private val chatId: Long) : JoinRequestApi {
        var lastError: String = ""

        override suspend fun total(): Int? {
            val res = session.sendRequest(TdApi.GetChatJoinRequests(chatId, "", "", null, 1))
            if (res is TdApi.Error) lastError = res.message
            return (res as? TdApi.ChatJoinRequests)?.totalCount
        }

        override suspend fun nextPage(limit: Int): List<Long> =
            (session.sendRequest(TdApi.GetChatJoinRequests(chatId, "", "", null, limit)) as? TdApi.ChatJoinRequests)
                ?.requests?.map { it.userId }.orEmpty()

        override suspend fun approve(userId: Long): ApproveOutcome =
            when (val res = session.sendRequest(TdApi.ProcessChatJoinRequest(chatId, userId, true))) {
                is TdApi.Ok -> ApproveOutcome.Approved
                is TdApi.Error ->
                    if (res.code == 429) {
                        val wait = Regex("(\\d+)").find(res.message.substringAfter("retry after", res.message))?.value?.toIntOrNull()
                        ApproveOutcome.RetryAfter(wait ?: 5)
                    } else {
                        ApproveOutcome.Failed(res.message)
                    }
                else -> ApproveOutcome.Failed("unexpected response")
            }
    }

    private suspend fun joinsApi(): Pair<TdJoinApi, String>? {
        val session = liveSession ?: return null
        val ref = liveCfg?.joinsChannel.orEmpty().trim()
        if (ref.isEmpty()) return null
        val chatId = resolveChat(session, ref) ?: return null
        return TdJoinApi(session, chatId) to ref
    }

    override suspend fun joinsCount(): String {
        if (liveSession == null) return "The forwarder is not connected yet."
        if (liveCfg?.joinsChannel.isNullOrBlank()) return "Set the join requests channel in the bot settings first."
        val (api, ref) = joinsApi() ?: return "Could not find the join requests channel."
        val total = api.total() ?: return "Could not read the join requests (${api.lastError.ifBlank { "is the account an admin with the invite-users right?" }})."
        return "$total pending join request(s) in $ref."
    }

    override fun approveJoins(amount: Int): String {
        val s = scope ?: return "The forwarder is not running."
        if (joinsJob?.isActive == true) return "Join approval is already running; stop it first."
        val delaySec = (liveCfg?.joinsDelaySec ?: 2).coerceAtLeast(1)
        joinsStop = false
        joinsInfo = "starting"
        joinsJob = s.launch {
            try {
                val (api, ref) = joinsApi() ?: run {
                    log("WARN", "Join approval: set a join requests channel and make sure the account is an admin there.")
                    return@launch
                }
                log("INFO", "Approving join requests in $ref, one every ${delaySec}s.")
                val result = JoinApprover(api, delaySec * 1000L, log = log).run(
                    limit = amount,
                    shouldStop = { joinsStop || AccountLocks.isYieldRequested(liveCfg?.accountId.orEmpty()) },
                    onProgress = { done, wanted ->
                        joinsInfo = "$done of $wanted approved"
                        log("INFO", "Approved $done of $wanted join requests…")
                    }
                )
                val head = if (result.stopped) "Join approval stopped" else "Join approval finished"
                log("INFO", "$head: approved ${result.approved} of ${result.wanted}, failed ${result.failed}.")
            } finally {
                joinsInfo = ""
            }
        }
        return if (amount <= 0) "Approving every pending join request." else "Approving up to $amount join request(s)."
    }

    override fun stopJoins(): String =
        if (joinsJob?.isActive == true) {
            joinsStop = true
            "Stopping join approval after the current request."
        } else {
            "No join approval is running."
        }

    private suspend fun titleOf(session: TdAccountSession, chatId: Long, ref: String): String =
        (session.sendRequest(TdApi.GetChat(chatId)) as? TdApi.Chat)?.title ?: ref

    /** The primary target must exist; extra targets that cannot be found are skipped with a warning. */
    private suspend fun resolveTargets(session: TdAccountSession, cfg: ForwarderConfig): List<Long> {
        val refs = TargetList.merge(cfg.target, cfg.extraTargets)
        val ids = LinkedHashSet<Long>()
        for ((index, ref) in refs.withIndex()) {
            val id = resolveChat(session, ref)
            when {
                id != null -> ids.add(id)
                index == 0 -> throw FatalForwarderException("Could not find the target $ref")
                else -> log("WARN", "Extra target not found, skipped: $ref")
            }
        }
        return ids.toList()
    }

    /**
     * Sends to every target. A post that reached at least one target counts as handled: retrying it
     * later would duplicate it in the targets that already have it. It is retried only when no target got it.
     */
    private suspend fun forward(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        targetIds: List<Long>,
        chatId: Long,
        unit: List<TdApi.Message>
    ): Boolean {
        val results = ArrayList<Boolean>(targetIds.size)
        for ((index, target) in targetIds.withIndex()) {
            results += forwardTo(session, cfg, target, chatId, unit)
            if (index < targetIds.size - 1 && cfg.forwardDelaySec > 0) delay(cfg.forwardDelaySec * 1000L)
        }
        if (results.any { it } && !results.all { it }) {
            log("WARN", "Forwarded to ${results.count { it }} of ${results.size} targets; the rest are not retried to avoid duplicates.")
        }
        return results.any { it }
    }

    private fun toCopyContent(m: TdApi.Message): TdApi.InputMessageContent? = when (val content = m.content) {
        is TdApi.MessageDocument -> content.document.document.remote?.id?.takeIf { it.isNotBlank() }?.let { rid ->
            TdApi.InputMessageDocument().apply {
                document = TdApi.InputFileRemote(rid)
                caption = content.caption
            }
        }
        is TdApi.MessageVideo -> content.video.video.remote?.id?.takeIf { it.isNotBlank() }?.let { rid ->
            TdApi.InputMessageVideo().apply {
                video = TdApi.InputFileRemote(rid)
                duration = content.video.duration
                width = content.video.width
                height = content.video.height
                supportsStreaming = content.video.supportsStreaming
                caption = content.caption
                hasSpoiler = content.hasSpoiler
                showCaptionAboveMedia = content.showCaptionAboveMedia
            }
        }
        is TdApi.MessagePhoto -> content.photo.sizes.maxByOrNull { it.width * it.height }
            ?.let { largest ->
                largest.photo.remote?.id?.takeIf { it.isNotBlank() }?.let { rid ->
                    TdApi.InputMessagePhoto().apply {
                        photo = TdApi.InputFileRemote(rid)
                        width = largest.width
                        height = largest.height
                        caption = content.caption
                        hasSpoiler = content.hasSpoiler
                        showCaptionAboveMedia = content.showCaptionAboveMedia
                    }
                }
            }
        is TdApi.MessageAnimation -> content.animation.animation.remote?.id?.takeIf { it.isNotBlank() }?.let { rid ->
            TdApi.InputMessageAnimation().apply {
                animation = TdApi.InputFileRemote(rid)
                duration = content.animation.duration
                width = content.animation.width
                height = content.animation.height
                caption = content.caption
                hasSpoiler = content.hasSpoiler
                showCaptionAboveMedia = content.showCaptionAboveMedia
            }
        }
        is TdApi.MessageAudio -> content.audio.audio.remote?.id?.takeIf { it.isNotBlank() }?.let { rid ->
            TdApi.InputMessageAudio().apply {
                audio = TdApi.InputFileRemote(rid)
                duration = content.audio.duration
                title = content.audio.title
                performer = content.audio.performer
                caption = content.caption
            }
        }
        is TdApi.MessageText -> TdApi.InputMessageText().apply {
            text = content.text
        }
        else -> null
    }

    private fun isAlbumCompatible(c: TdApi.InputMessageContent): Boolean =
        c is TdApi.InputMessagePhoto ||
            c is TdApi.InputMessageVideo ||
            c is TdApi.InputMessageDocument ||
            c is TdApi.InputMessageAudio

    private suspend fun forwardTo(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        targetId: Long,
        chatId: Long,
        unit: List<TdApi.Message>
    ): Boolean {
        val ids = unit.map { it.id }
        val copyContents = if (cfg.dropAuthor) unit.map { toCopyContent(it) } else emptyList()
        val canCleanCopySingle = cfg.dropAuthor && unit.size == 1 && copyContents.firstOrNull() != null
        val canCleanCopyAlbum = cfg.dropAuthor && unit.size > 1 &&
            copyContents.all { it != null && isAlbumCompatible(it) }
        repeat(3) { attempt ->
            val req: TdApi.Function<*> = when {
                canCleanCopySingle -> TdApi.SendMessage().apply {
                    this.chatId = targetId
                    this.inputMessageContent = copyContents.first()!!
                }
                canCleanCopyAlbum -> TdApi.SendMessageAlbum().apply {
                    this.chatId = targetId
                    this.inputMessageContents = copyContents.filterNotNull().toTypedArray()
                }
                else -> TdApi.ForwardMessages().apply {
                    this.chatId = targetId
                    this.fromChatId = chatId
                    this.messageIds = ids.toLongArray()
                    this.sendCopy = cfg.dropAuthor
                    this.removeCaption = false
                }
            }
            when (val res = session.sendRequest(req)) {
                is TdApi.Message, is TdApi.Messages -> {
                    val verb = if (canCleanCopySingle || canCleanCopyAlbum) "Clean-copied" else "Forwarded"
                    log("INFO", "$verb ${ids.size} message(s) from $chatId to $targetId.")
                    return true
                }
                is TdApi.Error -> {
                    val wait = retryAfterSeconds(res)
                    if (wait != null && attempt < 2) {
                        log("WARN", "Telegram asked to wait ${wait}s before forwarding.")
                        delay((wait + 1) * 1000L)
                    } else {
                        if (res.message.contains("FORWARDS_RESTRICTED", ignoreCase = true)) {
                            log("WARN", "Source $chatId has content protection on; forwarding from it is blocked.")
                        } else {
                            log("ERROR", "Forward to $targetId failed (${res.code}): ${res.message}")
                        }
                        // Permanent refusals (restricted channel, deleted post, ...) are not retried forever.
                        return res.code in 400..499 && res.code != 429
                    }
                }
                else -> {
                    log("ERROR", "Unexpected forward response")
                    return false
                }
            }
        }
        return false
    }

    private fun retryAfterSeconds(error: TdApi.Error): Int? {
        if (error.code != 429) return null
        return Regex("(\\d+)").find(error.message.substringAfter("retry after", error.message))?.value?.toIntOrNull() ?: 5
    }

    private fun infoOf(m: TdApi.Message): FwdMessageInfo {
        val content = m.content
        val hasMedia: Boolean
        val isPhoto: Boolean
        var isDocument = false
        var fileName: String? = null
        val formatted: TdApi.FormattedText?
        when (content) {
            is TdApi.MessagePhoto -> { hasMedia = true; isPhoto = true; formatted = content.caption }
            is TdApi.MessageVideo -> { hasMedia = true; isPhoto = false; formatted = content.caption }
            is TdApi.MessageAnimation -> { hasMedia = true; isPhoto = false; formatted = content.caption }
            is TdApi.MessageAudio -> { hasMedia = true; isPhoto = false; formatted = content.caption }
            is TdApi.MessageDocument -> {
                hasMedia = true
                isPhoto = content.document.mimeType.startsWith("image/")
                isDocument = true
                fileName = content.document.fileName
                formatted = content.caption
            }
            is TdApi.MessageText -> { hasMedia = false; isPhoto = false; formatted = content.text }
            else -> { hasMedia = false; isPhoto = false; formatted = null }
        }
        val text = formatted?.text.orEmpty()
        val hiddenLinks = formatted?.entities.orEmpty().mapNotNull { (it.type as? TdApi.TextEntityTypeTextUrl)?.url }
        val buttons = (m.replyMarkup as? TdApi.ReplyMarkupInlineKeyboard)?.rows.orEmpty().flatMap { it.toList() }
        return FwdMessageInfo(
            hasMedia = hasMedia,
            isPhoto = isPhoto,
            text = text,
            links = ForwardFilter.linksInText(text) + hiddenLinks,
            buttonUrls = buttons.mapNotNull { buttonUrl(it.type) },
            buttonLabels = buttons.map { it.text },
            isForward = m.forwardInfo != null,
            isDocument = isDocument,
            fileNames = listOfNotNull(fileName?.takeIf { it.isNotBlank() })
        )
    }

    private fun buttonUrl(type: TdApi.InlineKeyboardButtonType): String? = when (type) {
        is TdApi.InlineKeyboardButtonTypeUrl -> type.url
        is TdApi.InlineKeyboardButtonTypeLoginUrl -> type.url
        else -> null
    }

    /** The public @username of a source channel, from the configured reference or, for ids, from TDLib. */
    private suspend fun usernameOf(session: TdAccountSession, chatId: Long, ref: String): String {
        if (isSavedMessagesRef(ref)) return ""
        val typed = ref.trim().replace(TME_PREFIX, "").removePrefix("@").trim('/')
        if (typed.isNotEmpty() && typed.toLongOrNull() == null) return typed
        val chat = session.sendRequest(TdApi.GetChat(chatId)) as? TdApi.Chat ?: return ""
        val type = chat.type as? TdApi.ChatTypeSupergroup ?: return ""
        val group = session.sendRequest(TdApi.GetSupergroup(type.supergroupId)) as? TdApi.Supergroup ?: return ""
        return group.usernames?.activeUsernames?.firstOrNull().orEmpty()
    }

    // ---- state ----------------------------------------------------------------------------------

    private fun loadState(file: File): ForwarderState = runCatching {
        if (file.exists()) json.decodeFromString(ForwarderState.serializer(), file.readText()) else ForwarderState()
    }.getOrDefault(ForwarderState())

    private fun saveState(file: File, state: ForwarderState) {
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(ForwarderState.serializer(), state))
            if (!tmp.renameTo(file)) file.writeText(tmp.readText())
        }
    }

    companion object {
        const val ALBUM_IDLE_MS = 2_500L
        const val CATCH_UP_MAX = 2_000
        const val MAX_HISTORY_PAGES = 3_000
        const val RETRY_FAILED_EVERY_MS = 5 * 60_000L
        private val TME_PREFIX = Regex("^(?:https?:)?(?://)?t\\.me/", RegexOption.IGNORE_CASE)
    }
}
