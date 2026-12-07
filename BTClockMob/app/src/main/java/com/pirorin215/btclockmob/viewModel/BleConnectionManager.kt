package com.pirorin215.btclockmob.viewModel

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.pirorin215.btclockmob.service.BleScanService
import kotlinx.coroutines.Job
import androidx.lifecycle.viewModelScope
import com.pirorin215.btclockmob.BleScanServiceManager
import com.pirorin215.btclockmob.connectedBondedBikeClockDevices
import com.pirorin215.btclockmob.data.AppSettingsRepository
import com.pirorin215.btclockmob.data.BleRepository
import com.pirorin215.btclockmob.data.ConnectionState
import com.pirorin215.btclockmob.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

import kotlinx.coroutines.flow.MutableSharedFlow // Add this import
import com.pirorin215.btclockmob.constants.TimeConstants

@SuppressLint("MissingPermission")
class BleConnectionManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val repository: BleRepository,
    private val appSettingsRepository: AppSettingsRepository,
    private val logManager: LogManager,
    // These flows are now mutable and passed in from the ViewModel/Activity
    private val _connectionStateFlow: MutableStateFlow<ConnectionState>,
    private val _onDeviceReadyEvent: MutableSharedFlow<Unit>,
    private val _disconnectSignal: MutableSharedFlow<Unit>
) {

    val connectionState = _connectionStateFlow.asStateFlow()

    /** リンク品質RSSI(dBm)。スキャン発見時はスキャン値・接続中はリンク測定値(RSSI表示用) */
    val rssi = repository.rssi

    // --- RSSI リンク品質管理（自転車レーダー gardia_radar と同一の仕組み）---
    // 接続時: スキャン発見時のRSSIがしきい値未満なら接続をスキップして再スキャンを継続
    // 接続中: RSSIが切断しきい値未満が連続回数続いたらforceDisconnect()で切断し、
    //         Error扱いの自動再接続フローへ（近づけば強い状態で再接続される）
    private var consecutivePoorRssiCount = 0 // RSSIがしきい値を下回った連続回数

    // Bluetooth状態・ACL接続変化を監視するBroadcastReceiver
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    when (state) {
                        BluetoothAdapter.STATE_OFF -> {
                            logManager.addDebugLog("Bluetooth turned OFF - disconnecting and cleaning up")
                            // 接続状態を強制的に切断状態に設定
                            scope.launch {
                                disconnect()
                                repository.close()
                                _connectionStateFlow.value = ConnectionState.Disconnected
                            }
                        }
                        BluetoothAdapter.STATE_ON -> {
                            logManager.addDebugLog("Bluetooth turned ON - attempting reconnection")
                            userInitiatedDisconnect = false
                            // Bluetooth ON時に再接続を試みる
                            scope.launch {
                                delay(1000L) // Bluetoothが完全に有効になるのを待つ
                                restartScan(forceScan = true)
                            }
                        }
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (device != null &&
                        !userInitiatedDisconnect &&
                        device.bondState == BluetoothDevice.BOND_BONDED &&
                        device.name?.startsWith(BleScanServiceManager.DEVICE_NAME_PREFIX) == true
                    ) {
                        // OS の HID 自動接続がスキャンより先に ACL リンクを張った場合、
                        // 端末側がアドバタイズを停止するためスキャン発見を待たず GATT 接続する
                        scope.launch {
                            delay(300L)
                            connectIfReady(device, "ACL connected")
                        }
                    }
                }
            }
        }
    }

    // Flag to track if user explicitly requested disconnect (e.g. stopAppServices / BT OFF)
    @Volatile
    private var userInitiatedDisconnect = false

    // Periodic job to check BleScanService health
    private var serviceCheckJob: Job? = null

    // The internal _connectionState is removed, as we update the external _connectionStateFlow
    // private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    // val connectionState = _connectionState.asStateFlow() // No longer exposed

    init {
        // Initialize connection state to Disconnected to ensure clean state on app start
        _connectionStateFlow.value = ConnectionState.Disconnected
        logManager.addDebugLog("BleConnectionManager: Initialized with state=Disconnected")

        // Bluetooth状態・ACL接続変化を監視するBroadcastReceiverを登録
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        context.registerReceiver(bluetoothStateReceiver, filter)

        // Collect connection state from the repository
        repository.connectionState.onEach { state ->
            logManager.addDebugLog("BleConnectionManager: Repository state changed to $state")
            // Update the external flow directly
            _connectionStateFlow.value = state

            // Handle disconnection signal
            when (state) {
                is ConnectionState.Disconnected, is ConnectionState.Error -> {
                    scope.launch { _disconnectSignal.emit(Unit) }
                }
                else -> {}
            }

            when (state) {
                is ConnectionState.Connected -> {
                    logManager.addLog("Connected to device")
                    userInitiatedDisconnect = false // Reset flag on successful connection
                    consecutivePoorRssiCount = 0    // 新しいリンクで判定カウントをリセット
                    // MTU(517) 要求と Service Discovery は BleRepository (GattSession) 内で直列実行される
                    scope.launch { BleScanServiceManager.emitStopScan() }
                }
                is ConnectionState.Disconnected -> {
                    // Clean up resources
                    repository.disconnect()
                    repository.close()

                    // Reconnect if NOT user initiated (e.g., connection error)
                    if (!userInitiatedDisconnect) {
                        scope.launch {
                            delay(com.pirorin215.btclockmob.constants.TimeConstants.RECONNECT_DELAY_MS)
                            restartScan(forceScan = true)
                        }
                    }
                }
                is ConnectionState.Error -> {
                    // Ensure full disconnection and cleanup
                    repository.disconnect()
                    repository.close()

                    // 【設計意図】デバイスのディープスリープ復帰を待つため、永続的に再接続を試みる
                    // - 500ms待機: disconnect()/close()のBluetoothスタックのクリーンアップ完了を待つ（必須）
                    // - その後connect()を呼ぶが、GATT接続タイムアウト（Androidシステムレベルで約30秒）まで待機
                    // - 実質的な再試行間隔: 約30秒（高頻度リトライではない）
                    // - バッテリー消費: 許容範囲内
                    scope.launch {
                        delay(com.pirorin215.btclockmob.constants.TimeConstants.RECONNECT_DELAY_MS)
                        restartScan(forceScan = true)
                    }
                }
                is ConnectionState.Pairing -> logManager.addDebugLog("Pairing with device...")
                is ConnectionState.Paired -> logManager.addDebugLog("Device paired. Connecting...")
            }
        }.launchIn(scope)

        // Collect events from the repository
        repository.events.onEach { event ->
            when (event) {
                is com.pirorin215.btclockmob.data.BleEvent.MtuChanged -> {
                    logManager.addDebugLog("MTU changed to ${event.mtu}")
                }
                is com.pirorin215.btclockmob.data.BleEvent.Ready -> {
                    logManager.addLog("Device ready")
                    logManager.addDebugLog("BleEvent.Ready: Emitting _onDeviceReadyEvent...")
                    repository.requestHighPriorityConnection() // Request faster connection interval
                    _onDeviceReadyEvent.emit(Unit) // Emit event to the external flow
                    logManager.addDebugLog("BleEvent.Ready: _onDeviceReadyEvent emitted successfully")
                }
                is com.pirorin215.btclockmob.data.BleEvent.RssiChanged -> {
                    // 接続中のリンク品質監視（自転車レーダー gardia_radar と同一の判定）
                    checkRssiDisconnect(event.rssi)
                }
                // Characteristic changes are handled by the viewmodel that owns the operation (BleOrchestrator)
                else -> { /* Other events can be handled here if needed */ }
            }
        }.launchIn(scope)

        // Listen for devices found by the background scanning service
        scope.launch {
            BleScanServiceManager.deviceFoundFlow.collectLatest { (device, rssi) ->
                logManager.addLog("Device found: ${device.name} (RSSI: ${rssi}dBm)")
                repository.setRssi(rssi)
                // 接続を受け付けられる状態: Disconnected(通常)または Error(死リンク検知/RSSI切断後の
                // 自動再接続待ち)。forceDisconnect()はErrorのまま残すため、Errorを除外すると
                // 発見を「Already connected」と誤判定して捨て、再接続できなくなる(v1.4.3で発生)
                val state = _connectionStateFlow.value
                if (state is ConnectionState.Disconnected || state is ConnectionState.Error) {
                    // RSSI接続しきい値チェック（自転車レーダー gardia_radar と同一の仕組み）。
                    // しきい値未満は接続せず再スキャンを継続（近づいたら強い状態で接続される）
                    val connectThreshold = appSettingsRepository.getFlow(Settings.RSSI_CONNECT_THRESHOLD).first()
                    if (rssi < connectThreshold) {
                        logManager.addLog("RSSI too low for connection: ${rssi}dBm (threshold: ${connectThreshold}dBm). Skipping connection.")
                        // 接続をスキップした場合は再スキャンをトリガー（1秒後に再スキャン）
                        delay(1000)
                        BleScanServiceManager.emitRestartScan()
                        return@collectLatest
                    }

                    logManager.addDebugLog("RSSI acceptable for connection: ${rssi}dBm (threshold: ${connectThreshold}dBm)")
                    BleScanServiceManager.emitStopScan()
                    connect(device)
                } else {
                    logManager.addDebugLog("Already connected. Skipping.")
                }
            }
        }

        // Start initial BLE scan after a short delay to ensure BleScanService is ready
        // This fixes the issue where BLE auto-connection doesn't work on app startup
        scope.launch {
            delay(2000L) // Wait 2 seconds for BleScanService to be fully initialized
            logManager.addDebugLog("Starting initial BLE scan...")
            restartScan()
        }

        // Start periodic service health check (1 minute interval)
        serviceCheckJob = scope.launch {
            while (coroutineContext[Job.Key]?.isActive == true) {
                delay(com.pirorin215.btclockmob.constants.TimeConstants.SERVICE_CHECK_INTERVAL_MS)
                checkAndRestartBleScanService()
            }
        }
        logManager.addDebugLog("Service health check job started (interval: ${com.pirorin215.btclockmob.constants.TimeConstants.SERVICE_CHECK_INTERVAL_MS}ms)")
    }

    fun startScan() {
        logManager.addDebugLog("Manual scan initiated")
        // The actual scan is handled by BleScanService, triggered via UI/ViewModel.
        // This manager listens to the results via BleScanServiceManager.
    }

    fun restartScan(forceScan: Boolean = false) {
        if (!forceScan && _connectionStateFlow.value !is ConnectionState.Disconnected) {
            logManager.addDebugLog("Scan skipped: already connected")
            return
        }

        // OS レベルで既に接続中（HID 自動接続保持など）の BikeClock があれば
        // アドバタイズ停止によりスキャンで見つからないため、既存 ACL リンクへ直接 GATT 接続する。
        // 未起動機への connectGatt() ではないため 30 秒タイムアウト待ちは発生しない。
        // スキャン経由ではないため接続時 RSSI フィルタはスキップし、接続後の readRemoteRssi() に委ねる。
        if (tryConnectOsConnectedDevice()) {
            return
        }

        // OS 未接続時はスキャン発見経由で待機する（電源未投入機への 30 秒接続待ちを回避）。
        logManager.addDebugLog("Requesting scan for any bonded BikeClock")
        scope.launch {
            BleScanServiceManager.emitRestartScan()
        }
    }

    private fun tryConnectOsConnectedDevice(): Boolean {
        if (userInitiatedDisconnect) return false
        val state = _connectionStateFlow.value
        if (state !is ConnectionState.Disconnected && state !is ConnectionState.Error) {
            return false
        }
        val device = connectedBondedBikeClockDevices(context).firstOrNull() ?: return false
        scope.launch {
            connectIfReady(device, "OS-connected device")
        }
        return true
    }

    private suspend fun connectIfReady(device: BluetoothDevice, reason: String) {
        if (userInitiatedDisconnect) return
        val state = _connectionStateFlow.value
        if (state !is ConnectionState.Disconnected && state !is ConnectionState.Error) {
            return
        }
        logManager.addLog("Connecting via $reason: ${device.name} (${device.address})")
        BleScanServiceManager.emitStopScan()
        connect(device)
    }

    fun connect(device: BluetoothDevice) {
        logManager.addDebugLog("Connecting to device ${device.address}")
        repository.connect(device)
    }

    fun disconnect() {
        logManager.addDebugLog("Disconnect requested")
        userInitiatedDisconnect = true // Set flag to prevent reconnection
        consecutivePoorRssiCount = 0
        repository.disconnect()
    }

    /**
     * RSSIに基づく自動切断判定（自転車レーダー gardia_radar の checkRssiDisconnect と同一）。
     * 接続後のRSSI監視用で、切断時のしきい値（RSSI_DISCONNECT_THRESHOLD）と
     * 連続回数（RSSI_DISCONNECT_COUNT）を使用。RSSIが改善したらカウントをリセットする。
     * 切断は forceDisconnect()（Error扱い）で行い、自動再接続フローへ乗せる。
     */
    private fun checkRssiDisconnect(currentRssi: Int) {
        scope.launch {
            val enabled = appSettingsRepository.getFlow(Settings.RSSI_DISCONNECT_ENABLED).first()
            if (!enabled) {
                consecutivePoorRssiCount = 0
                return@launch
            }

            val threshold = appSettingsRepository.getFlow(Settings.RSSI_DISCONNECT_THRESHOLD).first()
            val requiredCount = appSettingsRepository.getFlow(Settings.RSSI_DISCONNECT_COUNT).first()

            if (currentRssi < threshold) {
                consecutivePoorRssiCount++
                logManager.addLog("RSSI poor: ${currentRssi}dBm (threshold: ${threshold}dBm, count: ${consecutivePoorRssiCount}/${requiredCount})")

                if (consecutivePoorRssiCount >= requiredCount) {
                    logManager.addLog("RSSI too poor for ${requiredCount} consecutive reads - disconnecting")
                    consecutivePoorRssiCount = 0
                    repository.forceDisconnect()
                }
            } else {
                // RSSIが改善した場合はカウントをリセット
                if (consecutivePoorRssiCount > 0) {
                    logManager.addDebugLog("RSSI improved: ${currentRssi}dBm. Resetting count.")
                }
                consecutivePoorRssiCount = 0
            }
        }
    }

    fun forceReconnect() {
        logManager.addLog("Force reconnect")
        userInitiatedDisconnect = false // Reset flag to allow reconnection
        consecutivePoorRssiCount = 0
        scope.launch {
            // disconnect() 経由だと userInitiatedDisconnect = true が上書きされるため、
            // 直接 repository を切断・解放して再スキャンへ進める
            repository.disconnect()
            repository.close()
            _connectionStateFlow.value = ConnectionState.Disconnected
            delay(500L) // Give a short delay for the stack to clear
            restartScan(forceScan = true)
        }
    }

    fun close() {
        serviceCheckJob?.cancel()
        serviceCheckJob = null
        repository.close()
        // BroadcastReceiverの登録解除
        try {
            context.unregisterReceiver(bluetoothStateReceiver)
        } catch (e: IllegalArgumentException) {
            logManager.addDebugLog("BluetoothStateReceiver was not registered")
        }
        logManager.addDebugLog("Connection manager closed")
    }

    /**
     * Check if BleScanService is running and restart if necessary
     * This ensures the service survives battery optimization, crashes, or system kills
     */
    @Suppress("DEPRECATION")
    private fun checkAndRestartBleScanService() {
        try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val serviceName = BleScanService::class.java.name

            // Check if service is running (API 26+ uses getRunningServices with restrictions)
            val isRunning = activityManager.getRunningServices(Integer.MAX_VALUE).any { serviceInfo ->
                serviceInfo.service.className == serviceName
            }

            if (!isRunning) {
                val state = _connectionStateFlow.value
                // ユーザー明示切断中や既に接続中は不要な BG サービス起動を行わない ([H-8])
                if (!userInitiatedDisconnect &&
                    (state is ConnectionState.Disconnected || state is ConnectionState.Error)
                ) {
                    logManager.addLog("BleScanService is not running. Restarting...", LogLevel.ERROR)
                    val serviceIntent = Intent(context, BleScanService::class.java)
                    val started = com.pirorin215.permissioncore.PermissionGuard.safeStartBleScanService(
                        context,
                        serviceIntent
                    )
                    if (started) {
                        logManager.addDebugLog("BleScanService restart command sent")
                    } else {
                        logManager.addDebugLog("BleScanService restart skipped (permissions missing or bg-start blocked)")
                    }
                }
            } else {
                // v1.4.10: サービスが生きていてもスキャンだけ停止したまま放置されると、
                // 接続はスキャン発見経由のみ(v1.4.9)なので再接続できなくなる。
                // 未接続(Disconnected/Error)かつスキャン停止なら再開を要求する。
                val state = _connectionStateFlow.value
                if (!userInitiatedDisconnect &&
                    (state is ConnectionState.Disconnected || state is ConnectionState.Error) &&
                    tryConnectOsConnectedDevice()
                ) {
                    logManager.addLog("Service health check: connected to OS-connected BikeClock")
                } else if (!BleScanServiceManager.isScanRunning &&
                    (state is ConnectionState.Disconnected || state is ConnectionState.Error)
                ) {
                    logManager.addLog("Scan stopped while disconnected - requesting scan restart")
                    restartScan(forceScan = true)
                } else {
                    logManager.addDebugLog("Service health check: BleScanService is running")
                }
            }
        } catch (e: SecurityException) {
            logManager.addDebugLog("Service check failed: Permission denied (may be normal on some Android versions)")
        } catch (e: Exception) {
            logManager.addDebugLog("Service check failed: ${e.message}")
        }
    }
}
