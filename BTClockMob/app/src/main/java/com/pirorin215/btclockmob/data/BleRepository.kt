package com.pirorin215.btclockmob.data

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.util.Log
import com.pirorin215.blecore.BleConnectionState
import com.pirorin215.blecore.GattEvent
import com.pirorin215.blecore.GattOpResult
import com.pirorin215.blecore.GattSession
import com.pirorin215.blecore.RssiLinkMonitor
import com.pirorin215.btclockmob.bluetooth.constants.BleConstants
import com.pirorin215.btclockmob.constants.TimeConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

sealed class ConnectionState {
    object Disconnected : ConnectionState()
    object Pairing : ConnectionState()
    data class Paired(val device: BluetoothDevice) : ConnectionState()
    data class Connected(val device: BluetoothDevice) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

// GATT接続状態（カスタムサービスのみ）
sealed class GattConnectionState {
    object Disconnected : GattConnectionState()
    object Connecting : GattConnectionState()
    data class Connected(val gatt: BluetoothGatt) : GattConnectionState()
    data class Error(val message: String) : GattConnectionState()
}

sealed class BleEvent {
    data class MtuChanged(val mtu: Int) : BleEvent()
    object ServicesDiscovered : BleEvent()
    data class CharacteristicChanged(val characteristic: BluetoothGattCharacteristic, val value: ByteArray) : BleEvent()
    object Ready : BleEvent()
    data class Error(val message: String) : BleEvent()
    data class ImuChunk(val data: ByteArray) : BleEvent()   // Phase 14-B: IMUバイナリチャンク（0xAA55マジック）
    data class InferenceLog(val line: String) : BleEvent()  // 推論ログ行（INFER:...・精度チューニング用）
    data class RssiChanged(val rssi: Int) : BleEvent()      // 接続中のリンクRSSI測定（RSSI自動切断の判定用）
}

/**
 * BTClockMob 用 BLE リポジトリ。
 *
 * 低層の GATT 接続・直列化キュー（[com.pirorin215.blecore.GattOperationQueue]）・
 * 死リンク＆RSSI監視（[RssiLinkMonitor]）は `blecore` の [GattSession] に統合している。
 * これにより `sendCommand` / `sendCommandSerial` / `sendMotionModel` / `readRemoteRssi` の
 * すべての GATT 操作が単一キューで直列化され、`pendingWriteResult` の競合（[H-1]）が根治される。
 */
@SuppressLint("MissingPermission")
class BleRepository(private val context: Context) {

    companion object {
        const val SERVICE_UUID_STRING = BleConstants.SERVICE_UUID_STRING
        const val COMMAND_UUID_STRING = BleConstants.COMMAND_UUID_STRING
    }

    private val TAG = "BleRepository"
    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var commandCharacteristic: BluetoothGattCharacteristic? = null
        private set

    @Volatile
    var responseCharacteristic: BluetoothGattCharacteristic? = null
        private set

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState = _connectionState.asStateFlow()

    private val _gattConnectionState = MutableStateFlow<GattConnectionState>(GattConnectionState.Disconnected)
    val gattConnectionState = _gattConnectionState.asStateFlow()

