package com.pirorin215.btclockmob

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.pirorin215.btclockmob.service.BikeNotificationListener
import com.pirorin215.btclockmob.service.BleScanService
import com.pirorin215.btclockmob.ui.screen.MainScreen
import com.pirorin215.btclockmob.ui.theme.BTClockMobTheme
import com.pirorin215.btclockmob.viewModel.AppSettingsViewModel
import com.pirorin215.btclockmob.viewModel.MainViewModel
import com.pirorin215.permissioncore.PermissionGuard
import com.pirorin215.permissioncore.compose.BlePermissionGateHost
import org.koin.androidx.viewmodel.ext.android.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val mainViewModel: MainViewModel by viewModel()
            val appSettingsViewModel: AppSettingsViewModel by viewModel()
            val themeMode by mainViewModel.themeMode.collectAsState()
            val context = LocalContext.current

            BTClockMobTheme(themeMode = themeMode) {
                BlePermissionGateHost(
                    appName = "BTClockMob",
                    modifier = Modifier.fillMaxSize(),
                    includePostNotifications = true,
                    includeFineLocation = true,
                    promptBatteryOptimization = true,
                    promptBackgroundLocation = true,
                    notificationListenerClass = BikeNotificationListener::class.java,
                    notificationListenerReadsNotifications = true,
                    onRequiredPermissionsGranted = {
                        val serviceIntent = Intent(context, BleScanService::class.java)
                        PermissionGuard.safeStartBleScanService(context, serviceIntent)
                    },
                ) {
                    MainScreen(
                        mainViewModel = mainViewModel,
                        appSettingsViewModel = appSettingsViewModel
                    )
                }
            }
        }
    }
}
