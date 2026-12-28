package com.weekd.miracastreceiver.util

import android.content.Context

/**
 * 应用设置（用户可在主界面里改的开关）。
 *
 * 与 TV-LemonLnch 的设置共用 launcher_settings，确保开关与设备名称由
 * 启动器和后台接收服务读取同一份数据；配对信息仍保存在各协议自己的 prefs 中。
 */
object AppSettings {
    const val KEY_RECEIVER_NAME = "screen_cast_name"
    const val KEY_AIRPLAY_PORTRAIT_DISPLAY = "airplay_portrait_display"
    const val KEY_MIRACAST_BROADCAST_CHANNEL = "screen_cast_miracast_channel"
    const val MIRACAST_BROADCAST_CHANNEL_LEGACY = 1
    const val MIRACAST_BROADCAST_CHANNEL_MODERN = 2

    /**
     * Returns the user's manually selected Miracast channel when one has been saved.
     * On a fresh install, preserve the previous API-level default: Channel 1 on API 32
     * and below, Channel 2 on API 33 and above. The selected runtime remains isolated;
     * this preference only chooses which existing runtime the service creates at startup.
     */
    fun getMiracastBroadcastChannel(context: Context): Int {
        val preferred = prefs(context).getInt(KEY_MIRACAST_BROADCAST_CHANNEL, 0)
        return resolveMiracastBroadcastChannel(android.os.Build.VERSION.SDK_INT, preferred)
    }

    /** Save an explicit channel selection for the next receiver-service startup. */
    fun setMiracastBroadcastChannel(context: Context, channel: Int) {
        require(channel == MIRACAST_BROADCAST_CHANNEL_LEGACY ||
            channel == MIRACAST_BROADCAST_CHANNEL_MODERN) {
            "Unsupported Miracast channel: $channel"
        }
        prefs(context).edit().putInt(KEY_MIRACAST_BROADCAST_CHANNEL, channel).apply()
    }

    internal fun resolveMiracastBroadcastChannel(apiLevel: Int, preferredChannel: Int): Int =
        if (preferredChannel == MIRACAST_BROADCAST_CHANNEL_LEGACY ||
            preferredChannel == MIRACAST_BROADCAST_CHANNEL_MODERN) {
            preferredChannel
        } else {
            selectMiracastBroadcastChannel(apiLevel)
        }

    internal fun selectMiracastBroadcastChannel(apiLevel: Int): Int =
        if (apiLevel >= android.os.Build.VERSION_CODES.TIRAMISU) {
            MIRACAST_BROADCAST_CHANNEL_MODERN
        } else {
            MIRACAST_BROADCAST_CHANNEL_LEGACY
        }

    fun getMiracastManualRotation(context: Context): Int = prefs(context).getInt("miracast_manual_rotation", 0)
    fun isMiracastPortraitDisplay(context: Context): Boolean = prefs(context).getBoolean("miracast_portrait_display", false)

    fun setMiracastRotation(context: Context, manual: Int, effective: Int): Boolean {
        val portrait = effective % 180 != 0
        val changed = isMiracastPortraitDisplay(context) != portrait
        if (changed || getMiracastManualRotation(context) != manual) {
            prefs(context).edit().putInt("miracast_manual_rotation", manual)
                .putBoolean("miracast_portrait_display", portrait).apply()
        }
        return changed
    }

    fun getCastPlusRotation(context: Context): Int = prefs(context).getInt("castplus_rotation", 0)

    fun setCastPlusRotation(context: Context, rotation: Int) {
        require(rotation in listOf(0, 90, 180, 270))
        prefs(context).edit().putInt("castplus_rotation", rotation).apply()
    }

    fun isAirPlayPortraitDisplay(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AIRPLAY_PORTRAIT_DISPLAY, false)

    fun getAirPlayManualRotation(context: Context): Int =
        prefs(context).getInt("airplay_manual_rotation", 0)