    private val _events = MutableSharedFlow<BleEvent>(
        replay = 0,
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events = _events.asSharedFlow()

    private val _deviceVersion = MutableStateFlow<String?>(null)
    val deviceVersion = _deviceVersion.asStateFlow()

    private val _rssi = MutableStateFlow<Int?>(null)
    val rssi = _rssi.asStateFlow()
    fun setRssi(rssi: Int) {
        _rssi.value = rssi
    }

    private val rssiLinkMonitor = RssiLinkMonitor()
    private var rssiReadJob: Job? = null

    private val _notifyChunkMaxBytes = MutableStateFlow(0)
    val notifyChunkMaxBytes = _notifyChunkMaxBytes.asStateFlow()
    fun setNotifyChunkMax(bytes: Int) {
        _notifyChunkMaxBytes.value = bytes
    }

    private val gattSession = GattSession(
        context = context,
        scope = repositoryScope,
        requireBonding = true,
        operationTimeoutMs = TimeConstants.SERIAL_WRITE_TIMEOUT_MS,
        onConnectedSetup = { session, gatt ->
            setupGattSession(session, gatt)
        },
        onCleanup = {
            stopRssiReader()
            commandCharacteristic = null
            responseCharacteristic = null
            _rssi.value = null
        },
        tag = TAG,
    )

    init {
        repositoryScope.launch {
            gattSession.connectionState.collect { state ->
                when (state) {
                    is BleConnectionState.Disconnected -> {
                        _connectionState.value = ConnectionState.Disconnected
                        _gattConnectionState.value = GattConnectionState.Disconnected
                    }
                    is BleConnectionState.Pairing -> {
                        _connectionState.value = ConnectionState.Pairing
                        _gattConnectionState.value = GattConnectionState.Connecting
                    }
                    is BleConnectionState.Paired -> {
                        _connectionState.value = ConnectionState.Paired(state.device)
                        _gattConnectionState.value = GattConnectionState.Connecting
                    }
                    is BleConnectionState.Connecting -> {
                        _gattConnectionState.value = GattConnectionState.Connecting
                    }
                    is BleConnectionState.Connected -> {
                        _connectionState.value = ConnectionState.Connected(state.device)
                        gattSession.currentGatt?.let { gatt ->
                            _gattConnectionState.value = GattConnectionState.Connected(gatt)
                        }
                    }
                    is BleConnectionState.Error -> {
                        _connectionState.value = ConnectionState.Error(state.message)
                        _gattConnectionState.value = GattConnectionState.Error(state.message)
                    }
                    else -> Unit
                }
            }
        }

        repositoryScope.launch {
            gattSession.events.collect { event ->
                when (event) {
                    is GattEvent.MtuChanged -> {
                        _events.tryEmit(BleEvent.MtuChanged(event.mtu))
                    }
                    is GattEvent.ServicesDiscovered -> {
                        _events.tryEmit(BleEvent.ServicesDiscovered)
                    }
                    is GattEvent.CharacteristicChanged -> {
                        handleIncomingCharacteristic(event.characteristic, event.value)
                    }
                    is GattEvent.RssiChanged -> {
                        rssiLinkMonitor.recordActivity()
                        _rssi.value = event.rssi
                        _events.tryEmit(BleEvent.RssiChanged(event.rssi))
                    }
                    is GattEvent.Ready -> {
                        _events.tryEmit(BleEvent.Ready)
                    }
                    is GattEvent.Error -> {
                        _events.tryEmit(BleEvent.Error(event.message))
                    }
                }
            }
        }
    }

    /**
     * 接続完了後の初期セットアップを [GattSession] のキュー上で直列実行する。
     * MTU(517) 要求と `discoverServices()` の競合（[H-1]）を排除し、CCCD 有効化完了で `BleEvent.Ready` を発行する。
     */
    private suspend fun setupGattSession(session: GattSession, gatt: BluetoothGatt) {
        _gattConnectionState.value = GattConnectionState.Connected(gatt)
        startRssiReader()

        val mtuRes = session.requestMtuQueued(517, timeoutMs = 3_000L)
        Log.d(TAG, "MTU 517 request result: $mtuRes")

        delay(TimeConstants.SERVICE_DISCOVERY_DELAY_MS)
        val discRes = session.discoverServicesQueued(timeoutMs = 5_000L)
        if (!discRes.isSuccess) {
            Log.e(TAG, "Service discovery failed: $discRes")
            disconnect()
            return
        }

        val service = session.getService(UUID.fromString(SERVICE_UUID_STRING))
        if (service == null) {
            Log.e(TAG, "Custom service ($SERVICE_UUID_STRING) not found.")
            disconnect()
            return
        }

        val cmdChar = service.getCharacteristic(UUID.fromString(COMMAND_UUID_STRING))
        if (cmdChar == null) {
            Log.e(TAG, "Command characteristic not found")
            disconnect()
            return
        }

        commandCharacteristic = cmdChar
        responseCharacteristic = cmdChar

        val cccdUuid = UUID.fromString(BleConstants.CCCD_UUID_STRING)
        if (cmdChar.getDescriptor(cccdUuid) != null) {
            val notifyRes = session.enableNotificationQueued(cmdChar, cccdUuid = cccdUuid, timeoutMs = 5_000L)
            if (!notifyRes.isSuccess) {
                Log.e(TAG, "Descriptor write failed: $notifyRes")
                disconnect()
                return
            }
            Log.d(TAG, "Descriptor written successfully. Repository is ready.")
        } else {
            Log.w(TAG, "CCCD descriptor not found. Continuing without notification support.")
        }

        _events.tryEmit(BleEvent.Ready)
    }

    private fun handleIncomingCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ) {
        rssiLinkMonitor.recordActivity()

        // Phase 14-B: IMUバイナリチャンク（マジック 0xAA55）
        if (value.size >= 5 &&
            (value[0].toInt() and 0xFF) == 0xAA &&
            (value[1].toInt() and 0xFF) == 0x55
        ) {
            _events.tryEmit(BleEvent.ImuChunk(value))
            return
        }

        val nullIndex = value.indexOf(0)
        val cleanValue = if (nullIndex >= 0) {
            value.copyOfRange(0, nullIndex)
        } else {
            value
        }
        val response = cleanValue.toString(Charsets.UTF_8)
        Log.d(TAG, "Characteristic ${characteristic.uuid} changed, value: $response")

        if (response.startsWith("OK:version:")) {
            val version = response.substringAfter("OK:version:")
            Log.d(TAG, "Device version: $version")
            _deviceVersion.value = version
        }

        if (response.startsWith("INFER:")) {
            _events.tryEmit(BleEvent.InferenceLog(response))
            return
        }

        _events.tryEmit(BleEvent.CharacteristicChanged(characteristic, cleanValue))
    }

