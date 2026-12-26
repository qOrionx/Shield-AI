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

        /** The VPN was on when the process ended. */
        fun wasOn(context: Context): Boolean = prefs(context).getBoolean("on", false)

        /** The request to show before the start, null when nothing has to be asked: the root mode is not a VPN for Android. */
        fun consent(context: Context): Intent? =
            if ((context.applicationContext as AvtoShieldApp).brain.settings.value.transparentMode) null
            else VpnService.prepare(context)

        const val ACTION_NOT_LOADING = "ru.avtoshield.vpn.NOT_LOADING"
        private const val CHANNEL_ID = "avtoshield_vpn_channel"
        private const val NOTIF_ID = 1001
        private const val TUN_IPV4 = "10.111.0.1"
        private const val TUN_DNS_V4 = "10.111.0.2" // the same address is known to the core (stack.go)
        /** Connections end inside the core, so packets may be large: six times fewer of them to handle. */
        private const val TUN_MTU = 9000
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var destroyed = false
    @Volatile private var shownText = ""
    private val refreshQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var rootTunnel: RootTunnel? = null
    @Volatile private var otherVpnCallback: ConnectivityManager.NetworkCallback? = null
    private var monitorJob: Job? = null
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

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        app.brain.setAwake(getSystemService(android.os.PowerManager::class.java).isInteractive)
        registerReceiver(screen, android.content.IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs(this).edit().putBoolean("on", false).apply()
                scope.launch(serial) { shutdown(); stopSelf(startId) }
                return START_NOT_STICKY
            }
            ACTION_NOT_LOADING -> {
                if (app.brain.vpnRunning.value) app.brain.reportAppNotLoading()
                else stopSelf(startId)
            }
            else -> {
                shownText = ""
                prefs(this).edit().putBoolean("on", true).apply()
                val notif = buildNotification("Подключение…")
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
                    } catch (_: Exception) {
                        app.brain.log("ERROR", "Подключение не удалось. Проверьте разрешение VPN и состояние сети.")
                        shutdown(VpnState.ERROR)
                        stopSelf(startId)
                    }
                }
            }
        }
        return START_STICKY
    }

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
                    app.brain.log("INFO", "Включён другой VPN: два сразу мешают друг другу, поэтому «Щит AI» выключается")
                    stopSelf()
                }
            }
        }
        otherVpnCallback = cb
        runCatching { connectivityManager.registerNetworkCallback(req, cb) }
    }

    private fun openAndroidVpn(): ParcelFileDescriptor {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(TUN_MTU)
            .addAddress(TUN_IPV4, 30)
            .addDnsServer(TUN_DNS_V4)
            .addRoute("0.0.0.0", 0)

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
        app.brain.persist()
        stopForeground(STOP_FOREGROUND_REMOVE)
        setState(end)
    }

    override fun onDestroy() {
        destroyed = true
        runCatching { unregisterReceiver(screen) }
        scope.launch(serial) {
            if (tunInterface != null) shutdown()
            scope.cancel()
        }
        super.onDestroy()
    }

    override fun onRevoke() {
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
        val mode = app.brain.networkMode.value
        val modeText = if (mode == NetworkMode.WHITELIST) "Белый список" else "Обычный режим"
        val netLabel = app.brain.networkLabel.value
        val text = "${app.brain.connection.state.value.title(app.brain.hasServers)} · $netLabel · $modeText"
        if (text == shownText) return // the system reports signal changes all the time
        shownText = text
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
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
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_not_loading), notLoadingIntent).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.action_stop), stopIntent).build())
            .build()
    }
}
