package ru.avtoshield.vpn.vpn

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** Samsung, Xiaomi and others stop applications to save the battery; a VPN then disappears without a word. */
internal object BackgroundWork {
    private fun prefs(context: Context) = context.getSharedPreferences("service", Context.MODE_PRIVATE)

    fun allowed(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /** The system asks in its own window, one tap is enough. */
    @SuppressLint("BatteryLife")
    fun request(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))

    /** True once: whoever refuses is not asked again, the settings keep the button. */
    fun shouldAsk(context: Context): Boolean {
        if (allowed(context) || prefs(context).getBoolean("askedBackground", false)) return false
        prefs(context).edit().putBoolean("askedBackground", true).apply()
        return true
    }
}
