package com.infinity.dailygroupmessenger.tdlib

import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

sealed class AuthStep {
    data object Idle : AuthStep()
    data object Connecting : AuthStep()
    data object NeedPhone : AuthStep()
    data object NeedCode : AuthStep()
    data class NeedPassword(val hint: String) : AuthStep()
    data class Ready(val displayName: String) : AuthStep()
    data class Error(val message: String) : AuthStep()
}

/**
 * @property delivered  messages Telegram confirmed as sent (UpdateMessageSendSucceeded)
 * @property failed     groups that could not be resolved, rejected the request, or failed to send
 * @property unconfirmed queued messages with no confirmation or failure before the timeout
 */
data class SendSummary(
    val delivered: Int,
    val failed: Int,
    val unconfirmed: Int,
    val errors: List<String>
)

private class SendOutcome(val ok: Boolean, val error: String?)

private class ResolvedChat(val chatId: Long?, val error: String?)

class TdAccountSession(
    private val baseDir: File,
    private val apiId: Int,
    private val apiHash: String,
    private val dbEncryptionKey: ByteArray
) {
    @Volatile
    private var client: Client? = null
    private val _authStep = MutableStateFlow<AuthStep>(AuthStep.Idle)
    val authStep: StateFlow<AuthStep> = _authStep

    private val closedSignal = CompletableDeferred<Unit>()

    /** Receives every update this class does not handle itself (e.g. new messages). Set before [start]. */
    @Volatile
    var updateListener: ((TdApi.Object) -> Unit)? = null

    /** Completes when TDLib reports the client closed (logout, close or an unrecoverable error). */
    val closed: Boolean get() = closedSignal.isCompleted

    /** Final result per temporary message id (the id returned by SendMessage). */
    private val outcomes = ConcurrentHashMap<Long, SendOutcome>()

    fun start() {
        if (client != null) return
        _authStep.value = AuthStep.Connecting

        runCatching {
            Client.execute(TdApi.SetLogVerbosityLevel(1))
        }

        client = Client.create(
            { obj -> handleUpdate(obj) },
            { err -> _authStep.value = AuthStep.Error(err?.message ?: "TDLib update error") },
            { err -> _authStep.value = AuthStep.Error(err?.message ?: "TDLib exception") }
        )
    }

    private fun handleUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> handleAuthState(obj.authorizationState)
            is TdApi.UpdateMessageSendSucceeded -> {
                outcomes[obj.oldMessageId] = SendOutcome(true, null)
                updateListener?.invoke(obj) // forwarders count async outcomes too
            }
            is TdApi.UpdateMessageSendFailed -> {
                outcomes[obj.oldMessageId] = SendOutcome(false, obj.error.message)
                updateListener?.invoke(obj)
            }
            else -> updateListener?.invoke(obj)
        }
    }

    private fun handleAuthState(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                val params = TdApi.SetTdlibParameters().apply {
                    useTestDc = false
                    databaseDirectory = File(baseDir, "db").apply { mkdirs() }.absolutePath
                    filesDirectory = File(baseDir, "files").apply { mkdirs() }.absolutePath
                    databaseEncryptionKey = this@TdAccountSession.dbEncryptionKey
                    useFileDatabase = false
                    useChatInfoDatabase = true
                    useMessageDatabase = false
                    useSecretChats = false
                    apiId = this@TdAccountSession.apiId
                    apiHash = this@TdAccountSession.apiHash
                    systemLanguageCode = Locale.getDefault().language.ifBlank { "en" }
                    deviceModel = Build.MODEL ?: "Android"
                    systemVersion = Build.VERSION.RELEASE ?: "14"
                    applicationVersion = "1.0.0"
                }
                client?.send(params) { res ->
                    if (res is TdApi.Error) {
                        _authStep.value = AuthStep.Error("SetTdlibParameters failed: ${res.message}")
                    }
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> _authStep.value = AuthStep.NeedPhone
            is TdApi.AuthorizationStateWaitCode -> _authStep.value = AuthStep.NeedCode
            is TdApi.AuthorizationStateWaitPassword -> {
                _authStep.value = AuthStep.NeedPassword(state.passwordHint ?: "")
            }
            is TdApi.AuthorizationStateReady -> {
                client?.send(TdApi.GetMe()) { res ->
                    val label = if (res is TdApi.User) {
                        val full = listOf(res.firstName, res.lastName).filter { it.isNotBlank() }.joinToString(" ")
                        full.ifBlank { "User #${res.id}" }
                    } else {
                        "Authorized"
                    }
                    _authStep.value = AuthStep.Ready(label)
                }
            }
            is TdApi.AuthorizationStateClosed -> {
                client = null
                closedSignal.complete(Unit)
            }
            else -> Unit
        }
    }

    suspend fun sendRequest(function: TdApi.Function<*>, timeoutMs: Long = 60_000L): TdApi.Object {
        val c = client ?: return TdApi.Error(400, "TDLib client not started")
        val deferred = CompletableDeferred<TdApi.Object>()
        c.send(function) { result -> deferred.complete(result) }
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: TdApi.Error(408, "Request timed out")
    }

    suspend fun submitPhone(phone: String): String? {
        val req = TdApi.SetAuthenticationPhoneNumber().apply { phoneNumber = phone.trim() }
        val res = sendRequest(req)
        return if (res is TdApi.Error) res.message else null
    }

    suspend fun submitCode(code: String): String? {
        val res = sendRequest(TdApi.CheckAuthenticationCode(code.trim()))
        return if (res is TdApi.Error) res.message else null
    }

    suspend fun submitPassword(password: String): String? {
        val res = sendRequest(TdApi.CheckAuthenticationPassword(password))
        return if (res is TdApi.Error) res.message else null
    }

    /** True only when the stored session is authorized. Returns false on timeout or when a login is needed. */
    suspend fun waitUntilReady(timeoutMs: Long = 35_000L): Boolean {
        val step = withTimeoutOrNull(timeoutMs) {
            authStep.first {
                it is AuthStep.Ready || it is AuthStep.NeedPhone || it is AuthStep.NeedCode ||
                    it is AuthStep.NeedPassword || it is AuthStep.Error
            }
        }
        return step is AuthStep.Ready
    }

    /** True when TDLib reports that the stored session no longer exists (login required). */
    fun needsLogin(): Boolean = when (authStep.value) {
        is AuthStep.NeedPhone, is AuthStep.NeedCode, is AuthStep.NeedPassword -> true
        else -> false
    }

    private suspend fun resolveChatId(rawTarget: String): ResolvedChat {
        val trimmed = rawTarget.trim()
        if (trimmed.isEmpty()) return ResolvedChat(null, "empty entry")

        val numeric = trimmed.toLongOrNull()
        if (numeric != null) {
            return when (val res = sendRequest(TdApi.GetChat(numeric))) {
                is TdApi.Chat -> ResolvedChat(res.id, null)
                is TdApi.Error -> ResolvedChat(null, res.message)
                else -> ResolvedChat(null, "unexpected response")
            }
        }

        val username = trimmed
            .removePrefix("https://t.me/")
            .removePrefix("t.me/")
            .removePrefix("@")
            .trim('/')

        return when (val res = sendRequest(TdApi.SearchPublicChat(username))) {
            is TdApi.Chat -> ResolvedChat(res.id, null)
            is TdApi.Error -> ResolvedChat(null, res.message)
            else -> ResolvedChat(null, "unexpected response")
        }
    }

    /**
     * SendMessage only means "queued"; the real result arrives as UpdateMessageSendSucceeded/Failed.
     * This queues one message per group, then waits (up to [confirmTimeoutMs]) for every confirmation
     * before the caller closes the client, so queued messages are not dropped.
     */
    suspend fun sendToGroups(
        groups: List<String>,
        message: String,
        minDelaySec: Int,
        maxDelaySec: Int,
        confirmTimeoutMs: Long = 90_000L,
        onLog: (level: String, text: String) -> Unit
    ): SendSummary {
        var failed = 0
        val errors = mutableListOf<String>()
        val queued = LinkedHashMap<Long, String>()

        fun fail(text: String) {
            failed++
            errors.add(text)
            onLog("ERROR", text)
        }

        // Result ignored on purpose: it reports an error once all chats are already loaded.
        sendRequest(TdApi.LoadChats(TdApi.ChatListMain(), 100))

        for ((idx, rawGroup) in groups.withIndex()) {
            val resolved = resolveChatId(rawGroup)
            val chatId = resolved.chatId
            if (chatId == null) {
                fail("Could not resolve group $rawGroup: ${resolved.error}")
                continue
            }

            val content = TdApi.InputMessageText().apply {
                text = TdApi.FormattedText().apply { text = message }
            }
            val req = TdApi.SendMessage().apply {
                this.chatId = chatId
                inputMessageContent = content
            }

            when (val res = sendRequest(req)) {
                is TdApi.Message -> {
                    queued[res.id] = rawGroup
                    onLog("INFO", "Queued for $rawGroup (${idx + 1}/${groups.size})")
                }
                is TdApi.Error -> fail("Failed $rawGroup: ${res.message}")
                else -> fail("Failed $rawGroup: unexpected response")
            }

            if (idx < groups.lastIndex && maxDelaySec > 0) {
                val lo = minDelaySec.coerceAtLeast(0)
                val hi = maxDelaySec.coerceAtLeast(lo)
                delay(((lo..hi).random()) * 1000L)
            }
        }

        val deadline = System.currentTimeMillis() + confirmTimeoutMs
        while (queued.keys.any { !outcomes.containsKey(it) } && System.currentTimeMillis() < deadline) {
            delay(500L)
        }

        var delivered = 0
        var unconfirmed = 0
        for ((tempId, group) in queued) {
            val outcome = outcomes[tempId]
            when {
                outcome == null -> {
                    unconfirmed++
                    onLog("WARN", "No delivery confirmation yet for $group")
                }
                outcome.ok -> {
                    delivered++
                    onLog("INFO", "Delivered to $group")
                }
                else -> fail("Failed $group: ${outcome.error}")
            }
        }
        return SendSummary(delivered, failed, unconfirmed, errors)
    }

    /** Terminates the Telegram session (it disappears from the account's active devices) and closes TDLib. */
    suspend fun logOut() {
        if (client == null) return
        sendRequest(TdApi.LogOut(), 30_000L)
        withTimeoutOrNull(15_000L) { closedSignal.await() }
        client = null
    }

    suspend fun close() {
        if (client == null) return
        sendRequest(TdApi.Close(), 15_000L)
        withTimeoutOrNull(10_000L) { closedSignal.await() }
        client = null
    }
}
