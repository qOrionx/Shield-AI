package ru.avtoshield.vpn

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.content.ContextCompat
import ru.avtoshield.vpn.vpn.AvtoShieldVpnService
import ru.avtoshield.vpn.ui.AppsScreen
import ru.avtoshield.vpn.ui.HomeScreen
import ru.avtoshield.vpn.ui.MainViewModel
import ru.avtoshield.vpn.ui.ServersScreen
import ru.avtoshield.vpn.ui.SettingsLogScreen
import ru.avtoshield.vpn.ui.theme.AvtoShieldTheme
import ru.avtoshield.vpn.ui.theme.Ground
import ru.avtoshield.vpn.vpn.BackgroundWork

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    private fun takeShared(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND) return
        intent.getStringExtra(android.content.Intent.EXTRA_TEXT)?.let(vm::offer)
        intent.action = android.content.Intent.ACTION_MAIN // do not offer the same again after a rotation
        intent.removeExtra(android.content.Intent.EXTRA_TEXT)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.action != android.content.Intent.ACTION_SEND) (application as AvtoShieldApp).updates.opened()
        takeShared(intent)
    }

    override fun onStart() {
        super.onStart()
        // It was on and has ended by itself: nobody has to press the button again.
        ru.avtoshield.vpn.vpn.Guard.revive(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        takeShared(intent)
        if (savedInstanceState == null) (application as AvtoShieldApp).updates.opened()

        setContent {
            val settings by vm.settings.collectAsState()
            AvtoShieldTheme(settings.theme) {
                ru.avtoshield.vpn.ui.OfferDialog(vm)
                ru.avtoshield.vpn.ui.InviteDialog(vm)
                ru.avtoshield.vpn.ui.UpdateDialog((application as AvtoShieldApp).updates)
                var tab by rememberSaveable { mutableIntStateOf(0) }
                var page by rememberSaveable { mutableStateOf("") }
                val addSubscription = { page = ru.avtoshield.vpn.ui.ADD_SUBSCRIPTION; tab = 3 }

                val vpnPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        vm.startVpn()
                    }
                }

                val notifPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { /* no-op */ }

                val oemAppsPermission = "com.android.permission.GET_INSTALLED_APPS"

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        val hasOemPerm = try {
                            packageManager.getPermissionInfo(oemAppsPermission, 0)
                            true
                        } catch (_: Exception) {
                            false
                        }
                        if (hasOemPerm &&
                            ContextCompat.checkSelfPermission(this@MainActivity, oemAppsPermission) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notifPermissionLauncher.launch(oemAppsPermission)
                        }
                    }
                }

                val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
                val running by vm.vpnRunning.collectAsState()
                // Asked when the VPN works for the first time: then it is clear what for.
                LaunchedEffect(running) {
                    if (!running) return@LaunchedEffect
                    kotlinx.coroutines.delay(2_500)
                    if (BackgroundWork.shouldAsk(this@MainActivity)) {
                        runCatching { backgroundLauncher.launch(BackgroundWork.request(this@MainActivity)) }
                    }
                }

                val requestToggleVpn: () -> Unit = {
                    if (vm.vpnRunning.value) {
                        vm.stopVpn()
                    } else {
                        val prep = AvtoShieldVpnService.consent(this@MainActivity)
                        if (prep != null) {
                            vpnPermissionLauncher.launch(prep)
                        } else {
                            vm.startVpn()
                        }
                    }
                }

                val tabs = listOf(
                    "Главная" to Icons.Rounded.Home,
                    "Приложения" to Icons.Rounded.Apps,
                    "Серверы" to Icons.Rounded.Dns,
                    "Настройки" to Icons.Rounded.Settings
                )

                Scaffold(
                    // While the news are told, a screen reader reads only them.
                    modifier = if (ru.avtoshield.vpn.ui.stories.HomeFace.away) Modifier.clearAndSetSemantics { } else Modifier,
                    containerColor = Ground,
                    bottomBar = {
                        ru.avtoshield.vpn.ui.NavigationDock(tabs, tab) { page = ""; tab = it }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        when (tab) {
                            0 -> HomeScreen(
                                vm = vm,
                                onToggleVpn = requestToggleVpn,
                                onOpenSubscriptions = { if (vm.subscriptions.value.isEmpty()) addSubscription() else tab = 3 },
                                onOpenApps = { tab = 1 }
                            )
                            1 -> AppsScreen(vm = vm)
                            2 -> ServersScreen(vm = vm, onOpenSubscriptions = addSubscription)
                            3 -> SettingsLogScreen(vm = vm, page = page) { page = it }
                        }
                    }
                }
                ru.avtoshield.vpn.ui.stories.NewsStories(vm, (application as AvtoShieldApp).updates)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as AvtoShieldApp).brain.retryEmptySubscriptions()
        vm.refreshInstalledApps()
        (application as AvtoShieldApp).updates.run { check(); goOn() }
    }
}
