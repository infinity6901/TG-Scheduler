package com.infinity.dailygroupmessenger.bot.runtime

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.model.NativeModuleType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import java.io.File
import java.nio.file.Files

/**
 * Verifies [BotManager]'s orchestration (start / stop / stopAll / termination handling) against
 * fake runners, without needing a real Android [android.content.Context] or the network.
 */
class BotManagerLifecycleTest {

    private val root: File = Files.createTempDirectory("tg-bot-test").toFile()
    private val defaultFactory = BotManager.runnerFactory
    private val defaultBackoff = BotManager.backoffFactory
    private val fakes = mutableMapOf<String, FakeRunner>()

    @After
    fun tearDown() = runBlocking {
        fakes.clear()
        BotManager.runnerFactory = defaultFactory
        BotManager.backoffFactory = defaultBackoff
        BotManager.stopAll()
        var i = 0
        while (i < 40 && BotManager.runningCount.value > 0) {
            delay(50)
            i++
        }
    }

    private fun workDir(id: String): File = File(root, id).apply { mkdirs() }

    private fun nativeBot(id: String = "native-1") = BotConfig(
        id = id,
        name = "Native Bot",
        engine = BotEngineType.KOTLIN_NATIVE,
        enabled = true,
        autoRestartOnCrash = false,
        nativeModule = NativeModuleType.JOIN_APPROVER,
        botToken = "123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw"
    )

    private fun pythonBot(id: String = "python-1") = BotConfig(
        id = id,
        name = "Python Bot",
        engine = BotEngineType.PYTHON_SCRIPT,
        enabled = true,
        pythonScriptFileName = "script.py"
    )

    private fun installFakes() {
        BotManager.runnerFactory = { bot -> fakes.getOrPut(bot.id) { FakeRunner(bot.id) } }
    }

    private fun fakeOf(id: String) = fakes.getOrPut(id) { FakeRunner(id) }

