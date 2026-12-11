package com.infinity.dailygroupmessenger.ui

import android.app.Application
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.model.AccountConfig
import com.infinity.dailygroupmessenger.model.AccountState
import com.infinity.dailygroupmessenger.model.BotConfig
import com.infinity.dailygroupmessenger.model.AppConfig
import com.infinity.dailygroupmessenger.model.LogEntry
import com.infinity.dailygroupmessenger.receiver.DailyAlarmReceiver
import com.infinity.dailygroupmessenger.scheduler.AlarmScheduler
import com.infinity.dailygroupmessenger.service.SendWorkerService
import com.infinity.dailygroupmessenger.tdlib.AccountLocks
import com.infinity.dailygroupmessenger.tdlib.AuthStep
import com.infinity.dailygroupmessenger.tdlib.TdAccountSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

data class LoginDialogState(
    val account: AccountConfig,
    val step: AuthStep = AuthStep.Connecting,
    val errorText: String? = null
)

data class ScheduleSettings(
    val apiId: Int,
    val apiHash: String,
    val windowStart: String,
    val windowEnd: String,
    val message: String,
    val groupsText: String,
    val shuffleGroups: Boolean,
    val minDelaySec: Int,
    val maxDelaySec: Int,
    val dailyBotToken: String
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val store = ConfigStore(application)
    private val scheduler = AlarmScheduler(application)

    private val _config = MutableStateFlow(store.loadConfig())
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private val _states = MutableStateFlow(store.loadStates())
    val states: StateFlow<Map<String, AccountState>> = _states.asStateFlow()

    private val _logs = MutableStateFlow(store.loadLogs())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _exactAlarmsGranted = MutableStateFlow(scheduler.canScheduleExactAlarms())
    val exactAlarmsGranted: StateFlow<Boolean> = _exactAlarmsGranted.asStateFlow()

    private val _batteryUnrestricted = MutableStateFlow(checkBatteryUnrestricted())
    val batteryUnrestricted: StateFlow<Boolean> = _batteryUnrestricted.asStateFlow()

    private val _loginDialog = MutableStateFlow<LoginDialogState?>(null)
    val loginDialog: StateFlow<LoginDialogState?> = _loginDialog.asStateFlow()

    @Volatile
    private var activeLoginSession: TdAccountSession? = null
    private var loginJob: Job? = null

    private fun checkBatteryUnrestricted(): Boolean {
        val pm = getApplication<Application>().getSystemService(PowerManager::class.java)
        return pm.isIgnoringBatteryOptimizations(getApplication<Application>().packageName)
    }

    fun refresh() {
        _config.value = store.loadConfig()
        _states.value = store.loadStates()
        _logs.value = store.loadLogs()
        val prevExact = _exactAlarmsGranted.value
        val nowExact = scheduler.canScheduleExactAlarms()
        _exactAlarmsGranted.value = nowExact
        _batteryUnrestricted.value = checkBatteryUnrestricted()
        if (!prevExact && nowExact) {
            // Permission just granted in system settings: swap alarm-clock fallbacks for exact alarms.
            scheduler.scheduleAll(forceRepick = false)
            _states.value = store.loadStates()
        }
    }

    fun setPaused(paused: Boolean) {
        store.updateConfig { it.copy(paused = paused) }
        store.appendLog("System", if (paused) "All schedules paused." else "Schedules resumed.")
        scheduler.scheduleAll(forceRepick = false)
        refresh()
    }

    fun saveSettingsAndReschedule(settings: ScheduleSettings) {
        val groups = settings.groupsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val minD = settings.minDelaySec.coerceAtLeast(0)
        val maxD = settings.maxDelaySec.coerceAtLeast(minD)
        val token = settings.dailyBotToken.trim()
        store.updateConfig {
            val bots = when {
                it.bots.isEmpty() && token.isBlank() -> it.bots
                it.bots.isEmpty() -> listOf(
                    BotConfig(
                        name = "Daily Bot",
                        token = token,
                        chatIds = groups,
                        message = settings.message,
                        windowStart = settings.windowStart.trim(),
                        windowEnd = settings.windowEnd.trim(),
                        shuffleChats = settings.shuffleGroups,
                        minDelayBetweenChatsSec = minD,
                        maxDelayBetweenChatsSec = maxD
                    )
                )
                else -> it.bots.mapIndexed { index, bot ->
                    if (index == 0) bot.copy(
                        token = token,
                        chatIds = groups,
                        message = settings.message,
                        windowStart = settings.windowStart.trim(),
                        windowEnd = settings.windowEnd.trim(),
                        shuffleChats = settings.shuffleGroups,
                        minDelayBetweenChatsSec = minD,
                        maxDelayBetweenChatsSec = maxD
                    ) else bot
                }
            }
            it.copy(
                defaultApiId = settings.apiId,
                defaultApiHash = settings.apiHash.trim(),
                windowStart = settings.windowStart.trim(),
                windowEnd = settings.windowEnd.trim(),
                message = settings.message,
                groups = groups,
                shuffleGroups = settings.shuffleGroups,
                minDelayBetweenGroupsSec = minD,
                maxDelayBetweenGroupsSec = maxD,
                bots = bots
            )
        }
        scheduler.scheduleAll(forceRepick = true)
        refresh()
    }

    fun addAccount(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        val newAcc = AccountConfig(name = clean)
        store.updateConfig { it.copy(accounts = it.accounts + newAcc) }
        refresh()
    }

    /** Applies only the editable fields to the LATEST stored account (login state is never overwritten). */
    fun updateAccount(edited: AccountConfig) {
        store.updateConfig { cfg ->
            cfg.copy(accounts = cfg.accounts.map {
                if (it.id == edited.id) {
                    it.copy(
                        name = edited.name,
                        apiId = edited.apiId,
                        apiHash = edited.apiHash,
                        windowStartOverride = edited.windowStartOverride,
                        windowEndOverride = edited.windowEndOverride,
                        messageOverride = edited.messageOverride,
                        groupsOverride = edited.groupsOverride,
                        shuffleGroupsOverride = edited.shuffleGroupsOverride
                    )
                } else it
            })
        }
        scheduler.scheduleNextForAccount(edited.id)
        refresh()
    }

    fun toggleAccount(accountId: String, enabled: Boolean) {
        store.updateConfig { cfg ->
            cfg.copy(accounts = cfg.accounts.map {
                if (it.id == accountId) it.copy(enabled = enabled) else it
            })
        }
        scheduler.scheduleAll(forceRepick = false)
        refresh()
    }

    /** Removes the account right away, then logs the session out of Telegram and wipes its files. */
    fun deleteAccount(accountId: String) {
        val cfg = store.loadConfig()
        val acc = cfg.accounts.firstOrNull { it.id == accountId } ?: return
        val apiId = if (acc.apiId != 0) acc.apiId else cfg.defaultApiId
        val apiHash = acc.apiHash.ifBlank { cfg.defaultApiHash }

        scheduler.cancelForAccount(accountId)
        store.updateConfig { c -> c.copy(accounts = c.accounts.filterNot { it.id == accountId }) }
        store.removeState(accountId)
        refresh()

        bgScope.launch {
            AccountLocks.requestYield(accountId)
            try {
                AccountLocks.of(accountId).withLock {
                if (acc.authorized && apiId != 0 && apiHash.isNotBlank()) {
                    val session = TdAccountSession(
                        baseDir = store.tdlibDirFor(accountId),
                        apiId = apiId,
                        apiHash = apiHash,
                        dbEncryptionKey = store.getOrCreateDbKey(accountId, acc.name)
                    )
                    try {
                        session.start()
                        if (session.waitUntilReady()) {
                            session.logOut()
                            store.appendLog(acc.name, "Session logged out of Telegram.")
                        }
                    } catch (e: Exception) {
                        store.appendLog(acc.name, "Logout failed: ${e.message}", "WARN")
                    } finally {
                        withContext(NonCancellable) { runCatching { session.close() } }
                    }
                }
                store.wipeSessionFiles(accountId)
                }
            } finally {
                AccountLocks.releaseYield(accountId)
            }
        }
    }

    fun exportConfigJson(): String = store.exportConfigJson(redactSecrets = true)

    fun importConfigJson(raw: String): Boolean {
        val outcome = store.importConfigJson(raw).getOrNull() ?: return false
        for (removedId in outcome.removedAccountIds) {
            scheduler.cancelForAccount(removedId)
            store.removeState(removedId)
            bgScope.launch {
                AccountLocks.requestYield(removedId)
                try {
                    AccountLocks.of(removedId).withLock { store.wipeSessionFiles(removedId) }
                } finally {
                    AccountLocks.releaseYield(removedId)
                }
            }
        }
        scheduler.scheduleAll(forceRepick = false)
        refresh()
        return true
    }

    fun startLogin(account: AccountConfig) {
        val cfg = store.loadConfig()
        val acc = cfg.accounts.firstOrNull { it.id == account.id } ?: return
        val apiId = if (acc.apiId != 0) acc.apiId else cfg.defaultApiId
        val apiHash = acc.apiHash.ifBlank { cfg.defaultApiHash }
        if (apiId == 0 || apiHash.isBlank()) {
            store.appendLog(acc.name, "Set API ID & API Hash in Schedule tab or Account overrides first.", "ERROR")
            refresh()
            return
        }

        val previous = loginJob
        previous?.cancel()
        _loginDialog.value = LoginDialogState(account = acc, step = AuthStep.Connecting)
        val owner = Any()
        val mutex = AccountLocks.of(acc.id)

        loginJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            if (!acquireLoginLock(acc, mutex, owner)) return@launch
            runAccountLogin(acc, apiId, apiHash, owner, mutex)
        }
    }

    private suspend fun acquireLoginLock(account: AccountConfig, mutex: Mutex, owner: Any): Boolean {
        // Never open a second TDLib client on the same directory while a scheduled run is active.
        AccountLocks.requestYield(account.id)
        return try {
            val deadline = System.currentTimeMillis() + LOGIN_LOCK_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                if (mutex.tryLock(owner)) return true
                delay(LOGIN_LOCK_POLL_MS)
            }
            _loginDialog.value = _loginDialog.value?.copy(
                step = AuthStep.Error("This account is busy (a send is running). Try again in a minute.")
            )
            false
        } finally {
            AccountLocks.releaseYield(account.id)
        }
    }

    private suspend fun runAccountLogin(
        account: AccountConfig,
        apiId: Int,
        apiHash: String,
        owner: Any,
        mutex: Mutex
    ) {
        var session: TdAccountSession? = null
        try {
            if (account.authorized) resetExistingSession(account, apiId, apiHash, onSession = { session = it })
            val fresh = createLoginSession(account, apiId, apiHash)
            session = fresh
            activeLoginSession = fresh
            fresh.start()

            val ready = fresh.authStep
                .onEach { step -> _loginDialog.value = _loginDialog.value?.copy(step = step, errorText = null) }
                .first { it is AuthStep.Ready } as AuthStep.Ready
            completeLogin(account, ready.displayName)
            fresh.close()
            session = null
            activeLoginSession = null
            scheduler.scheduleNextForAccount(account.id)
            refresh()
            _loginDialog.value = null
        } finally {
            withContext(NonCancellable) {
                runCatching { session?.close() }
                activeLoginSession = null
                if (mutex.holdsLock(owner)) mutex.unlock(owner)
            }
        }
    }

    private suspend fun resetExistingSession(
        account: AccountConfig,
        apiId: Int,
        apiHash: String,
        onSession: (TdAccountSession?) -> Unit
    ) {
        val old = createLoginSession(account, apiId, apiHash)
        onSession(old)
        old.start()
        if (old.waitUntilReady()) old.logOut()
        old.close()
        onSession(null)
        store.wipeSessionFiles(account.id)
        store.updateConfig { config ->
            config.copy(accounts = config.accounts.map {
                if (it.id == account.id) it.copy(authorized = false, displayUser = "") else it
            })
        }
        scheduler.scheduleNextForAccount(account.id)
        refresh()
    }

    private fun createLoginSession(account: AccountConfig, apiId: Int, apiHash: String) = TdAccountSession(
        baseDir = store.tdlibDirFor(account.id),
        apiId = apiId,
        apiHash = apiHash,
        dbEncryptionKey = store.getOrCreateDbKey(account.id, account.name)
    )

    private fun completeLogin(account: AccountConfig, displayName: String) {
        store.updateConfig { config ->
            config.copy(accounts = config.accounts.map {
                if (it.id == account.id) it.copy(authorized = true, displayUser = displayName) else it
            })
        }
        store.appendLog(account.name, "Logged in as $displayName")
    }

    fun submitPhone(phone: String) {
        val session = activeLoginSession ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val err = session.submitPhone(phone)
            if (err != null) _loginDialog.value = _loginDialog.value?.copy(errorText = err)
        }
    }

    fun submitCode(code: String) {
        val session = activeLoginSession ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val err = session.submitCode(code)
            if (err != null) _loginDialog.value = _loginDialog.value?.copy(errorText = err)
        }
    }

    fun submitPassword(password: String) {
        val session = activeLoginSession ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val err = session.submitPassword(password)
            if (err != null) _loginDialog.value = _loginDialog.value?.copy(errorText = err)
        }
    }

    /** Cancels the login coroutine; its `finally` closes the TDLib client and releases the account lock. */
    fun closeLoginDialog() {
        loginJob?.cancel()
        loginJob = null
        _loginDialog.value = null
    }

    fun runNow(accountId: String) {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, SendWorkerService::class.java).apply {
            putExtra(DailyAlarmReceiver.EXTRA_ACCOUNT_ID, accountId)
            putExtra(DailyAlarmReceiver.EXTRA_RUN_DAY, LocalDate.now().toString())
            putExtra(DailyAlarmReceiver.EXTRA_MANUAL, true)
        }
        ContextCompat.startForegroundService(ctx, intent)
    }

    fun clearLogs() {
        store.clearLogs()
        refresh()
    }

    private companion object {
        const val LOGIN_LOCK_WAIT_MS = 45_000L
        const val LOGIN_LOCK_POLL_MS = 500L
        /** Outlives the ViewModel so logout/cleanup finishes even if the screen is closed. */
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
