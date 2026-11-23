package com.pirorin215.btclockmob.bluetooth.device

import com.pirorin215.btclockmob.bluetooth.constants.BleConstants
import com.pirorin215.btclockmob.constants.BleTimeoutConstants
import com.pirorin215.btclockmob.data.ConnectionState
import com.pirorin215.btclockmob.data.toUtf8String
import com.pirorin215.btclockmob.viewModel.BleOperation
import com.pirorin215.btclockmob.viewModel.LogManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/**
 * BLEデバイスの操作（時刻同期・バッテリー電圧取得・機能probe）を管理するクラス。
 *
 * - 未呼び出しのデッドコードだった `startTimeSyncJob` / `stopTimeSyncJob` を削除（[M-8]）
 * - `sendCommand` が `false`（未接続／特性未解決）を返した場合はタイムアウトまで待たず即失敗返却（[M-8]）
 * - [onDisconnected] により切断時に進行中の `CompletableDeferred` を即座にアンブロック（[M-8]）
 */
class BleDeviceManager(
    private val sendCommand: (String) -> Boolean,
    private val logManager: LogManager,
    private val _currentOperation: MutableStateFlow<BleOperation>,
    private val bleMutex: Mutex
) {
    private val rawResponseBuffer = ByteArrayOutputStream()

    @Volatile
    private var currentCommandCompletion: CompletableDeferred<Pair<Boolean, String?>>? = null

    /**
     * GATT 切断時に呼び出し、応答待ち中のコマンドを即座に失敗完了させて `bleMutex` を解放する。
     */
    fun onDisconnected() {
        currentCommandCompletion?.complete(Pair(false, "Disconnected"))
        currentCommandCompletion = null
    }

    suspend fun syncTime(connectionState: ConnectionState): Boolean {
        if (connectionState !is ConnectionState.Connected) {
            logManager.addLog("接続されていないため時刻同期を実行できません")
            return false
        }

        return bleMutex.withLock {
            if (_currentOperation.value != BleOperation.IDLE) {
                logManager.addLog("時刻同期を実行できません: ${_currentOperation.value} 実行中")
                return@withLock false
            }

            try {
                _currentOperation.value = BleOperation.SENDING_TIME
                rawResponseBuffer.reset()
                val timeCompletion = CompletableDeferred<Pair<Boolean, String?>>()
                currentCommandCompletion = timeCompletion

                val currentTimestampSec = System.currentTimeMillis() / 1000
                val jstTimestampSec = currentTimestampSec + 32400
                val timeCommand = "${BleConstants.CMD_TIME_SYNC}:$jstTimestampSec"
                logManager.addLog("時刻同期コマンドを送信中: $timeCommand")
                if (!sendCommand(timeCommand)) {
                    logManager.addLog("時刻同期コマンドの送信開始に失敗しました")
                    return@withLock false
                }

                val (timeSyncSuccess, _) = withTimeoutOrNull(BleTimeoutConstants.TIME_SYNC_TIMEOUT_MS) {
                    timeCompletion.await()
                } ?: Pair(false, "タイムアウト")

                if (timeSyncSuccess) {
                    logManager.addLog("時刻同期が成功しました")
                } else {
                    logManager.addLog("時刻同期が失敗またはタイムアウトしました")
                }
                timeSyncSuccess
            } catch (e: Exception) {
                logManager.addLog("時刻同期中にエラーが発生しました: ${e.message}")
                false
            } finally {
                _currentOperation.value = BleOperation.IDLE
                currentCommandCompletion = null
            }
        }
    }

    suspend fun getBattery(connectionState: ConnectionState): Int? {
        if (connectionState !is ConnectionState.Connected) {
            return null
        }

        return bleMutex.withLock {
            if (_currentOperation.value != BleOperation.IDLE) {
                logManager.addDebugLog("バッテリー取得をスキップ: ${_currentOperation.value} 実行中")
                return@withLock null
            }

            try {
                _currentOperation.value = BleOperation.FETCHING_BATTERY
                rawResponseBuffer.reset()
                val completion = CompletableDeferred<Pair<Boolean, String?>>()
                currentCommandCompletion = completion

                if (!sendCommand(BleConstants.CMD_GET_BATTERY)) {
                    return@withLock null
                }

                val (success, response) = withTimeoutOrNull(BleTimeoutConstants.TIME_SYNC_TIMEOUT_MS) {
                    completion.await()
                } ?: Pair(false, "タイムアウト")

                if (!success) {
                    logManager.addDebugLog("バッテリー取得失敗(旧ファームの可能性): ${response?.take(48)}")
                    null
                } else {
                    val mv = Regex("OK:battery:(\\d+)").find(response ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    if (mv == null) {
                        logManager.addDebugLog("バッテリー応答の解析に失敗: ${response?.take(48)}")
                    }
                    mv
                }
            } catch (e: Exception) {
                logManager.addDebugLog("バッテリー取得中にエラー: ${e.message}")
                null
            } finally {
                _currentOperation.value = BleOperation.IDLE
                currentCommandCompletion = null
            }
        }
    }

    suspend fun getNotifyChunkMax(connectionState: ConnectionState): Int? {
        if (connectionState !is ConnectionState.Connected) {
            return null
        }

        return bleMutex.withLock {
            if (_currentOperation.value != BleOperation.IDLE) {
                logManager.addDebugLog("機能probeをスキップ: ${_currentOperation.value} 実行中")
                return@withLock null
            }

            try {
                _currentOperation.value = BleOperation.FETCHING_FEATURES
                rawResponseBuffer.reset()
                val completion = CompletableDeferred<Pair<Boolean, String?>>()
                currentCommandCompletion = completion

                if (!sendCommand(BleConstants.CMD_GET_FEATURES)) {
                    return@withLock null
                }

                val (success, response) = withTimeoutOrNull(BleTimeoutConstants.TIME_SYNC_TIMEOUT_MS) {
                    completion.await()
                } ?: Pair(false, "タイムアウト")

                if (!success) {
                    logManager.addDebugLog("機能probe失敗(旧ファームの可能性): ${response?.take(48)}")
                    null
                } else {
                    val bytes = Regex("OK:features:notifychunk:(\\d+)")
                        .find(response ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    if (bytes == null) {
                        logManager.addDebugLog("機能probe応答の解析に失敗: ${response?.take(48)}")
                    } else {
                        logManager.addDebugLog("通知分割転送対応: ${bytes}B")
                    }
                    bytes
                }
            } catch (e: Exception) {
                logManager.addDebugLog("機能probe中にエラー: ${e.message}")
                null
            } finally {
                _currentOperation.value = BleOperation.IDLE
                currentCommandCompletion = null
            }
        }
    }

    @Synchronized
    fun handleResponse(value: ByteArray, operation: BleOperation) {
        rawResponseBuffer.write(value)

        when (operation) {
            BleOperation.SENDING_TIME -> {
                val response = rawResponseBuffer.toUtf8String()
                if (response.startsWith(BleConstants.RESPONSE_OK_TIME)) {
                    currentCommandCompletion?.complete(Pair(true, null))
                    rawResponseBuffer.reset()
                } else if (response.startsWith(BleConstants.RESPONSE_ERROR + BleConstants.COMMAND_SEPARATOR)) {
                    currentCommandCompletion?.complete(Pair(false, response))
                    rawResponseBuffer.reset()
                }
            }
            BleOperation.FETCHING_BATTERY -> {
                val response = rawResponseBuffer.toUtf8String()
                if (response.startsWith(BleConstants.RESPONSE_OK_BATTERY)) {
                    currentCommandCompletion?.complete(Pair(true, response))
                    rawResponseBuffer.reset()
                } else if (response.startsWith(BleConstants.RESPONSE_ERROR + BleConstants.COMMAND_SEPARATOR)) {
                    currentCommandCompletion?.complete(Pair(false, response))
                    rawResponseBuffer.reset()
                }
            }
            BleOperation.FETCHING_FEATURES -> {
                val response = rawResponseBuffer.toUtf8String()
                if (response.startsWith(BleConstants.RESPONSE_OK_FEATURES)) {
                    currentCommandCompletion?.complete(Pair(true, response))
                    rawResponseBuffer.reset()
                } else if (response.startsWith(BleConstants.RESPONSE_ERROR + BleConstants.COMMAND_SEPARATOR)) {
                    currentCommandCompletion?.complete(Pair(false, response))
                    rawResponseBuffer.reset()
                }
            }
            else -> Unit
        }
    }
}