    private fun waitFor(maxMs: Long = 3000, intervalMs: Long = 50, block: () -> Boolean) {
        val deadline = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < deadline) {
            if (block()) return
            Thread.sleep(intervalMs)
        }
        throw AssertionError("condition not met within ${maxMs}ms")
    }

    @Test
    fun `started native bot reaches RUNNING and stop removes it`() = runBlocking {
        installFakes()
        val bot = nativeBot()
        assertTrue(BotManager.start(bot, workDir(bot.id)))
        assertTrue(BotManager.isRunning(bot.id))
        waitFor { BotManager.stateFor(bot.id)?.status == BotStatus.RUNNING }
        val state = BotManager.stateFor(bot.id)!!
        assertEquals(BotStatus.RUNNING, state.status)
        assertNotNull(state.startedAtEpochMs)
        assertEquals(1, fakeOf(bot.id).startCount)

        BotManager.stop(bot.id)
        assertFalse(BotManager.isRunning(bot.id))
        assertNull(BotManager.stateFor(bot.id))
        waitFor { fakeOf(bot.id).stopCount == 1 }
        assertEquals(1, fakeOf(bot.id).stopCount)
    }

    @Test
    fun `stopAll stops every running bot`() = runBlocking {
        installFakes()
        val bots = listOf(nativeBot("a"), nativeBot("b"), pythonBot("p"))
        bots.forEach { BotManager.start(it, workDir(it.id)) }
        assertEquals(3, BotManager.runningCount.value)

        BotManager.stopAll()
        assertEquals(0, BotManager.runningCount.value)
        bots.forEach { bot ->
            assertFalse(BotManager.isRunning(bot.id))
            assertNull(BotManager.stateFor(bot.id))
            waitFor { fakeOf(bot.id).stopCount == 1 }
            assertEquals(1, fakeOf(bot.id).stopCount)
        }
    }

    @Test
    fun `duplicate start is a no-op and does not create a second runner`() = runBlocking {
        installFakes()
        val bot = nativeBot()
        assertTrue(BotManager.start(bot, workDir(bot.id)))
        assertTrue(BotManager.start(bot, workDir(bot.id))) // idempotent
        assertEquals(1, BotManager.runningCount.value)
        waitFor { fakeOf(bot.id).startCount == 1 }
        assertEquals(1, fakeOf(bot.id).startCount)
        BotManager.stop(bot.id)
    }

    @Test
    fun `disabled bot is not started`() = runBlocking {
        installFakes()
        val bot = nativeBot().copy(enabled = false)
        assertFalse(BotManager.start(bot, workDir(bot.id)))
        assertFalse(BotManager.isRunning(bot.id))
        assertEquals(0, fakeOf(bot.id).startCount)
    }

    @Test
    fun `native bot without a token cannot start`() = runBlocking {
        installFakes()
        val bot = nativeBot().copy(botToken = "")
        assertFalse(BotManager.start(bot, workDir(bot.id)))
        assertFalse(BotManager.isRunning(bot.id))
    }

    @Test
    fun `python bot without a script cannot start`() = runBlocking {
        installFakes()
        val bot = pythonBot().copy(pythonScriptFileName = null)
        assertFalse(BotManager.start(bot, workDir(bot.id)))
        assertFalse(BotManager.isRunning(bot.id))
    }

    @Test
    fun `self-terminated bot without auto-restart is removed and not restarted`() = runBlocking {
        installFakes()
        val bot = nativeBot().copy(autoRestartOnCrash = false)
        val fake = fakeOf(bot.id)
        fake.selfTerminate = true
        assertTrue(BotManager.start(bot, workDir(bot.id)))
        waitFor { fake.startCount == 1 }
        // The fake self-terminates almost immediately after reaching RUNNING.
        waitFor { !BotManager.isRunning(bot.id) }
        assertNull(BotManager.stateFor(bot.id))
        assertEquals(1, fake.startCount)
    }

    private fun backoffOf(vararg delaysMs: Long) {
        BotManager.backoffFactory = { CrashBackoff(delaysMs = delaysMs) }
    }

    @Test
    fun `crash loop halts after five restarts instead of restarting forever`() = runBlocking {
        installFakes()
        backoffOf(10, 10, 10, 10, 10)
        val bot = nativeBot().copy(autoRestartOnCrash = true)
        val fake = fakeOf(bot.id)
        fake.selfTerminate = true
        assertTrue(BotManager.start(bot, workDir(bot.id)))
        waitFor(5_000) { fake.startCount == 6 } // first start + 5 restarts
        Thread.sleep(300)
        assertEquals(6, fake.startCount)
        assertFalse(BotManager.isRunning(bot.id))
        assertEquals(0, BotManager.runningCount.value)
        assertEquals(BotStatus.ERROR, BotManager.stateFor(bot.id)?.status)
    }

    @Test
    fun `bot waiting to restart still counts as running so the host service stays alive`() = runBlocking {
        installFakes()
        backoffOf(600)
        val bot = nativeBot().copy(autoRestartOnCrash = true)
        val fake = fakeOf(bot.id)
        fake.selfTerminate = true
        BotManager.start(bot, workDir(bot.id))
        waitFor { fake.startCount == 1 && !BotManager.isRunning(bot.id) }
        assertEquals(1, BotManager.runningCount.value)
        assertEquals(BotStatus.RECONNECTING, BotManager.stateFor(bot.id)?.status)
        waitFor(3_000) { fake.startCount == 2 }
    }

    @Test
    fun `fatal error is never auto-restarted`() = runBlocking {
        installFakes()
        backoffOf(10)
        val bot = nativeBot().copy(autoRestartOnCrash = true)
        val fake = fakeOf(bot.id)
        fake.selfTerminate = true
        fake.fatal = true
        BotManager.start(bot, workDir(bot.id))
        waitFor { fake.startCount == 1 && !BotManager.isRunning(bot.id) }
        Thread.sleep(300)
        assertEquals(1, fake.startCount)
        assertEquals(0, BotManager.runningCount.value)
        assertEquals(BotStatus.ERROR, BotManager.stateFor(bot.id)?.status)
    }

    @Test
    fun `stopping during the restart delay cancels the restart`() = runBlocking {
        installFakes()
        backoffOf(400)
        val bot = nativeBot().copy(autoRestartOnCrash = true)
        val fake = fakeOf(bot.id)
        fake.selfTerminate = true
        BotManager.start(bot, workDir(bot.id))
        waitFor { fake.startCount == 1 && !BotManager.isRunning(bot.id) }
        BotManager.stop(bot.id)
        Thread.sleep(700)
        assertEquals(1, fake.startCount)
        assertEquals(0, BotManager.runningCount.value)
        assertNull(BotManager.stateFor(bot.id))
    }

    @Test
    fun `notifyNetworkAvailable wakes every runner`() = runBlocking {
        installFakes()
        val bot = nativeBot()
        BotManager.start(bot, workDir(bot.id))
        waitFor { fakeOf(bot.id).startCount == 1 }
        BotManager.notifyNetworkAvailable()
        assertEquals(1, fakeOf(bot.id).networkAvailableCount)
        BotManager.stop(bot.id)
    }

    private class FakeRunner(
        override val botId: String,
        var failStart: Boolean = false,
        var selfTerminate: Boolean = false,
        var fatal: Boolean = false
    ) : BotRunner {
        private val _status = MutableStateFlow(BotRunState(botId = botId))
        override val status: StateFlow<BotRunState> = _status.asStateFlow()
        var startCount = 0
        var stopCount = 0
        var networkAvailableCount = 0
        override var onTerminated: (() -> Unit)? = null

        override suspend fun start(
            context: android.content.Context?,
            config: BotConfig,
            workDir: File,
            onLog: (String, String) -> Unit
        ) {
            startCount++
            if (failStart) throw IllegalArgumentException("start failed")
            delay(30)
            _status.value = _status.value.copy(status = BotStatus.RUNNING, startedAtEpochMs = System.currentTimeMillis())
            if (selfTerminate) {
                if (fatal) {
                    _status.value = _status.value.copy(status = BotStatus.ERROR, lastError = "Unauthorized", fatal = true)
                }
                onTerminated?.invoke()
            }
        }

        override suspend fun stop(timeoutMs: Long) {
            stopCount++
            _status.value = _status.value.copy(status = BotStatus.STOPPED)
        }

        override fun onNetworkAvailable() {
            networkAvailableCount++
        }
    }
}
