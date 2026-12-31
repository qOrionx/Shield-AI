package ru.avtoshield.vpn

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.launch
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

    /** Technical events for the computer of the one who helps, only after the owner of the phone has agreed. */
    val reports by lazy { ru.avtoshield.vpn.engine.Reports(this, { brain.fetchText(it) }, ::stateWords) }

    private fun stateWords(): String {
        val power = getSystemService(android.os.PowerManager::class.java)
        val battery = getSystemService(android.os.BatteryManager::class.java)
        val memory = android.app.ActivityManager.MemoryInfo().also { getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        val own = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } + android.os.Debug.getNativeHeapAllocatedSize()
        val lives = (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()) / 60_000
        fun yes(value: Boolean) = if (value) "да" else "нет"
        return brain.stateWords() + ", батарея ${battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)} %, зарядка ${yes(battery.isCharging)}" +
            ", экономия заряда ${yes(power.isPowerSaveMode)}, глубокий сон ${yes(power.isDeviceIdleMode)}, экран ${yes(power.isInteractive)}" +
            ", работа в фоне ${yes(ru.avtoshield.vpn.vpn.BackgroundWork.allowed(this))}, память Щита ${own shr 20} МБ, свободно в телефоне ${memory.availMem shr 20} МБ" +
            ", приложение живёт ${lives / 60} ч ${lives % 60} мин"
    }

    /** Watches how long the connection was away, and once an hour says that everything is well. */
    private fun startReports(scope: kotlinx.coroutines.CoroutineScope) {
        brain.report = { kind, text, problem -> reports.note(kind, text, problem) }
        reports.pastEnds()
        scope.launch {
            var lostAt = 0L
            brain.connection.state.collect { state ->
                val now = android.os.SystemClock.elapsedRealtime()
                when (state) {
                    ru.avtoshield.vpn.vpn.VpnState.RECOVERING -> if (lostAt == 0L) lostAt = now
                    ru.avtoshield.vpn.vpn.VpnState.ONLINE -> {
                        val away = (now - lostAt) / 1000
                        if (lostAt > 0 && away >= 3) reports.note("связь", "Связь вернулась через $away с", problem = away >= 30)
                        lostAt = 0L
                    }
                    else -> lostAt = 0L
                }
            }
        }
        scope.launch {
            var told = 0L
            while (true) {
                kotlinx.coroutines.delay(60_000)
                val now = android.os.SystemClock.elapsedRealtime()
                if (brain.vpnRunning.value && (told == 0L || now - told >= 60 * 60_000)) { told = now; reports.note("состояние", stateWords()) }
                reports.tick()
            }
        }
    }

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
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        ru.avtoshield.vpn.widget.WidgetUpdater.watch(this, scope)
        startReports(scope)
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
