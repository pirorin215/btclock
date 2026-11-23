package com.pirorin215.btclockmob

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object BleScanServiceManager {
    const val DEVICE_NAME_PREFIX = "BikeClock-"

    @Volatile
    var isScanRunning: Boolean = false

    private val _deviceFoundFlow = MutableSharedFlow<Pair<BluetoothDevice, Int>>(extraBufferCapacity = 1)
    val deviceFoundFlow: SharedFlow<Pair<BluetoothDevice, Int>> = _deviceFoundFlow.asSharedFlow()

    private val _restartScanFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val restartScanFlow: SharedFlow<Unit> = _restartScanFlow.asSharedFlow()

    private val _stopScanFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val stopScanFlow: SharedFlow<Unit> = _stopScanFlow.asSharedFlow()

    suspend fun emitDeviceFound(device: BluetoothDevice, rssi: Int) {
        _deviceFoundFlow.emit(Pair(device, rssi))
    }

    suspend fun emitRestartScan() {
        _restartScanFlow.emit(Unit)
    }

    suspend fun emitStopScan() {
        _stopScanFlow.emit(Unit)
    }
}

@SuppressLint("MissingPermission")
fun bondedBikeClockDeviceNames(context: Context): List<String> {
    return runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter?.bondedDevices
            ?.mapNotNull { it.name }
            ?.filter { it.startsWith(BleScanServiceManager.DEVICE_NAME_PREFIX) }
            ?.sorted()
            ?: emptyList()
    }.getOrDefault(emptyList())
}
