package ru.avtoshield.vpn.vpn

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import ru.avtoshield.vpn.MainActivity
import ru.avtoshield.vpn.R
import java.io.File

/**
 * Brings back a VPN that is on, but whose process has ended. Android promises to restart the service, yet after a
 * crash it may leave it dead for good, with the notification "on" still shown. An alarm outlives the process.
 */
internal object Guard {
    private const val EVERY_MS = 60_000L
    private const val NOTIFICATION = 1002

    private fun alarm(context: Context) = PendingIntent.getBroadcast(
        context, 21, Intent(context, GuardReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Does not wake the phone: a sleeping one needs no VPN, and the alarm comes as soon as somebody takes it. */
    fun arm(context: Context, inMs: Long = EVERY_MS) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val at = SystemClock.elapsedRealtime() + inMs
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
        runCatching {
            if (exact) manager.setExact(AlarmManager.ELAPSED_REALTIME, at, alarm(context))
            else manager.set(AlarmManager.ELAPSED_REALTIME, at, alarm(context))
        }
    }

    fun disarm(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }

    /** Another VPN that works now was turned on by the user: its place is not taken. */
    fun otherVpn(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return manager.allNetworks.any {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    fun revive(context: Context) {
        if (AvtoShieldVpnService.alive || !AvtoShieldVpnService.wasOn(context)) return
        if (!AvtoShieldVpnService.agreed(context) || otherVpn(context)) return
        try {
            context.startForegroundService(
                Intent(context, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_START)
            )
        } catch (_: Exception) {
            // Android does not let it start from the background: one tap is needed.
            val open = PendingIntent.getActivity(context, 22, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            context.getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION, android.app.Notification.Builder(context, AvtoShieldVpnService.CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_shield_tile).setContentTitle("VPN остановился")
                    .setContentText("Нажмите, чтобы включить снова").setContentIntent(open).setAutoCancel(true).build()
            )
        }
    }

    /**
     * After an ordinary crash Android may not restart the service, after the end of the process it does so in a second.
     * The place of the crash is kept for the journal, without the message: it may name a site.
     */
    fun catchCrashes(context: Context) {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = generateSequence(error) { it.cause }.take(3)
                    .joinToString("\n") { e -> e.javaClass.name + e.stackTrace.take(12).joinToString("") { "\n  at $it" } }
                File(context.filesDir, "crash.txt").writeText(trace)
            }
            if (AvtoShieldVpnService.alive && AvtoShieldVpnService.wasOn(context)) {
                android.util.Log.e("ShieldAI", "crash, the VPN starts again", error)
                endProcess(context)
            } else before?.uncaughtException(thread, error)
        }
    }

    /** The process goes, the VPN comes back in a few seconds, with Android or without it. */
    fun endProcess(context: Context) {
        arm(context, 2_000L)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** What has crashed last time, told once. */
    fun lastCrash(context: Context): String? {
        val file = File(context.filesDir, "crash.txt")
        return runCatching { file.readText().takeIf { it.isNotBlank() } }.getOrNull().also { file.delete() }
    }
}

class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!AvtoShieldVpnService.wasOn(context)) return
        Guard.arm(context)
        Guard.revive(context)
    }
}
