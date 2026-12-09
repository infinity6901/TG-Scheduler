package com.infinity.dailygroupmessenger.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Debug-only TDLib smoke test, triggered by `adb shell am broadcast` in the CI emulator job.
 * Logs TDLIB_SMOKE_OK when the native library loads, a synchronous request works and a client
 * receives its first authorization update; otherwise TDLIB_SMOKE_FAIL with the reason.
 */
class TdSmokeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val failure = runSmoke()
                if (failure == null) {
                    Log.i(TAG, "TDLIB_SMOKE_OK")
                } else {
                    Log.e(TAG, "TDLIB_SMOKE_FAIL: $failure")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "TDLIB_SMOKE_FAIL: ${t.javaClass.simpleName}: ${t.message}", t)
            } finally {
                pending.finish()
            }
        }.start()
    }

    /** @return null on success, otherwise the failure reason. */
    private fun runSmoke(): String? {
        val sync = Client.execute(TdApi.SetLogVerbosityLevel(1))
        if (sync !is TdApi.Ok) return "SetLogVerbosityLevel returned $sync"

        val gotFirstState = CountDownLatch(1)
        val client = Client.create(
            { obj ->
                if (obj is TdApi.UpdateAuthorizationState &&
                    obj.authorizationState is TdApi.AuthorizationStateWaitTdlibParameters
                ) {
                    gotFirstState.countDown()
                }
            },
            { e -> Log.w(TAG, "TDLib update exception", e) },
            { e -> Log.w(TAG, "TDLib exception", e) }
        )
        val ok = gotFirstState.await(20, TimeUnit.SECONDS)
        client.send(TdApi.Close()) { }
        return if (ok) null else "No authorization state update from TDLib within 20s"
    }

    private companion object {
        const val TAG = "TdSmoke"
    }
}