    fun connect(device: BluetoothDevice) {
        Log.d(TAG, "Connecting to device ${device.name} (${device.address}), bond state: ${device.bondState}")
        gattSession.connect(device)
    }

    fun disconnect() {
        Log.d(TAG, "Disconnecting from device")
        stopRssiReader()
        gattSession.disconnect()
    }

    fun forceDisconnect() {
        Log.w(TAG, "Forcing disconnect: link appears dead")
        stopRssiReader()
        gattSession.forceDisconnect("Forced disconnect: link dead")
    }

    fun close() {
        Log.d(TAG, "Closing GATT connection")
        stopRssiReader()
        gattSession.close()
    }

    /**
     * 接続中のリンクRSSI監視（`elapsedRealtime` ベースの [RssiLinkMonitor] と [GattOperationQueue] を使用）。
     * `readRemoteRssiQueued` を経由するため、`sendCommand` / `sendMotionModel` と衝突しない（[H-1][L-3]）。
     */
    private fun startRssiReader() {
        rssiLinkMonitor.reset()
        rssiReadJob?.cancel()
        rssiReadJob = repositoryScope.launch {
            try {
                Log.d(TAG, "RSSI reader started")
                while (gattSession.currentGatt != null) {
                    delay(TimeConstants.RSSI_READ_INTERVAL_MS)
                    if (gattSession.currentGatt == null) break

                    val res = gattSession.readRemoteRssiQueued(timeoutMs = 2_000L)
                    if (res is GattOpResult.Success) {
                        Log.d(TAG, "onReadRemoteRssi: rssi=${res.value} dBm")
                    } else {
                        Log.w(TAG, "readRemoteRssiQueued failed: $res")
                    }

                    if (rssiLinkMonitor.isLinkTimedOut(TimeConstants.RSSI_DEAD_LINK_TIMEOUT_MS)) {
                        val silentMs = rssiLinkMonitor.elapsedSinceLastActivityMs()
                        Log.w(TAG, "No RSSI/GATT response for ${silentMs}ms - link appears dead")
                        forceDisconnect()
                        break
                    }
                }
                Log.d(TAG, "GATT is null, stopping RSSI reader")
            } catch (e: Exception) {
                Log.e(TAG, "RSSI reader exception: ${e.message}", e)
            }
        }
    }

    private fun stopRssiReader() {
        rssiReadJob?.cancel()
        rssiReadJob = null
    }

    fun requestMtu(mtu: Int): Boolean {
        if (gattSession.currentGatt == null) return false
        repositoryScope.launch {
            gattSession.requestMtuQueued(mtu)
        }
        return true
    }

    fun requestHighPriorityConnection(): Boolean {
        val success = gattSession.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        Log.d(TAG, "Requesting high priority connection successful: $success")
        return success
    }

    /**
     * 非同期コマンド送信（UI や既存呼び出し元向け）。
     * 内部では [GattOperationQueue] に投入されるため、通知転送や RSSI 読取と衝突しない（[H-1]）。
     * 未接続・特性未解決時は即座に `false` を返す（[M-8]）。
     */
    fun sendCommand(command: String): Boolean {
        val characteristic = commandCharacteristic
        if (characteristic == null || gattSession.currentGatt == null) {
            Log.e(TAG, "Command characteristic or GATT not available")
            return false
        }
        Log.d(TAG, "Sending command: $command")
        val bytes = command.toByteArray(Charsets.UTF_8)
        repositoryScope.launch {
            val res = gattSession.writeCharacteristicQueued(
                characteristic = characteristic,
                value = bytes,
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                timeoutMs = TimeConstants.SERIAL_WRITE_TIMEOUT_MS,
            )
            if (!res.isSuccess) {
                Log.e(TAG, "Queued write failed for '$command': $res")
                _events.tryEmit(BleEvent.Error("Write failed: $res"))
            }
        }
        return true
    }

