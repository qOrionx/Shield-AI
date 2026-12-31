package ru.avtoshield.vpn

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import ru.avtoshield.vpn.brain.BrainController
import ru.avtoshield.vpn.data.JsonStore
import ru.avtoshield.vpn.engine.GoCoreNative

class AvtoShieldApp : Application() {

    lateinit var goCore: GoCoreNative
        private set

    val modem by lazy { ru.avtoshield.vpn.engine.ModemTuner() }

    val sharing by lazy { ru.avtoshield.vpn.vpn.Sharing(this, goCore) }

    lateinit var brain: BrainController
        private set

    val updates by lazy { ru.avtoshield.vpn.engine.Updates(this) { brain.fetchText(it) } }

    override fun onCreate() {
        super.onCreate()
        ru.avtoshield.vpn.vpn.Guard.catchCrashes(this)
        goCore = GoCoreNative()
        val store = JsonStore(this)
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "avtoshield-android"
        brain = BrainController(
            store = store,
            backend = goCore,
            deviceIdProvider = { deviceId }
        )
        brain.canCheckAll = {
            val power = getSystemService(android.os.PowerManager::class.java)
            val battery = getSystemService(android.os.BatteryManager::class.java)
            !getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered && !power.isPowerSaveMode &&
                (battery.isCharging || battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) > 40)
        }
        ru.avtoshield.vpn.widget.WidgetUpdater.watch(this, kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default))
    }

    /**
     * Loads installed apps for UI and routing rules.
     * Falls back to launcher-intent query when OEM privacy gates block getInstalledApplications().
     */
    fun refreshInstalledApps(): Int {
        val pm = packageManager
        val collected = linkedMapOf<String, Triple<String, String, Boolean>>()

        try {
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            for (info in list) {
                if (info.packageName == packageName) continue
                val label = try { pm.getApplicationLabel(info).toString() } catch (_: Exception) { info.packageName }
                val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                collected[info.packageName] = Triple(info.packageName, label, isSys)
            }
        } catch (e: Exception) {
            brain.log("WARN", "Не удалось прочитать список приложений (getInstalledApplications): ${e.message}")
        }

        if (collected.size < 5) {
            try {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                for (ri in resolved) {
                    val info = ri.activityInfo?.applicationInfo ?: continue
                    if (info.packageName == packageName || info.packageName in collected) continue
                    val label = try { ri.loadLabel(pm).toString() } catch (_: Exception) { info.packageName }
                    val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    collected[info.packageName] = Triple(info.packageName, label, isSys)
                }
            } catch (e: Exception) {
                brain.log("WARN", "Не удалось прочитать launcher-приложения: ${e.message}")
            }
        }

        val sorted = collected.values.sortedBy { it.second.lowercase() }
        if (sorted.isNotEmpty()) {
            brain.registerInstalledApps(sorted)
        }
        return sorted.size
    }
}
