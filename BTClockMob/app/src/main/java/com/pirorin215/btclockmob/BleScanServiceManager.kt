package com.pirorin215.btclockmob

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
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

/**
 * Android OS レベルで既に BLE 接続中（HID 自動接続など）のペアリング済み BikeClock デバイスを返す。
 * 未起動機へ connectGatt() しないため、OS が接続中として保持しているデバイスのみを対象とする。
 */
@SuppressLint("MissingPermission")
fun connectedBondedBikeClockDevices(context: Context): List<BluetoothDevice> {
    return runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return emptyList()
        val bondedAddresses = manager.adapter?.bondedDevices
            ?.filter {
                it.bondState == BluetoothDevice.BOND_BONDED &&
                    it.name?.startsWith(BleScanServiceManager.DEVICE_NAME_PREFIX) == true
            }
            ?.map { it.address }
            ?.toSet()
            ?: return emptyList()
        if (bondedAddresses.isEmpty()) return emptyList()

        val connected = buildList {
            addAll(manager.getConnectedDevices(BluetoothProfile.GATT))
            addAll(manager.getConnectedDevices(BluetoothProfile.GATT_SERVER))
        }
        connected
            .distinctBy { it.address }
            .filter { it.address in bondedAddresses }
            .sortedBy { it.name ?: it.address }
    }.getOrDefault(emptyList())
}
