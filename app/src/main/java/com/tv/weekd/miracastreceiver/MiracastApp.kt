package com.weekd.miracastreceiver

import android.app.Application
import android.os.Build
import timber.log.Timber
import com.weekd.miracastreceiver.util.AppLanguage
import com.weekd.miracastreceiver.util.AppLog

/** Miracast Receiver / TV-LemonLnch application bootstrap. */
class MiracastApp : Application() {

    override fun onCreate() {
        super.onCreate()

        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            packageName
        }
        val isMainProcess = processName == packageName

        // Initialize before loading native code or creating any service so errors and
        // permission/runtime state are captured from the earliest application stage.
        AppLog.initialize(this, clearOldLogsOnStartup = isMainProcess)

        // Every protocol module uses Timber. Route all priorities through the opt-in
        // file logger; when the Help-menu switch is OFF, AppLog drops the record.
        Timber.uprootAll()
        Timber.plant(object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                AppLog.logTimber(priority, tag, message, t)
            }
        })
        AppLog.i(
            "Application onCreate package=$packageName process=$processName sdk=${Build.VERSION.SDK_INT} " +
                "release=${Build.VERSION.RELEASE} target=${applicationInfo.targetSdkVersion} mainProcess=$isMainProcess"
        )
        AppLog.logPermissionSnapshot(this, "Application.onCreate")


        // Both the UI and :castplus_nearby process load this before the SDK.
        // Earlier Android versions retain the original netlink watcher.
        if (Build.VERSION.SDK_INT >= 30 && !processName.endsWith(":logcleanup")) {
            try {
                System.loadLibrary("castplus_network_compat")
                AppLog.i("Native library loaded: castplus_network_compat")
            } catch (error: Throwable) {
                // This shim only supports Huawei Cast+ network-change notifications.
                // It must never prevent the launcher, AirPlay, DLNA, Google Cast or
                // Miracast from starting when the optional native library is unavailable.
                AppLog.e(error, "Huawei Cast+ compatibility shim unavailable; other receiver protocols will continue")
            }
        }

        // Restore in-app language before creating UI or receiver services.
        AppLanguage.restore(this)
        AppLog.i("Application initialization completed process=$processName")
    }
}