    /** Returns true when the declaration changes orientation and requires sender renegotiation. */
    fun setAirPlayRotation(context: Context, manual: Int, effective: Int): Boolean {
        val portrait = effective % 180 != 0
        val changed = isAirPlayPortraitDisplay(context) != portrait
        if (changed || getAirPlayManualRotation(context) != manual) {
            prefs(context).edit().putBoolean(KEY_AIRPLAY_PORTRAIT_DISPLAY, portrait)
                .putInt("airplay_manual_rotation", manual).apply()
        }
        return changed
    }

    fun getReceiverName(context: Context): String =
        prefs(context).getString(KEY_RECEIVER_NAME, "") ?: ""

    /** Empty means follow the system name. All entry points share the same validation. */
    fun setReceiverName(context: Context, value: String): Boolean {
        val name = if (value.isEmpty()) "" else ReceiverName.normalize(value) ?: return false
        return prefs(context).edit().putString(KEY_RECEIVER_NAME, name).commit()
    }

    fun observe(context: Context, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)

    fun unobserve(context: Context, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    fun isCastPlusEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_CASTPLUS_ENABLED, true)
    fun setCastPlusEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CASTPLUS_ENABLED, enabled).apply()
    }

    fun isAutoRotateToFit(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_ROTATE_TO_FIT, false)

    fun setAutoRotateToFit(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_ROTATE_TO_FIT, enabled).apply()
    }

    fun isReceiverEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_RECEIVER_ENABLED, false)

    /** Seed appliance defaults without overwriting choices the owner has already made. */
    fun initializeDefaults(context: Context) {
        val p = prefs(context)
        val e = p.edit()
        if (!p.contains(KEY_AUTO_START_ON_BOOT)) e.putBoolean(KEY_AUTO_START_ON_BOOT, true)
        if (!p.contains(KEY_CASTPLUS_ENABLED)) e.putBoolean(KEY_CASTPLUS_ENABLED, true)
        if (!p.contains(KEY_RETURN_TO_APP_AFTER_CAST)) e.putBoolean(KEY_RETURN_TO_APP_AFTER_CAST, true)
        e.apply()
    }

    private const val PREFS_NAME = "launcher_settings"
    private const val KEY_AUTO_START_ON_BOOT = "screen_cast_auto_start"
    private const val KEY_CASTPLUS_ENABLED = "screen_cast_castplus"
    private const val KEY_RECEIVER_ENABLED = "screen_cast_enabled"
    private const val KEY_AUTO_ROTATE_TO_FIT = "screen_cast_auto_rotate"
    private const val KEY_LANGUAGE = "app_language"
    private const val KEY_RETURN_TO_APP_AFTER_CAST = "screen_cast_return_to_app"

    /**
     * 是否开机自动启动接收服务。
     *
     * 默认开启：这个应用装在电视上就是当常驻投屏接收器用的，
     * 每次重启电视都要手动打开一次不符合使用场景。
     */
    fun isAutoStartOnBoot(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_START_ON_BOOT, true)

    fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_START_ON_BOOT, enabled).apply()
    }

    /** TV-LemonLnch 原有语言偏好；空串表示跟随系统，映射为 BCP 47 标签。 */
    fun getLanguageTag(context: Context): String = when (prefs(context).getString(KEY_LANGUAGE, "system")) {
        "zh" -> "zh-CN"
        "en" -> "en"
        "system", null, "" -> ""
        else -> prefs(context).getString(KEY_LANGUAGE, "") ?: ""
    }

    fun setLanguageTag(context: Context, tag: String) {
        val value = when (tag) {
            "", "system" -> "system"
            "zh-CN", "zh" -> "zh"
            "en-US", "en" -> "en"
            else -> tag
        }
        prefs(context).edit().putString(KEY_LANGUAGE, value).apply()
    }

    /**
     * 投屏结束（遥控器返回键 / 手机端停止）后，是否留在本应用的设置页。
     *
     * TV-LemonLnch 集成后，默认返回本应用主页，不回到参考工程的独立首页或系统桌面。
     */
    fun isReturnToAppAfterCast(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RETURN_TO_APP_AFTER_CAST, true)

    fun setReturnToAppAfterCast(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RETURN_TO_APP_AFTER_CAST, enabled).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
