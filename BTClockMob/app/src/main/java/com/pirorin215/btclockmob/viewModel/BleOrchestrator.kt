package com.pirorin215.btclockmob.viewModel

import android.content.Context
import android.util.Log
import com.pirorin215.btclockmob.data.BleRepository
import com.pirorin215.btclockmob.data.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import android.bluetooth.BluetoothGattCharacteristic
import com.pirorin215.btclockmob.viewModel.LocationMonitor
import com.pirorin215.btclockmob.data.AppSettingsRepository
import com.pirorin215.btclockmob.data.Settings
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import com.pirorin215.btclockmob.constants.TimeConstants

import com.pirorin215.btclockmob.viewModel.LogManager
import com.pirorin215.btclockmob.LocationTracker
import com.pirorin215.btclockmob.data.DeviceHistoryRepository
import com.pirorin215.btclockmob.data.BatteryLogRepository
import com.pirorin215.btclockmob.data.RideLogExporter
import com.pirorin215.btclockmob.data.BatteryLogEntry
import com.pirorin215.btclockmob.bluetooth.constants.BleConstants
import com.pirorin215.btclockmob.bluetooth.device.BleDeviceManager
import com.pirorin215.btclockmob.viewModel.NavigationEvent

class BleOrchestrator(
    private val scope: CoroutineScope,
    private val context: Context,
    private val repository: BleRepository,
    private val connectionStateFlow: StateFlow<ConnectionState>,
    private val onDeviceReadyEvent: SharedFlow<Unit>,
    private val locationMonitor: LocationMonitor,
    private val appSettingsRepository: AppSettingsRepository,
    private val logManager: LogManager,
    private val disconnectSignal: SharedFlow<Unit>,
    private val locationTracker: LocationTracker,
    private val deviceHistoryRepository: DeviceHistoryRepository,
    private val batteryLogRepository: BatteryLogRepository,
    private val rideLogExporter: RideLogExporter
) {
    companion object {
        const val TAG = "BleOrchestrator"

    }

    internal val _currentOperation = MutableStateFlow(BleOperation.IDLE)
    val currentOperation = _currentOperation.asStateFlow()

    /** 通知分割転送の受信バッファ上限(0=非対応)。BleRepository の状態を中継する */
    val notifyChunkMaxBytes: StateFlow<Int>
        get() = repository.notifyChunkMaxBytes

    /**
     * Primary mutex for all BLE operations
     *
     * USAGE RULES:
     * - Protects all BLE communication (commands)
     * - Shared with BleDeviceCommandManager
     * - Always use withLock { } to ensure proper release
     * - NEVER nest with other mutexes to avoid deadlocks
     *
     * DEADLOCK PREVENTION:
     * - This is the ONLY mutex for BLE operations
     */
    internal val bleMutex = Mutex()

    private val _navigationEvent = MutableSharedFlow<NavigationEvent>()
    val navigationEvent = _navigationEvent.asSharedFlow()

    // デバイスマネージャーの初期化
    internal val bleDeviceManager by lazy {
        BleDeviceManager(
            sendCommand = { command -> sendCommand(command) },
            logManager = logManager,
            _currentOperation = _currentOperation,
            bleMutex = bleMutex
        )
    }


    // Periodic time sync job for BikeClock (1 minute interval)
    private var periodicTimeSyncJob: Job? = null

    // Periodic history recording job (checks every 1 minute)
    private var periodicHistoryJob: Job? = null
    private var lastRecordedLocation: android.location.Location? = null
    private var lastRecordedTime: Long = System.currentTimeMillis()
    
    // 最後に接続が確認された地点（切断時の位置特定用）
    private var lastActiveLocation: android.location.Location? = null

    // 最後に正常に接続していたかどうかのフラグ（再接続試行中の切断イベントを無視するため）
    private var wasConnected = false

    init {
        // Monitor disconnect signal
        disconnectSignal
            .onEach {
                addDebugLog("disconnectSignal: Received - Handling disconnection, wasConnected=$wasConnected")
                addLog("BLE disconnected")
                // 切断時に定期時刻同期ジョブを停止し、進行中のコマンド待機を即時アンブロック ([M-8])
                periodicTimeSyncJob?.cancel()
                periodicTimeSyncJob = null
                bleDeviceManager.onDisconnected()
                // 停止: 定期履歴記録
                stopPeriodicHistoryRecording()
                // 保存: 切断時（直前が接続状態だった場合のみ）
                addDebugLog("disconnectSignal: Checking wasConnected flag...")
                if (wasConnected) {
                    addDebugLog("disconnectSignal: Saving disconnect history")
                    saveConnectionHistory(isDisconnection = true)
                    wasConnected = false
                    addDebugLog("disconnectSignal: Disconnect history saved, wasConnected=false")
                } else {
                    addDebugLog("disconnectSignal: Skipping disconnect history (not previously connected)")
                }
            }
            .launchIn(scope)

        onDeviceReadyEvent
            .onEach {
                addDebugLog("onDeviceReadyEvent: Received - Starting device initialization")
                addLog("Starting initial sync")
                startFullSync()
                addDebugLog("onDeviceReadyEvent: Initial sync completed")
                // Start periodic time sync job
                startPeriodicTimeSync()
                addDebugLog("onDeviceReadyEvent: Periodic time sync started")
                // 接続状態をマーク
                wasConnected = true
                addDebugLog("onDeviceReadyEvent: wasConnected=true, saving connection history")
                // 保存: 接続時
                saveConnectionHistory(isDisconnection = false)
                addDebugLog("onDeviceReadyEvent: Connection history saved successfully")
                // 開始: 定期履歴記録
                startPeriodicHistoryRecording()
                addDebugLog("onDeviceReadyEvent: Periodic history recording started")
            }
            .launchIn(scope)

        repository.events.onEach { event ->
            when(event) {
                is com.pirorin215.btclockmob.data.BleEvent.CharacteristicChanged -> {
                    handleCharacteristicChanged(event.characteristic, event.value)
                }
                else -> {}
            }
        }.launchIn(scope)
    }

    fun stop() {
        bleDeviceManager.onDisconnected()
        periodicTimeSyncJob?.cancel()
        periodicTimeSyncJob = null
        stopPeriodicHistoryRecording()
        addLog("オーケストレーターを停止しました")
    }

    fun addLog(message: String, level: LogLevel = LogLevel.INFO) {
        logManager.addLog(message, level)
    }

    fun addDebugLog(message: String) {
        logManager.addDebugLog(message)
    }

    fun clearLogs() {
        logManager.clearLogs()
        logManager.addLog("Logs cleared")
    }

    private fun startFullSync() {
        scope.launch {
            // BikeClockは時刻同期のみサポート
            addLog("時刻を同期中")
            val success = bleDeviceManager.syncTime(connectionStateFlow.value)

            if (!success) {
                addLog("時刻同期に失敗しました", LogLevel.ERROR)
            } else {
                addLog("時刻同期完了")
            }

            // 接続直後にバッテリー電圧を取得・記録（旧ファームはnullで無視）
            fetchAndStoreBattery()

            // 通知分割転送の対応probe（非対応機は0=従来の単一Writeのまま）
            val chunkMax = bleDeviceManager.getNotifyChunkMax(connectionStateFlow.value)
            repository.setNotifyChunkMax(chunkMax ?: 0)
        }
    }

    /**
     * cycleclockからバッテリー電圧を取得して時系列ログに保存する。
     * 失敗・非対応(旧ファーム)はサイレントに諦める(毎分走るためログ抑制)。
     */
    private suspend fun fetchAndStoreBattery() {
        val millivolts = bleDeviceManager.getBattery(connectionStateFlow.value) ?: return
        batteryLogRepository.addEntry(
            BatteryLogEntry(timestamp = System.currentTimeMillis(), millivolts = millivolts)
        )
        addDebugLog("Battery: %.2fV".format(millivolts / 1000.0))
    }

    /**
     * Start periodic time sync job (1 minute interval)
     * BikeClock requires frequent time sync due to clock drift
     */
    private fun startPeriodicTimeSync() {
        // Cancel existing job if any
        periodicTimeSyncJob?.cancel()

        periodicTimeSyncJob = scope.launch {
            var batteryCounter = 0
            var syncFailCount = 0
            while (coroutineContext[Job.Key]?.isActive == true) {
                delay(TimeConstants.TIME_SYNC_INTERVAL_MS) // 1 minute

                // Only sync if device is connected
                if (connectionStateFlow.value is ConnectionState.Connected) {
                    addDebugLog("Starting periodic time sync")
                    val success = bleDeviceManager.syncTime(connectionStateFlow.value)
                    if (success) {
                        syncFailCount = 0
                        // 通信成功＝生存確認。位置をキャッシュしておく
                        locationTracker.getCurrentLocation().onSuccess { data ->
                            lastActiveLocation = android.location.Location("").apply {
                                latitude = data.latitude
                                longitude = data.longitude
                            }
                        }

                        // バッテリーは5分ごと(5回に1回)に取得・記録
                        if (++batteryCounter >= 5) {
                            batteryCounter = 0
                            fetchAndStoreBattery()
                        }
                    } else {
                        syncFailCount++
                        addDebugLog("Periodic time sync failed (consecutive: $syncFailCount)")
                        // 範囲外切断では GATT コールバックが飛ばされ、内部状態だけ
                        // Connected のままゾンビ化する（disc ログも書かれない）。
                        // 2回連続失敗(約2分)で実リンク切断と判定して強制切断する。
                        if (syncFailCount >= TimeConstants.SYNC_FAIL_LIMIT) {
                            addLog("通信が${TimeConstants.SYNC_FAIL_LIMIT}回連続失敗。リンク切断と判定して再接続します", LogLevel.ERROR)
                            repository.forceDisconnect()
                            syncFailCount = 0
                        }
                    }
                }
            }
        }
        addDebugLog("Periodic time sync job started (interval: ${TimeConstants.TIME_SYNC_INTERVAL_MS}ms)")
    }

    private fun performPostTransferSync() {
        scope.launch {
            addDebugLog("同期処理...")

            // BikeClockは時刻同期のみサポート
            val timeSyncSuccess = bleDeviceManager.syncTime(connectionStateFlow.value)
            if (!timeSyncSuccess) {
                addLog("時刻同期に失敗しました", LogLevel.ERROR)
                return@launch
            }

            addDebugLog("時刻同期完了")
        }
    }


    private fun handleCharacteristicChanged(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val uuid = characteristic.uuid
        val commandUuid = UUID.fromString(BleRepository.COMMAND_UUID_STRING)

        when (uuid) {
            commandUuid -> {
                when (_currentOperation.value) {
                    BleOperation.SENDING_TIME -> {
                        bleDeviceManager.handleResponse(value, _currentOperation.value)
                    }
                    BleOperation.FETCHING_BATTERY -> {
                        bleDeviceManager.handleResponse(value, _currentOperation.value)
                    }
                    BleOperation.FETCHING_FEATURES -> {
                        bleDeviceManager.handleResponse(value, _currentOperation.value)
                    }
                    else -> {
                        addLog("Received command response in unexpected state (${_currentOperation.value}): ${value.toString(Charsets.UTF_8)}")
                    }
                }
            }
            else -> {
                addLog("Received data from unknown characteristic ($uuid): ${value.toString(Charsets.UTF_8)}")
            }
        }
    }

    fun sendCommand(command: String): Boolean {
        addLog("Sending command: $command")
        return repository.sendCommand(command)
    }

    private fun sendAck(ackValue: ByteArray) {
        repository.sendAck(ackValue)
    }

    /**
     * 定期的な履歴記録を開始する
     * 接続中、1km移動するか15分経過するごとに履歴を保存する
     */
    private fun startPeriodicHistoryRecording() {
        periodicHistoryJob?.cancel()
        // 最後に記録した時間を現在時刻でリセット
        lastRecordedTime = System.currentTimeMillis()
        
        periodicHistoryJob = scope.launch {
            // ジョブが有効かつ、デバイスが接続されている間のみループ
            while (coroutineContext[Job.Key]?.isActive == true && 
                   connectionStateFlow.value is ConnectionState.Connected) {
                
                delay(60000L) // 1分ごとにチェック

                // delay中に切断された可能性を考慮し、再度チェック
                if (connectionStateFlow.value !is ConnectionState.Connected) break

                val currentTime = System.currentTimeMillis()
                val timeElapsedMs = currentTime - lastRecordedTime

                // 設定値を取得
                val intervalMin = appSettingsRepository.getFlow(Settings.HISTORY_INTERVAL_MIN).first()
                val distanceM = appSettingsRepository.getFlow(Settings.HISTORY_DISTANCE_M).first()

                val intervalMs = intervalMin.toLong() * 60 * 1000

                val locationResult = locationTracker.getCurrentLocation()
                val currentLocationData = locationResult.getOrNull()

                var shouldSave = false

                // 経過時間チェック
                if (timeElapsedMs >= intervalMs) {
                    addDebugLog("Periodic history: $intervalMin minutes elapsed. Saving...")
                    shouldSave = true
                }
                // 移動距離チェック
                else if (currentLocationData != null && lastRecordedLocation != null) {
                    val currentLoc = android.location.Location("").apply {
                        latitude = currentLocationData.latitude
                        longitude = currentLocationData.longitude
                    }
                    val distance = currentLoc.distanceTo(lastRecordedLocation!!)
                    if (distance >= distanceM.toFloat()) {
                        addDebugLog("Periodic history: Moved ${distance}m (>= ${distanceM}m). Saving...")
                        shouldSave = true
                    }
                }

                if (shouldSave) {
                    saveConnectionHistory(isDisconnection = false, isPeriodic = true)
                }
            }
        }
        addDebugLog("Periodic history recording job started")
    }

    private fun stopPeriodicHistoryRecording() {
        periodicHistoryJob?.cancel()
        periodicHistoryJob = null
        lastRecordedLocation = null
        lastRecordedTime = 0L
        lastActiveLocation = null
        addDebugLog("Periodic history recording job stopped")
    }

    /**
     * 現在の位置情報を取得し、接続履歴として保存する
     */
    private fun saveConnectionHistory(isDisconnection: Boolean, isPeriodic: Boolean = false) {
        scope.launch {
            try {
                val type = when {
                    isPeriodic -> "Periodic"
                    isDisconnection -> "Disconnection"
                    else -> "Connection"
                }
                addDebugLog("saveConnectionHistory: Saving $type history...")

                // 座標の決定: 切断時は最後に確認された生存地点（バイクの場所）を優先する
                val (lat, lon) = if (isDisconnection && lastActiveLocation != null) {
                    addDebugLog("saveConnectionHistory: Using cached lastActiveLocation for disconnection")
                    Pair(lastActiveLocation?.latitude, lastActiveLocation?.longitude)
                } else {
                    addDebugLog("saveConnectionHistory: Getting current location...")
                    val locationResult = locationTracker.getCurrentLocation()
                    val locationData = locationResult.getOrNull()
                    if (locationData != null) {
                        addDebugLog("saveConnectionHistory: Location obtained: Lat=${locationData.latitude}, Lon=${locationData.longitude}")
                    } else {
                        addDebugLog("saveConnectionHistory: Location is null (result exception or no location available)")
                    }
                    Pair(locationData?.latitude, locationData?.longitude)
                }

                // 住所を取得
                val address = if (lat != null && lon != null) {
                    addDebugLog("saveConnectionHistory: Getting address for Lat=$lat, Lon=$lon")
                    val addr = com.pirorin215.btclockmob.data.GeocoderUtil.getAddressFromLocation(
                        context,
                        lat,
                        lon
                    )
                    if (addr != null) {
                        addDebugLog("saveConnectionHistory: Address obtained: $addr")
                    } else {
                        addDebugLog("saveConnectionHistory: Address is null")
                    }
                    addr
                } else {
                    addDebugLog("saveConnectionHistory: Skipping address fetch (lat=$lat, lon=$lon)")
                    null
                }

                val currentTime = System.currentTimeMillis()
                addDebugLog("saveConnectionHistory: Creating history entry: timestamp=$currentTime, lat=$lat, lon=$lon, type=$type, address=$address")
                val historyEntry = com.pirorin215.btclockmob.data.DeviceHistoryEntry(
                    timestamp = currentTime,
                    latitude = lat,
                    longitude = lon,
                    isDisconnection = isDisconnection,
                    isPeriodic = isPeriodic,
                    address = address
                )

                addDebugLog("saveConnectionHistory: Adding entry to repository...")
                deviceHistoryRepository.addEntry(historyEntry)
                addDebugLog("saveConnectionHistory: Entry added to repository successfully")

                // 日記連携: 乗降イベントを diary-loc へ追記(無効・フォルダ未設定・失敗時は無視)
                rideLogExporter.appendRide(historyEntry)

                // 最後に保存した位置と時間を更新（定期記録の判定用）
                if (lat != null && lon != null) {
                    lastRecordedLocation = android.location.Location("").apply {
                        latitude = lat
                        longitude = lon
                    }
                    addDebugLog("saveConnectionHistory: Updated lastRecordedLocation: Lat=$lat, Lon=$lon")
                }
                lastRecordedTime = currentTime
                addDebugLog("saveConnectionHistory: Updated lastRecordedTime: $currentTime")

                addDebugLog("saveConnectionHistory: $type history saved successfully: Lat=$lat, Lon=$lon")
            } catch (e: Exception) {
                addLog("saveConnectionHistory: Error saving history - ${e.javaClass.simpleName}: ${e.message}", LogLevel.ERROR)
                addDebugLog("saveConnectionHistory: Stack trace: ${e.stackTraceToString()}")
            }
        }
    }
}