    /**
     * 送信を1件ずつ直列化し、書込完了コールバック（`onCharacteristicWrite`）まで待機する版。
     * [GattSession.writeCharacteristicQueued] に統一しているため、`sendMotionModel` や `sendCommand` と
     * `pendingWriteResult` を奪い合う競合が発生しない（[H-1]）。
     */
    suspend fun sendCommandSerial(command: String): Boolean {
        val characteristic = commandCharacteristic
        if (characteristic == null || gattSession.currentGatt == null) {
            Log.e(TAG, "Command characteristic not found")
            return false
        }
        Log.d(TAG, "Sending command (serial): $command")
        val res = gattSession.writeCharacteristicQueued(
            characteristic = characteristic,
            value = command.toByteArray(Charsets.UTF_8),
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            timeoutMs = TimeConstants.SERIAL_WRITE_TIMEOUT_MS,
        )
        return res.isSuccess
    }

    internal fun sendAck(ackValue: ByteArray): Boolean {
        val characteristic = commandCharacteristic
        if (characteristic == null || gattSession.currentGatt == null) {
            Log.e(TAG, "ACK characteristic not found")
            return false
        }
        repositoryScope.launch {
            gattSession.writeCharacteristicQueued(
                characteristic = characteristic,
                value = ackValue,
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
                timeoutMs = TimeConstants.SERIAL_WRITE_TIMEOUT_MS,
            )
        }
        return true
    }

    fun getVersion(): Boolean = sendCommand(BleConstants.CMD_GET_VERSION)

    /**
     * 学習済みモーションモデルをマイコンへ送信（セグメント化バイナリ）。
     * 各フレームを [GattSession.writeCharacteristicQueued] で順次直列送信する（[H-1]）。
     */
    suspend fun sendMotionModel(model: MotionModel): Boolean {
        val characteristic = commandCharacteristic
        if (characteristic == null || gattSession.currentGatt == null) {
            Log.e(TAG, "Command characteristic not found")
            return false
        }
        val payload = buildMotionModelPayload(model)
        val frames = chunkFrames(payload)
        Log.d(TAG, "Sending motion model: ${model.patternCount} patterns, ${payload.size}B in ${frames.size} frames")

        for ((idx, frame) in frames.withIndex()) {
            val res = gattSession.writeCharacteristicQueued(
                characteristic = characteristic,
                value = frame,
                writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                timeoutMs = TimeConstants.SERIAL_WRITE_TIMEOUT_MS,
            )
            if (!res.isSuccess) {
                Log.e(TAG, "motion model frame ${idx + 1}/${frames.size} failed: $res")
                return false
            }
        }
        Log.d(TAG, "Motion model sent successfully")
        return true
    }

    private fun buildMotionModelPayload(model: MotionModel): ByteArray {
        val dim = MotionFeatures.DIM
        val nameBytes = model.labels.map { it.toByteArray(Charsets.UTF_8) }
        var size = 2
        for (nb in nameBytes) size += 1 + nb.size + 4 * dim
        val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(model.patternCount.toByte())
        bb.put(dim.toByte())
        for (i in model.labels.indices) {
            val nb = nameBytes[i]
            bb.put(nb.size.toByte())
            bb.put(nb)
            for (v in model.centroids[i]) bb.putFloat(v)
        }
        return bb.array()
    }

    private fun chunkFrames(payload: ByteArray): List<ByteArray> {
        val chunkSize = 180
        val total = (payload.size + chunkSize - 1) / chunkSize
        check(total in 1..255) { "motion model too large: ${payload.size}B / $total frames" }
        val frames = ArrayList<ByteArray>(total)
        var seq = 0
        var off = 0
        while (off < payload.size) {
            val len = minOf(chunkSize, payload.size - off)
            val status: Byte = if (off + len >= payload.size) 0xFF.toByte() else 0x00
            val frame = ByteArray(5 + len)
            frame[0] = 0xAA.toByte()
            frame[1] = 0x55.toByte()
            frame[2] = seq.toByte()
            frame[3] = total.toByte()
            frame[4] = status
            System.arraycopy(payload, off, frame, 5, len)
            frames.add(frame)
            off += len
            seq++
        }
        return frames
    }
}
