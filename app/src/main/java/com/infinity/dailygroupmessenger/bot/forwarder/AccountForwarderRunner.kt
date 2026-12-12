package com.infinity.dailygroupmessenger.bot.forwarder

import android.content.Context
import com.infinity.dailygroupmessenger.bot.data.TargetList
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.runtime.BotRunner
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.tdlib.AccountLocks
import com.infinity.dailygroupmessenger.tdlib.TdAccountSession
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
class AccountForwarderRunner(override val botId: String) : BotRunner {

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
        val statePath: File
    )

    private class FatalForwarderException(message: String) : Exception(message)

    /** Source chat id -> its username, so links back to the source channel are allowed. */
    private var sourceInfo: Map<Long, FwdSource> = emptyMap()

    /** True while catching up on past posts; those use the longer backfill delay. */
    private var backfilling = false

    override suspend fun start(context: Context?, config: BotConfig, workDir: File, onLog: (String, String) -> Unit) {
        if (scope != null) return
        log = onLog
        val ctx = context ?: throw IllegalArgumentException("Android context is required")
        val cfg = runCatching { json.decodeFromString(ForwarderConfig.serializer(), config.moduleConfigJson) }
            .getOrElse { throw IllegalArgumentException("Forwarder settings are unreadable: ${it.message}") }
        require(cfg.accountId.isNotBlank()) { "Choose the account to forward with" }
        require(cfg.sources.isNotEmpty()) { "Add at least one source channel" }
        require(cfg.target.isNotBlank()) { "Set the target (e.g. your queue poster bot)" }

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

    private suspend fun runSession(ctx: Context, cfg: ForwarderConfig, statePath: File) {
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
            val targetIds = resolveTargets(session, cfg)
            if (sources.isEmpty()) throw FatalForwarderException("None of the source channels could be found (is the account a member?)")
            log("INFO", "Forwarding ${sources.size} source(s) as ${account.name}.")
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
            eventLoop(session, cfg, sources, targetIds, incoming, state, statePath)
        } finally {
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

    private suspend fun resolveChat(session: TdAccountSession, raw: String): Long? {
        val ref = raw.trim()
        if (ref.isEmpty()) return null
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
        val loop = LiveLoopContext(session, cfg, sources, targetIds, albums, statePath)
        while (currentCoroutineContext().isActive) {
            if (AccountLocks.isYieldRequested(cfg.accountId)) {
                log("INFO", "Account needed by another task; pausing the forwarder briefly.")
                _status.value = _status.value.copy(status = BotStatus.RECONNECTING)
                return
            }
            check(!session.closed) { "Telegram session closed unexpectedly" }

            val msg = withTimeoutOrNull(1_000L) { incoming.receiveCatching().getOrNull() }
            val now = System.currentTimeMillis()
            if (msg != null) state = handleLiveMessage(loop, state, msg, now)
            if (state.failed.isNotEmpty() && now - lastRetryMs >= RETRY_FAILED_EVERY_MS) {
                lastRetryMs = now
                state = retryFailed(session, cfg, targetIds, state, statePath)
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
        statePath: File
    ): ForwarderState {
        var state = initial
        for (unit in units) {
            if (unit.isEmpty()) continue
            val chatId = unit.first().chatId
            val ids = unit.map { it.id }
            if (ids.all { state.isHandled(chatId, it) }) continue
            val reason = ForwardFilter.skipReason(
                ForwardFilter.combine(unit.map { infoOf(it) }), cfg, sourceInfo[chatId] ?: FwdSource(chatId = chatId)
            )
            val sent = when {
                reason != null -> {
                    log("INFO", "Skipped post ${ids.first()}: $reason.")
                    true
                }
                cfg.dryRun -> {
                    log("INFO", "Dry run: would forward ${ids.size} message(s) starting at ${ids.first()}.")
                    true
                }
                else -> forward(session, cfg, targetIds, chatId, ids)
            }
            state = if (sent) state.markHandled(chatId, ids) else state.markFailed(chatId, ids)
            saveState(statePath, state)
            val pauseSec = if (backfilling) cfg.backfillDelaySec else cfg.forwardDelaySec
            if (reason == null && !cfg.dryRun && sent && pauseSec > 0) delay(pauseSec * 1000L)
        }
        return state
    }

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
        ids: List<Long>
    ): Boolean {
        val results = ArrayList<Boolean>(targetIds.size)
        for ((index, target) in targetIds.withIndex()) {
            results += forwardTo(session, cfg, target, chatId, ids)
            if (index < targetIds.size - 1 && cfg.forwardDelaySec > 0) delay(cfg.forwardDelaySec * 1000L)
        }
        if (results.any { it } && !results.all { it }) {
            log("WARN", "Forwarded to ${results.count { it }} of ${results.size} targets; the rest are not retried to avoid duplicates.")
        }
        return results.any { it }
    }

    private suspend fun forwardTo(
        session: TdAccountSession,
        cfg: ForwarderConfig,
        targetId: Long,
        chatId: Long,
        ids: List<Long>
    ): Boolean {
        repeat(3) { attempt ->
            val req = TdApi.ForwardMessages().apply {
                this.chatId = targetId
                this.fromChatId = chatId
                this.messageIds = ids.toLongArray()
                this.sendCopy = cfg.dropAuthor
                this.removeCaption = false
            }
            when (val res = session.sendRequest(req)) {
                is TdApi.Messages -> {
                    log("INFO", "Forwarded ${ids.size} message(s) from $chatId to $targetId.")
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
        val formatted: TdApi.FormattedText?
        when (content) {
            is TdApi.MessagePhoto -> { hasMedia = true; isPhoto = true; formatted = content.caption }
            is TdApi.MessageVideo -> { hasMedia = true; isPhoto = false; formatted = content.caption }
            is TdApi.MessageAnimation -> { hasMedia = true; isPhoto = false; formatted = content.caption }
            is TdApi.MessageAudio -> { hasMedia = true; isPhoto = false; formatted = content.caption }
            is TdApi.MessageDocument -> {
                hasMedia = true
                isPhoto = content.document.mimeType.startsWith("image/")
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
            isForward = m.forwardInfo != null
        )
    }

    private fun buttonUrl(type: TdApi.InlineKeyboardButtonType): String? = when (type) {
        is TdApi.InlineKeyboardButtonTypeUrl -> type.url
        is TdApi.InlineKeyboardButtonTypeLoginUrl -> type.url
        else -> null
    }

    /** The public @username of a source channel, from the configured reference or, for ids, from TDLib. */
    private suspend fun usernameOf(session: TdAccountSession, chatId: Long, ref: String): String {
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
        const val RETRY_FAILED_EVERY_MS = 5 * 60_000L
        private val TME_PREFIX = Regex("^(?:https?:)?(?://)?t\\.me/", RegexOption.IGNORE_CASE)
    }
}
