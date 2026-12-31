package ru.avtoshield.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import android.content.ComponentName
import android.service.quicksettings.TileService
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.MainActivity
import ru.avtoshield.vpn.R
import ru.avtoshield.vpn.engine.GoCoreNative
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.TelemetryEvent
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

class AvtoShieldVpnService : VpnService(), GoCoreNative.HostCallbacks {

    companion object {
        private val serial = Dispatchers.IO.limitedParallelism(1)
        const val ACTION_START = "ru.avtoshield.vpn.START"
        const val ACTION_STOP = "ru.avtoshield.vpn.STOP"
        private fun prefs(context: Context) = context.getSharedPreferences("service", Context.MODE_PRIVATE)

        /** The service exists in this process, whatever its state. */
        @Volatile var alive = false
            private set

        /** The VPN was on when the process ended. */
        fun wasOn(context: Context): Boolean = prefs(context).getBoolean("on", false)

        /** Whether the VPN may be started without questions. Unlike [consent] it can be asked at any time. */
        fun agreed(context: Context): Boolean =
            (context.applicationContext as AvtoShieldApp).brain.settings.value.transparentMode ||
                prefs(context).let { it.getBoolean("agreed", it.contains("on")) }

        /**
         * The request to show before the start, null when nothing has to be asked: the root mode is not a VPN for Android.
         * Only for the start itself: the question alone already turns off the VPN of another application.
         */
        fun consent(context: Context): Intent? =
            if ((context.applicationContext as AvtoShieldApp).brain.settings.value.transparentMode) null
            else VpnService.prepare(context)

        /**
         * Turns the tunnel off for the moment of an update: Android 16 may leave the network of a VPN broken until a
         * reboot when its application is replaced while the tunnel is up. [BootReceiver] of the new version turns it on.
         */
        suspend fun pauseForUpdate(context: Context) {
            val brain = (context.applicationContext as AvtoShieldApp).brain
            if (!brain.vpnRunning.value || brain.settings.value.transparentMode) return
            context.startService(Intent(context, AvtoShieldVpnService::class.java).setAction(ACTION_PAUSE))
            kotlinx.coroutines.withTimeoutOrNull(5_000) { brain.vpnRunning.first { !it } }
            delay(700)
        }

        /** The update was refused or has failed. */
        fun resume(context: Context) {
            if (!wasOn(context) || (context.applicationContext as AvtoShieldApp).brain.vpnRunning.value) return
            runCatching { context.startForegroundService(Intent(context, AvtoShieldVpnService::class.java).setAction(ACTION_START)) }
        }

        private const val ACTION_PAUSE = "ru.avtoshield.vpn.PAUSE"
        private const val PAUSE_LIMIT_MS = 60_000L
        const val ACTION_NOT_LOADING = "ru.avtoshield.vpn.NOT_LOADING"
        private const val SPEED_MS = 3_000L
        const val CHANNEL_ID = "avtoshield_vpn_channel"
        private const val NOTIF_ID = 1001
        private const val RESTART_LIMIT_MS = 45_000L
        private const val TUN_IPV4 = "10.111.0.1"
        private const val TUN_DNS_V4 = "10.111.0.2" // the same address is known to the core (stack.go)
        /** Connections end inside the core, so packets may be large: six times fewer of them to handle. */
        private const val TUN_MTU = 9000
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var destroyed = false
    @Volatile private var shownText = ""
    @Volatile private var speedText = "↓ 0 Мбит/с   ↑ 0 Мбит/с"
    private val refreshQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var rootTunnel: RootTunnel? = null
    @Volatile private var otherVpnCallback: ConnectivityManager.NetworkCallback? = null
    private var monitorJob: Job? = null
    private val watch = TunnelWatch()
    private val restarting = java.util.concurrent.atomic.AtomicBoolean(false)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val uidPkgCache = ConcurrentHashMap<Int, String>()

    private val app: AvtoShieldApp get() = application as AvtoShieldApp
    private val connectivityManager: ConnectivityManager
        get() = getSystemService(ConnectivityManager::class.java)

    /** With the screen off nothing is kept alive for its own sake. */
    private val screen = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            app.brain.setAwake(intent.action == Intent.ACTION_SCREEN_ON)
        }
    }

    /** A new app gets its route at once, not when somebody opens Shield. */
    private val packages = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            scope.launch(Dispatchers.IO) { app.refreshInstalledApps() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        createNotificationChannel()
        Guard.lastCrash(this)?.let { app.brain.log("ERROR", "Приложение падало, VPN включён снова: ${it.lineSequence().take(3).joinToString(" ")}") }
        app.brain.setAwake(getSystemService(android.os.PowerManager::class.java).isInteractive)
        registerReceiver(screen, android.content.IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        registerReceiver(packages, android.content.IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs(this).edit().putBoolean("on", false).apply()
                app.reports.note("выключен", "VPN выключили кнопкой")
                Guard.disarm(this)
                scope.launch(serial) { shutdown(); stopSelf(startId) }
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> scope.launch(serial) {
                if (tunInterface == null) { if (!wasOn(this@AvtoShieldVpnService)) stopSelf(startId); return@launch }
                app.brain.log("INFO", "Пауза VPN на время обновления")
                app.reports.note("обновление", "Пауза VPN на время обновления")
                closeTunnel()
                setState(VpnState.STARTING)
                updateNotification()
                scope.launch {
                    // The update did not come: nobody has to notice that the VPN was off.
                    delay(PAUSE_LIMIT_MS)
                    if (tunInterface == null && wasOn(this@AvtoShieldVpnService)) resume(this@AvtoShieldVpnService)
                }
            }
            ACTION_NOT_LOADING -> {
                if (app.brain.vpnRunning.value) app.brain.reportAppNotLoading()
                else stopSelf(startId)
            }
            else -> {
                shownText = ""
                prefs(this).edit().putBoolean("on", true).apply()
                Guard.disarm(this)
                Guard.arm(this)
                val notif = buildNotification("Подключение…", "Ничего нажимать не нужно")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else startForeground(NOTIF_ID, notif)
                scope.launch(serial) {
                    if (destroyed) return@launch
                    if (tunInterface != null) { updateNotification(); return@launch }
                    setState(VpnState.STARTING)
                    try {
                        check(!app.brain.storageUnavailable)
                        startVpn()
                    } catch (e: Exception) {
                        app.reports.note("ошибка", "VPN не включился: " + place(e), problem = true)
                        app.brain.log("ERROR", "Подключение не удалось. Проверьте разрешение VPN и состояние сети.")
                        shutdown(VpnState.ERROR)
                        stopSelf(startId)
                    }
                }
            }
        }
        return START_STICKY
    }

    /** Where it happened, without the message: it may name an address. */
    private fun place(e: Throwable) = generateSequence(e) { it.cause }.take(3)
        .joinToString("") { c -> "\n" + c.javaClass.name + c.stackTrace.take(8).joinToString("") { "\n  at $it" } }

    private fun setState(value: VpnState) {
        app.brain.connection.set(value)
        TileService.requestListeningState(this, ComponentName(this, AvtoShieldTileService::class.java))
    }

    private fun startVpn() {
        val goCore = app.goCore
        check(goCore.isAvailable)
        // Register installed packages with the Brain for UI and seed rules.
        scope.launch {
            app.refreshInstalledApps()
        }

        val netInfo = inspectActiveNetwork()

        val root = if (!app.brain.settings.value.transparentMode) null else try {
            RootTunnel.open(this, TUN_MTU)
        } catch (e: Exception) {
            app.brain.log("ERROR", "Прозрачный режим не включился (${e.message}), включаю обычный VPN")
            app.reports.note("ошибка", "Прозрачный режим не включился: " + place(e), problem = true)
            check(prepare(this) == null)
            null
        }
        rootTunnel = root
        // Android turns the previous VPN off only for a VPN of its own; in transparent mode it is asked for that.
        if (root != null) runCatching { prepare(this) }
        val pfd = root?.tun ?: openAndroidVpn()
        tunInterface = pfd
        goCore.registerCallbacks(this)
        goCore.startEngine().getOrThrow()
        app.brain.onNetworkChanged(netInfo.id, netInfo.label, netInfo.dns, netInfo.hasGlobalIpv6, operatorOf(netInfo))
        val cfg = app.brain.settings.value
        goCore.startTun(
            tunFd = pfd.fd, mtu = TUN_MTU, localDns = netInfo.dns ?: cfg.localDns,
            remoteDns = cfg.remoteDns, networkId = netInfo.id, mode = app.brain.networkMode.value,
            defaultVpnKey = app.brain.prepareDefaultServer(), splitDns = cfg.splitDnsEnabled,
            hasIpv6 = netInfo.hasGlobalIpv6, rootMode = root != null, ownHosts = app.brain.ownHosts(),
            quic = cfg.quicEnabled
        ).getOrThrow()
        root?.start()
        if (destroyed) return
        app.brain.setVpnRunning(true)
        setState(if (netInfo.id == "net:unknown") VpnState.RECOVERING else VpnState.ONLINE)
        app.brain.log("INFO", if (root != null) "VPN включён, прозрачный режим" else "VPN включён")
        app.reports.note("включён", if (root != null) "VPN включён, прозрачный режим" else "VPN включён")
        updateNotification()
        registerNetworkWatcher()
        if (root != null) watchOtherVpn()
        startBackgroundMonitor()
    }

    /**
     * Android does not know about the transparent mode and lets another VPN start beside it. Each would then
     * send the connections of the other through itself, and nothing loads. The one turned on last stays.
     */
    private fun watchOtherVpn() {
        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val callback = this
                scope.launch(serial) {
                    // The VPN that was on before us needs a moment to disappear.
                    delay(1_500)
                    if (otherVpnCallback !== callback || destroyed) return@launch
                    if (connectivityManager.getNetworkCapabilities(network) == null) return@launch
                    app.reports.note("выключен", "Включён другой VPN, поэтому Щит выключился", problem = true)
                    app.brain.log("INFO", "Включён другой VPN: два сразу мешают друг другу, поэтому «Щит AI» выключается")
                    stopSelf()
                }
            }
        }
        otherVpnCallback = cb
        runCatching { connectivityManager.registerNetworkCallback(req, cb) }
    }

    private fun openAndroidVpn(): ParcelFileDescriptor {
        // Takes the place of another VPN; the widget and the tile start the service without asking.
        val agreed = prepare(this) == null
        prefs(this).edit().putBoolean("agreed", agreed).apply()
        check(agreed)
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(TUN_MTU)
            .addAddress(TUN_IPV4, 30)
            .addDnsServer(TUN_DNS_V4)
            .addRoute("0.0.0.0", 0)
            // Otherwise Android takes home Wi-Fi for a paid network and holds downloads, backups and updates of all applications.
            .setMetered(false)

        // Keep both address families inside the policy engine across Wi-Fi/cellular handoffs.
        builder.addAddress("fd00:111::1", 126)
        builder.addRoute("::", 0)

        // Exclude ourselves so outbound Xray/DPI/probe sockets never loop back into TUN.
        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        return checkNotNull(builder.establish())
    }

    private fun shutdown(end: VpnState = VpnState.OFF) {
        closeTunnel()
        app.brain.persist()
        stopForeground(STOP_FOREGROUND_REMOVE)
        setState(end)
    }

    private fun closeTunnel() {
        monitorJob?.cancel()
        monitorJob = null
        unregisterNetworkWatcher()
        otherVpnCallback?.let { cb -> runCatching { connectivityManager.unregisterNetworkCallback(cb) } }
        otherVpnCallback = null
        app.brain.setVpnRunning(false)
        app.sharing.stop()
        app.goCore.stopTun()
        app.goCore.stopEngine()
        app.goCore.detach(this)
        // The rules go first, so that applications return to the usual network at once.
        rootTunnel?.close()
        rootTunnel = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        uidPkgCache.clear()
    }

    /** Does what a person would do: turns the VPN off and on. A core that hangs even then is ended with the process. */
    private fun restart(reason: String, limitMs: Long = RESTART_LIMIT_MS) {
        if (!restarting.compareAndSet(false, true)) return
        watch.restarted(android.os.SystemClock.elapsedRealtime())
        app.brain.log("SWITCH", "$reason, перезапускаю VPN")
        app.reports.note("завис", "$reason, VPN перезапускается сам", problem = true)
        app.brain.persist()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        scope.launch {
            delay(limitMs)
            if (!done.get() && wasOn(this@AvtoShieldVpnService)) Guard.endProcess(this@AvtoShieldVpnService)
        }
        scope.launch(serial) {
            try {
                if (destroyed || tunInterface == null) return@launch
                closeTunnel()
                for (pause in longArrayOf(500, 3_000, 8_000)) {
                    setState(VpnState.STARTING)
                    delay(pause)
                    if (destroyed || tunInterface != null || !wasOn(this@AvtoShieldVpnService)) return@launch
                    if (runCatching { startVpn() }.isSuccess) return@launch
                    closeTunnel()
                }
                app.brain.log("ERROR", "Перезапуск не удался")
                app.reports.note("ошибка", "Перезапуск не удался, VPN выключен", problem = true)
                shutdown(VpnState.ERROR)
                stopSelf()
            } finally {
                done.set(true)
                restarting.set(false)
            }
        }
    }

    /** Whether the network itself works. This application stays outside the tunnel, so it asks past it. */
    private fun networkWorks(): Boolean = app.brain.settings.value.ruProbeUrls.take(3).any { url ->
        runCatching {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                c.connectTimeout = 4_000; c.readTimeout = 4_000; c.instanceFollowRedirects = false
                c.responseCode in 200..499
            } finally { c.disconnect() }
        }.getOrDefault(false)
    }

    /** What applications have sent into the tunnel and got from it, in packets. Negative where Android does not tell. */
    private fun tunnelPackets(): Pair<Long, Long> {
        if (rootTunnel != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return -1L to -1L
        @Suppress("DEPRECATION")
        val name = connectivityManager.allNetworks.firstNotNullOfOrNull { n ->
            connectivityManager.getNetworkCapabilities(n)?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
                ?.let { connectivityManager.getLinkProperties(n)?.interfaceName }
        } ?: return -1L to -1L
        return android.net.TrafficStats.getTxPackets(name) to android.net.TrafficStats.getRxPackets(name)
    }

    private suspend fun watchTunnel() {
        val power = getSystemService(android.os.PowerManager::class.java)
        watch.forget()
        var network = app.brain.networkId.value
        var asked: kotlinx.coroutines.Deferred<Pair<Long, Long>>? = null
        while (true) {
            delay(TunnelWatch.LOOK_MS)
            val current = app.brain.networkId.value
            if (!power.isInteractive || current == "net:unknown" || current != network) {
                network = current
                watch.forget()
                continue
            }
            // The core answers at once, or it hangs.
            val answer = asked?.takeIf { !it.isCompleted } ?: scope.async { app.goCore.traffic() }.also { asked = it }
            val bytes = kotlinx.coroutines.withTimeoutOrNull(10_000) { answer.await() }
            val now = android.os.SystemClock.elapsedRealtime()
            if (bytes == null) {
                // Its process ends anyway, there is no reason to wait long.
                if (watch.mayRestart(now)) return restart("Ядро не отвечает", limitMs = 8_000L)
                continue
            }
            val (packetsOut, packetsIn) = tunnelPackets()
            if (watch.look(now, packetsOut, packetsIn, bytes.second, bytes.first) && networkWorks()) {
                return restart("Связь через VPN зависла")
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        alive = false
        runCatching { unregisterReceiver(screen) }
        runCatching { unregisterReceiver(packages) }
        scope.launch(serial) {
            if (tunInterface != null) shutdown()
            scope.cancel()
        }
        super.onDestroy()
    }

    override fun onRevoke() {
        app.reports.note("выключен", "VPN забрал другой VPN или выключили в настройках телефона", problem = true)
        // Another VPN was turned on, or this one was turned off in the settings of Android: not to come back by itself.
        prefs(this).edit().putBoolean("on", false).apply()
        Guard.disarm(this)
        stopSelf()
    }

    // ---- GoCoreNative.HostCallbacks ----

    override fun protectFd(fd: Int): Boolean {
        // The root helper lets our own sockets past the interface by UID.
        if (rootTunnel != null) return true
        return try {
            protect(fd)
        } catch (_: Exception) {
            false
        }
    }

    override fun resolveApp(proto: Int, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int): String {
        return try {
            rootTunnel?.let { root ->
                val uid = root.owner(proto, srcIp, srcPort, dstIp, dstPort)
                return if (uid <= 0) "" else packageOf(uid)
            }
            val osProto = if (proto == 17) OsConstants.IPPROTO_UDP else OsConstants.IPPROTO_TCP
            val uid = connectivityManager.getConnectionOwnerUid(
                osProto,
                InetSocketAddress(srcIp, srcPort),
                InetSocketAddress(dstIp, dstPort)
            )
            if (uid <= 0) return ""
            packageOf(uid)
        } catch (_: Exception) {
            ""
        }
    }

    private fun packageOf(uid: Int): String = uidPkgCache.getOrPut(uid) {
        packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty()
    }

    override fun selectRoute(pkg: String, domain: String, dstIp: String, dstPort: Int, proto: String): RouteDecision {
        return app.brain.selectRouteForFlow(pkg, domain, dstIp, dstPort, proto)
    }

    override fun onTelemetry(events: List<TelemetryEvent>) {
        app.brain.onTelemetryBatch(events)
    }

    // ---- Network monitoring & periodic WL / subscription check ----

    private fun registerNetworkWatcher() {
        unregisterNetworkWatcher()
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            private fun changed(lost: Network? = null) {
                val callback = this
                scope.launch(serial) {
                    if (networkCallback === callback && !destroyed) refreshActiveNetwork(lost)
                }
            }
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed(network)
            // Comes with every change of signal strength: once in two seconds is enough.
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!refreshQueued.compareAndSet(false, true)) return
                scope.launch {
                    delay(2_000)
                    refreshQueued.set(false)
                    changed()
                }
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = changed()
        }
        networkCallback = cb
        try {
            connectivityManager.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkWatcher() {
        networkCallback?.let { cb ->
            try {
                connectivityManager.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
    }

    private fun startBackgroundMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            // Keeps a working server ready while the phone is in use. With the screen off only failures of real
            // traffic are watched (BrainController.noteVpnOutcome), nothing is sent on our own.
            val power = getSystemService(android.os.PowerManager::class.java)
            launch {
                while (isActive) {
                    if (power.isInteractive) app.brain.checkDefaultServer()
                    delay(30_000L)
                }
            }
            launch { watchTunnel() }
            launch { showSpeed() }
            var lastModeCheck = 0L
            var stable = 0
            var last = app.brain.networkId.value
            var refreshAt = android.os.SystemClock.elapsedRealtime() + 30_000L
            launch {
                app.sharing.info.collectLatest { info ->
                    if (info.address.isNotEmpty()) while (isActive) {
                        delay(3_000)
                        app.sharing.verify()
                    }
                }
            }
            while (isActive) {
                delay(nextCheckMs(stable))
                val current = app.brain.networkId.value
                if (current == "net:unknown") {
                    scope.launch(serial) { if (tunInterface != null) refreshActiveNetwork() }
                    stable = 0
                    continue
                }
                val mode = app.brain.networkMode.value
                val now = android.os.SystemClock.elapsedRealtime()
                if (!power.isInteractive && now - lastModeCheck < 20 * 60_000L) continue
                lastModeCheck = now
                app.brain.detectWhitelistMode()
                if (!isActive) break
                stable = if (current == last && mode == app.brain.networkMode.value) (stable + 1).coerceAtMost(3) else 0
                last = current
                updateNotification()
                app.updates.check(behind = true)
                if (android.os.SystemClock.elapsedRealtime() >= refreshAt) {
                    refreshAt = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
                    for (sub in app.brain.subscriptions.value) {
                        if (!isActive) break
                        if (sub.enabled && sub.url.isNotBlank() &&
                            // An ended subscription is looked at every hour to notice its renewal.
                            System.currentTimeMillis() - sub.lastUpdatedMs >= (if (sub.ended()) 1 else sub.autoUpdateHours) * 3600_000L
                        ) app.brain.refreshSubscription(sub.id)
                    }
                }
            }
        }
    }

    private data class NetInfo(val id: String, val label: String, val dns: String?, val hasGlobalIpv6: Boolean)

    private fun operatorOf(info: NetInfo): String = if (!info.id.startsWith("cell:")) "" else runCatching {
        getSystemService(android.telephony.TelephonyManager::class.java)
            .createForSubscriptionId(android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()).networkOperatorName
    }.getOrNull().orEmpty()

    private fun refreshActiveNetwork(excludeNetwork: Network? = null): NetInfo {
        val info = inspectActiveNetwork(excludeNetwork)
        val changed = app.brain.networkId.value != info.id
        if (changed) {
            setState(VpnState.RECOVERING)
            if (info.id != "net:unknown") scope.launch(serial) {
                delay(1200)
                if (tunInterface != null && app.brain.networkId.value == info.id) {
                    setState(VpnState.ONLINE)
                    updateNotification()
                }
            }
        }
        app.brain.onNetworkChanged(info.id, info.label, info.dns, info.hasGlobalIpv6, operatorOf(info))
        updateNotification()
        return info
    }

    private fun inspectActiveNetwork(excludeNetwork: Network? = null): NetInfo {
        val cm = connectivityManager
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks
        var bestScore = -1
        var bestInfo: NetInfo? = null
        for (n in nets) {
            if (excludeNetwork != null && n == excludeNetwork) continue
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val lp = cm.getLinkProperties(n)
            val suitable = lp?.dnsServers.orEmpty().filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
            val dns = (suitable.firstOrNull { it !is Inet6Address } ?: suitable.firstOrNull())?.hostAddress
            val hasGlobalIpv6 = lp?.linkAddresses?.any { la ->
                val a = la.address
                a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && !a.isSiteLocalAddress
            } ?: false
            var score = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 4
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                else -> 1
            }
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 10
            if (!dns.isNullOrBlank()) score += 1
            if (score > bestScore) {
                bestScore = score
                bestInfo = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetInfo("wifi:${lp?.interfaceName ?: "wlan"}", "Wi-Fi", dns, hasGlobalIpv6)
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetInfo("cell:${lp?.interfaceName ?: "rmnet"}", "Мобильная сеть", dns, hasGlobalIpv6)
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetInfo("eth:${lp?.interfaceName ?: "eth"}", "Ethernet", dns, hasGlobalIpv6)
                    else -> NetInfo("net:other", "Сеть", dns, hasGlobalIpv6)
                }
            }
        }
        return bestInfo ?: NetInfo("net:unknown", "Нет активной сети", null, false)
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.vpn_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification() {
        if (!app.brain.vpnRunning.value) return
        val state = app.brain.connection.state.value
        val online = state == VpnState.ONLINE
        val server = app.brain.activeServer.value?.takeIf { online }?.let { ru.avtoshield.vpn.widget.ServerName.land(it.label) }
        val title = listOfNotNull(state.title(app.brain.hasServers), server).joinToString(" · ")
        val text = when {
            state == VpnState.RECOVERING || state == VpnState.STARTING -> "Ничего нажимать не нужно"
            online && !app.brain.hasServers -> "Для заблокированных сайтов добавьте подписку"
            app.brain.networkMode.value == NetworkMode.WHITELIST -> "Белые списки · $speedText"
            else -> speedText
        }
        if (title + text == shownText) return // the system reports signal changes all the time
        shownText = title + text
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(title, text))
    }

    /** Only while somebody may look at it. */
    private suspend fun showSpeed() {
        val power = getSystemService(android.os.PowerManager::class.java)
        var before: Pair<Long, Long>? = null
        var at = 0L
        while (true) {
            delay(SPEED_MS)
            if (!power.isInteractive) { before = null; continue }
            val now = android.os.SystemClock.elapsedRealtime()
            val bytes = app.goCore.traffic()
            before?.let { old ->
                fun rate(from: Long, to: Long) = ru.avtoshield.vpn.ui.speed((to - from).coerceAtLeast(0) * 1000 / (now - at).coerceAtLeast(1))
                speedText = "↓ ${rate(old.first, bytes.first)}   ↑ ${rate(old.second, bytes.second)}"
                updateNotification()
            }
            before = bytes
            at = now
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AvtoShieldVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notLoadingIntent = PendingIntent.getService(
            this, 2,
            Intent(this, AvtoShieldVpnService::class.java).setAction(ACTION_NOT_LOADING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_tile)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setColor(0xFF12B38E.toInt())
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_not_loading), notLoadingIntent).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.action_stop), stopIntent).build())
            .build()
    }
}
