package com.weekd.miracastreceiver.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/** Schedules a best-effort 5-hour cleanup without keeping another service alive. */
object LogCleanupScheduler {
    const val ACTION_CLEAN_LOGS = "com.lemonlnch.action.CLEAN_RUNTIME_LOGS"
    private const val REQUEST_CODE = 0x4C4F47
    private const val INTERVAL_MS = 5L * 60L * 60L * 1000L

    @JvmStatic
    fun scheduleNext(context: Context) {
        if (!AppLog.isRecordingEnabled(context)) return
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, LogCleanupReceiver::class.java).setAction(ACTION_CLEAN_LOGS)
        val immutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag
        val pendingIntent = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        val triggerAt = SystemClock.elapsedRealtime() + INTERVAL_MS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        } else {
            alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        }
        AppLog.i("Scheduled next runtime-log cleanup in 5 hours")
    }

    @JvmStatic
    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, LogCleanupReceiver::class.java).setAction(ACTION_CLEAN_LOGS)
        val immutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent, PendingIntent.FLAG_NO_CREATE or immutableFlag
        ) ?: return
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }
}

/** Runs in a lightweight process so the main launcher process is not required to stay alive. */
class LogCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != LogCleanupScheduler.ACTION_CLEAN_LOGS) return
        if (!AppLog.isRecordingEnabled(context)) {
            LogCleanupScheduler.cancel(context)
            return
        }
        val pendingResult = goAsync()
        Thread({
            try {
                AppLog.clearOldLogs(context, "five-hour scheduled cleanup")
                LogCleanupScheduler.scheduleNext(context)
                AppLog.i("Five-hour runtime-log cleanup alarm handled")
                AppLog.flushBlocking(4_000L)
            } catch (error: Throwable) {
                AppLog.e(error, "Five-hour runtime-log cleanup failed")
                AppLog.flushBlocking(2_000L)
            } finally {
                pendingResult.finish()
            }
        }, "tvlemonch-log-cleanup").start()
    }
}
