package com.thermotile

import com.wearcommon.*
import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends the taps in [TapStore] to HA. Runs as expedited WorkManager work, not in the tile's
 * process-scoped coroutine: once the tile host has its redraw it unbinds, the process is "empty",
 * and Wear kills empty processes freely (2026-11-23: ThermoTile died that way 13 times in 3 days),
 * which could drop a tap mid-POST. WorkManager keeps the job across a kill and retries it.
 *
 * It never returns failure: the work is chained (APPEND_OR_REPLACE) and a failed link would fail
 * the taps queued behind it. A tap it gives up on is dropped with an error on the tile and a buzz.
 */
class SendWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        ThermoTileService.appContext = ctx // for the perf sink of the shared HaClient
        val perf = PerfLog.get(ctx)
        if (TapStore.pending(ctx).isEmpty) return Result.success() // an earlier link sent it
        // A burst of taps (+ + +) goes out as the last value, a moment after the last tap.
        if (runAttemptCount == 0) delay(SEND_DEBOUNCE_MS)
        val p = TapStore.pending(ctx)
        if (p.isEmpty) return Result.success()

        var sent = Pending()
        var failed = Pending()
        var error: IOException? = null
        val sendStart = System.currentTimeMillis()
        p.target?.let { t ->
            try {
                ThermoTileService.client.setNumber(BuildConfig.TARGET_ENTITY, t)
                sent = sent.copy(target = t)
            } catch (e: IOException) {
                error = e
                failed = failed.copy(target = t)
            }
        }
        p.mode?.let { m ->
            try {
                ThermoTileService.client.runScript(m.script, ORIGIN)
                ThermoTileService.modeWantedAt = System.currentTimeMillis()
                sent = sent.copy(mode = m)
            } catch (e: IOException) {
                error = error ?: e
                failed = failed.copy(mode = m)
            }
        }
        p.heater?.let { h ->
            try {
                ThermoTileService.client.setSwitch(BuildConfig.HEATER_ENTITY, h)
                ThermoTileService.heaterWantedAt = System.currentTimeMillis() // the settle window counts from here
                sent = sent.copy(heater = h)
            } catch (e: IOException) {
                error = error ?: e
                failed = failed.copy(heater = h)
            }
        }
        // After the mode (Heat / Cool / Off put the fan to Auto): a pending fan tap came after the mode tap.
        p.fan?.let { f ->
            try {
                ThermoTileService.client.runScript(Thermo.fanScript(f), ORIGIN)
                ThermoTileService.fanWantedAt = System.currentTimeMillis()
                sent = sent.copy(fan = f)
            } catch (e: IOException) {
                error = error ?: e
                failed = failed.copy(fan = f)
            }
        }
        TapStore.remove(ctx, sent)

        val e = error
        // One record per attempt that had something to send (target, mode, heater, fan together).
        perf.record("tile.send", System.currentTimeMillis() - sendStart, e == null)
        if (e == null) {
            Log.i(TAG, "sent ${p.labels()}")
            ThermoTileService.followUp(ctx)
            return Result.success()
        }
        val since = System.currentTimeMillis() - p.tappedAt
        if (Send.shouldRetry(e, since)) {
            Log.w(TAG, "send ${failed.labels()} failed (attempt $runAttemptCount, ${since / 1000}s after tap), retrying: $e")
            return Result.retry()
        }
        // Given up: say so on the tile, and buzz, since he may not be looking at it any more.
        Log.e(TAG, "gave up sending ${failed.labels()} after ${since / 1000}s: $e")
        TapStore.remove(ctx, failed)
        perf.record("tile.send.dropped", 0, true)
        if (failed.mode != null) ThermoTileService.modeWanted = null
        if (failed.heater != null) ThermoTileService.heaterWanted = null
        if (failed.fan != null) ThermoTileService.fanWanted = null
        TapStore.setError(ctx, Send.notSentLine(failed, Send.reason(e)))
        buzz(ctx)
        ThermoTileService.redraw(ctx)
        return Result.success()
    }

    companion object {
        private const val TAG = "ThermoTile"
        private const val WORK = "send"
        const val SEND_DEBOUNCE_MS = 350L

        /**
         * Queues a send of whatever is in [TapStore]. Each tap queues one, after any already
         * queued, so none is dropped; a link that finds nothing pending ends at once.
         */
        fun enqueue(ctx: Context): Operation {
            val req = OneTimeWorkRequestBuilder<SendWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build()
            return WorkManager.getInstance(ctx).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }

        @Suppress("DEPRECATION") // VibratorManager is API 31+; minSdk is 30
        private fun buzz(ctx: Context) {
            runCatching {
                ctx.getSystemService(Vibrator::class.java)
                    ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 120, 120), -1))
            }
        }
    }
}

/** Tag shown in HA's logbook and the AppDaemon log for presses from this tile. */
private const val ORIGIN = "pixel watch thermotile"
