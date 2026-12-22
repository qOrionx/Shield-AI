package ru.avtoshield.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ru.avtoshield.vpn.AvtoShieldApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updated = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!updated && intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? AvtoShieldApp ?: return
        // An update kills the application: bring back the VPN that was on.
        val wanted = if (updated) AvtoShieldVpnService.wasOn(context) else app.brain.settings.value.autoStartOnBoot
        if (!wanted || AvtoShieldVpnService.consent(context) != null) return
        context.startForegroundService(
            Intent(context, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_START)
        )
    }
}
