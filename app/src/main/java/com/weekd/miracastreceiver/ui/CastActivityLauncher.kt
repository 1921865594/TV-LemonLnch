package com.weekd.miracastreceiver.ui

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.weekd.miracastreceiver.castplus.CastPlusReceiver
import com.weekd.miracastreceiver.util.AppLog
import java.util.concurrent.atomic.AtomicInteger

/**
 * All receiver protocols share PlayerActivity. Protocol adapters still own their
 * transport/decoder, while PlayerActivity provides the common playback surface,
 * controls, lifecycle and exit behavior.
 */
object CastActivityLauncher {
    private val requestCodes = AtomicInteger(41_000)

    @JvmStatic
    fun launch(context: Context, intent: Intent, reason: String): Boolean {
        val requestedClass = intent.component?.className
        val isPlayerRequest = intent.hasExtra(CastPlusReceiver.TOKEN) ||
            requestedClass == PlayerActivity::class.java.name

        val launchIntent = Intent(intent).apply {
            if (isPlayerRequest) setClass(context, PlayerActivity::class.java)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        AppLog.i("Cast UI route: reason=%s, target=%s", reason,
            if (isPlayerRequest) PlayerActivity::class.java.simpleName else requestedClass)

        try {
            context.startActivity(launchIntent)
            AppLog.i("Cast UI Activity started directly: %s", reason)
            return true
        } catch (e: Exception) {
            AppLog.w(e, "Direct Cast UI launch failed: %s", reason)
        }

        // Android 14+ fallback for firmware enforcing background-Activity-launch opt-in.
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    requestCodes.incrementAndGet(),
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val options = ActivityOptions.makeBasic().apply {
                    if (Build.VERSION.SDK_INT >= 36) {
                        setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                        )
                    } else {
                        setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    }
                }
                pendingIntent.send(context, 0, null, null, null, null, options.toBundle())
                AppLog.i("Cast UI PendingIntent fallback sent: %s", reason)
                return true
            } catch (e: Exception) {
                AppLog.w(e, "Cast UI PendingIntent fallback failed: %s", reason)
            }
        }
        return false
    }
}
