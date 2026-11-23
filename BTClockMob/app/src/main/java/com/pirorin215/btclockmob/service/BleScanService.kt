package com.pirorin215.btclockmob.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.pirorin215.blecore.AndroidBleScannerPort
import com.pirorin215.blecore.BleScanController
import com.pirorin215.btclockmob.BleScanServiceManager
import com.pirorin215.btclockmob.MainActivity
import com.pirorin215.btclockmob.R
import com.pirorin215.btclockmob.bondedBikeClockDeviceNames
import com.pirorin215.permissioncore.PermissionGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BleScanService : Service() {

    companion object {
        const val NOTIFICATION_ID = 1
        private const val BONDED_RESOLVE_RETRY_MS = 10_000L
    }

    private val TAG = "BleScanService"
    private val CHANNEL_ID = "BleScanServiceChannel"

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var bondedResolveRetryJob: Job? = null

    private lateinit var bluetoothManager: BluetoothManager
    private var bluetoothAdapter: BluetoothAdapter? = null

    @Volatile
    private var acceptedNames: Set<String> = emptySet()

    private val scanSettings = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
        .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
        .setMatchMode(ScanSettings.MATCH_MODE_STICKY)
        .build()

    private lateinit var scanController: BleScanController

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                when (state) {
                    BluetoothAdapter.STATE_OFF -> {
                        Log.d(TAG, "Bluetooth turned OFF - stopping scan")
                        bondedResolveRetryJob?.cancel()
                        scanController.stopScan()
                    }
                    BluetoothAdapter.STATE_ON -> {
                        Log.d(TAG, "Bluetooth turned ON - starting scan")
                        requestScanWithBondedCheck()
                    }
                }
            }
        }
    }

    private fun buildScanFilters(names: List<String>): List<ScanFilter> =
        names.filter { it.isNotBlank() }
            .map { ScanFilter.Builder().setDeviceName(it).build() }

    private fun isTargetResult(result: ScanResult): Boolean {
        val name = BleScanController.resolveDeviceName(result) ?: return false
        return name in acceptedNames
    }

    private fun requestScanWithBondedCheck() {
        bondedResolveRetryJob?.cancel()
        val names = bondedBikeClockDeviceNames(this)
        if (names.isEmpty()) {
            Log.w(TAG, "No bonded BikeClock device found yet. Retrying in ${BONDED_RESOLVE_RETRY_MS}ms.")
            scanController.stopScan()
            bondedResolveRetryJob = serviceScope.launch {
                delay(BONDED_RESOLVE_RETRY_MS)
                requestScanWithBondedCheck()
            }
            return
        }
        acceptedNames = names.toSet()
        scanController.startScan()
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "BleScanService onCreate")
        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        createNotificationChannel()

        scanController = BleScanController(
            scope = serviceScope,
            scannerPort = AndroidBleScannerPort(
                adapterProvider = { bluetoothAdapter },
                tag = TAG,
            ),
            filtersProvider = {
                val names = bondedBikeClockDeviceNames(this).also {
                    acceptedNames = it.toSet()
                }
                buildScanFilters(names)
            },
            settingsProvider = { scanSettings },
            deviceMatcher = { isTargetResult(it) },
            onDeviceFound = { result ->
                val name = BleScanController.resolveDeviceName(result) ?: "(unknown)"
                Log.d(TAG, "Target device '$name' found! RSSI: ${result.rssi}dBm. Signaling connect.")
                serviceScope.launch {
                    BleScanServiceManager.emitDeviceFound(result.device, result.rssi)
                }
            },
            onScanningStateChanged = { scanning ->
                BleScanServiceManager.isScanRunning = scanning
            },
            stopOnMatch = true,
            tag = TAG,
        )

        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        registerReceiver(bluetoothStateReceiver, filter)

        serviceScope.launch {
            BleScanServiceManager.restartScanFlow.collect {
                Log.d(TAG, "Received restart scan signal. Restarting BLE scan.")
                requestScanWithBondedCheck()
            }
        }

        serviceScope.launch {
            BleScanServiceManager.stopScanFlow.collect {
                Log.d(TAG, "Received stop scan signal. Stopping BLE scan.")
                bondedResolveRetryJob?.cancel()
                scanController.stopScan()
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "BleScanService onStartCommand")

        if (!PermissionGuard.startBleForegroundOrStop(
                this,
                NOTIFICATION_ID,
                buildNotification().build()
            )
        ) {
            return START_NOT_STICKY
        }

        requestScanWithBondedCheck()
        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "BleScanService onDestroy")
        bondedResolveRetryJob?.cancel()
        if (::scanController.isInitialized) {
            scanController.stopScan()
        }
        BleScanServiceManager.isScanRunning = false
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "BluetoothStateReceiver was not registered")
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "BLE Scan Service Channel",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun buildNotification(): NotificationCompat.Builder {
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            action = "SHOW_UI"
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("BTClockMob")
            .setContentText("バックグラウンドでBLEデバイスをスキャン中...")
            .setSmallIcon(R.drawable.ic_notification_alert)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(true)
    }
}
