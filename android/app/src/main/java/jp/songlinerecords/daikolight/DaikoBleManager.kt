package jp.songlinerecords.daikolight

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class ConnectionMode {
    IDLE,
    BUSY,
    CONNECTED,
    BT_OFF
}

data class ScannedLight(
    val address: String,
    val name: String,
    val rssi: Int
)

/**
 * DAIKO シーリングライト専用 BLE 接続・自動再接続マネージャー
 *
 * - 保存済み MAC アドレスへ直接 GATT 接続
 * - Bluetooth オフ→オン時は古い GATT ハンドルを即座に破棄
 * - 10秒自動切断や BT オン直後の接続失敗時は自動で短時間スキャン→再接続→再送信
 */
@SuppressLint("MissingPermission")
class DaikoBleManager(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onStatusChanged: (ConnectionMode, String) -> Unit,
    private val onBluetoothStateChanged: (Boolean) -> Unit,
    private val onDeviceSaved: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bleMutex = Mutex()
    private val queueLock = Any()
    private val gattLock = Any()
    private val scanLock = Any()

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager.adapter

    private var activeGatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var isConnected = false

    @Volatile
    private var isBusy = false

    private var connectDeferred: CompletableDeferred<Boolean>? = null
    private var servicesDeferred: CompletableDeferred<Boolean>? = null
    private var writeDeferred: CompletableDeferred<Int>? = null

    private var activeScanCallback: ScanCallback? = null

    private data class QueuedSend(
        val packet: ByteArray,
        val onResult: (Result<Unit>) -> Unit
    )

    private var isProcessingQueue = false
    private var pendingSend: QueuedSend? = null

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_TURNING_OFF,
                BluetoothAdapter.STATE_OFF -> {
                    forceCloseGatt()
                    onBluetoothStateChanged(false)
                    onStatusChanged(ConnectionMode.BT_OFF, "Bluetooth がオフです")
                }

                BluetoothAdapter.STATE_ON -> {
                    forceCloseGatt()
                    onBluetoothStateChanged(true)
                    if (!isBusy) {
                        onStatusChanged(ConnectionMode.IDLE, "待機中（ボタンを押すと自動接続）")
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(btStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(btStateReceiver, filter)
        }
        refreshInitialStatus()
    }

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun refreshInitialStatus() {
        if (!isBluetoothEnabled()) {
            onStatusChanged(ConnectionMode.BT_OFF, "Bluetooth がオフです")
            onBluetoothStateChanged(false)
            return
        }
        onBluetoothStateChanged(true)
        if (isBusy) return

        val connectedNow = synchronized(gattLock) { isConnected && writeChar != null }
        if (connectedNow) {
            val label = prefs.deviceName ?: prefs.deviceAddress ?: "DAIKO"
            onStatusChanged(ConnectionMode.CONNECTED, "接続中：$label")
        } else {
            val saved = prefs.deviceName
            val text = if (saved != null) {
                "待機中：$saved（自動接続）"
            } else {
                "未接続（ボタンを押すと自動接続）"
            }
            onStatusChanged(ConnectionMode.IDLE, text)
        }
    }

    /**
     * パケット送信をキューに積む（送信中なら最新1件だけ保持して連続操作を滑らかにする）
     */
    fun enqueueSend(packet: ByteArray, onResult: (Result<Unit>) -> Unit) {
        val shouldStart: Boolean
        synchronized(queueLock) {
            pendingSend = QueuedSend(packet, onResult)
            shouldStart = !isProcessingQueue
            if (shouldStart) {
                isProcessingQueue = true
            }
        }
        if (shouldStart) {
            scope.launch {
                drainQueue()
            }
        }
    }

    private suspend fun drainQueue() {
        while (true) {
            val next = synchronized(queueLock) {
                val item = pendingSend
                pendingSend = null
                if (item == null) {
                    isProcessingQueue = false
                }
                item
            } ?: return

            val result = sendWithAutoReconnect(next.packet)
            next.onResult(result)
        }
    }

    /**
     * 保存済み機器へ接続して送信。失敗時は自動で GATT 破棄 → 短時間再スキャン → 再接続＆送信。
     */
    private suspend fun sendWithAutoReconnect(packet: ByteArray): Result<Unit> {
        return bleMutex.withLock {
            isBusy = true
            try {
                val adapter = bluetoothAdapter
                    ?: return@withLock Result.failure(IllegalStateException("この端末は Bluetooth に対応していません"))
                if (!adapter.isEnabled) {
                    forceCloseGatt()
                    onStatusChanged(ConnectionMode.BT_OFF, "Bluetooth がオフです")
                    return@withLock Result.failure(IllegalStateException("Bluetooth をオンにしてください"))
                }

                // 1. すでに接続済みならそのまま書き込みを試行
                val alreadyReady = synchronized(gattLock) {
                    isConnected && activeGatt != null && writeChar != null
                }
                if (alreadyReady) {
                    if (writePacketLocked(packet)) {
                        return@withLock Result.success(Unit)
                    }
                    // 直前に無操作切断されていた場合はクリーンアップして再接続へ
                    forceCloseGatt()
                }

                val savedAddress = prefs.deviceAddress

                // 2. 保存済みアドレスがあれば直接接続を試行（選び直し不要）
                if (!savedAddress.isNullOrEmpty()) {
                    val directDevice = runCatching { adapter.getRemoteDevice(savedAddress) }.getOrNull()
                    if (directDevice != null) {
                        onStatusChanged(ConnectionMode.BUSY, "自動接続中...")
                        if (connectAndDiscoverLocked(directDevice) && writePacketLocked(packet)) {
                            return@withLock Result.success(Unit)
                        }
                        forceCloseGatt()
                        delay(250)
                    }
                }

                // 3. 初回または直接接続失敗（BT オフ→オン直後など）：自動で短時間スキャンして再接続
                onStatusChanged(ConnectionMode.BUSY, "照明を自動検索中...")
                val found = scanForTargetDeviceLocked(
                    preferredAddress = savedAddress,
                    prefix = prefs.namePrefix,
                    timeoutMs = 5500L
                )
                if (found == null) {
                    onStatusChanged(ConnectionMode.IDLE, "照明が見つかりませんでした")
                    return@withLock Result.failure(
                        IllegalStateException("照明が見つかりません。電源が入っているか、近くにあるか確認してください")
                    )
                }

                val (foundDevice, scannedName) = found
                val foundName = scannedName?.takeIf { it.isNotBlank() }
                    ?: safeDeviceName(foundDevice)
                    ?: prefs.namePrefix
                prefs.deviceAddress = foundDevice.address
                prefs.deviceName = foundName
                onDeviceSaved()

                onStatusChanged(ConnectionMode.BUSY, "接続中：$foundName")
                if (connectAndDiscoverLocked(foundDevice) && writePacketLocked(packet)) {
                    return@withLock Result.success(Unit)
                }

                // 念のため最後の1回リトライ（BT スタック復帰直後の status=133 対策）
                forceCloseGatt()
                delay(350)
                onStatusChanged(ConnectionMode.BUSY, "再接続中：$foundName")
                if (connectAndDiscoverLocked(foundDevice) && writePacketLocked(packet)) {
                    return@withLock Result.success(Unit)
                }

                forceCloseGatt()
                onStatusChanged(ConnectionMode.IDLE, "接続に失敗しました")
                Result.failure(IllegalStateException("照明への接続または送信に失敗しました。セキュリティコードと電源を確認してください"))
            } finally {
                isBusy = false
            }
        }
    }

    /**
     * 明示的に指定した機器へ接続テスト（機器選択ダイアログから使用）
     */
    fun connectToDevice(address: String, name: String, onResult: (Result<Unit>) -> Unit) {
        scope.launch {
            val result = bleMutex.withLock {
                isBusy = true
                try {
                    val adapter = bluetoothAdapter
                        ?: return@withLock Result.failure(IllegalStateException("Bluetooth 非対応端末です"))
                    if (!adapter.isEnabled) {
                        onStatusChanged(ConnectionMode.BT_OFF, "Bluetooth がオフです")
                        return@withLock Result.failure(IllegalStateException("Bluetooth をオンにしてください"))
                    }

                    forceCloseGatt()
                    prefs.deviceAddress = address
                    prefs.deviceName = name
                    onDeviceSaved()

                    val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
                        ?: return@withLock Result.failure(IllegalStateException("不正な機器アドレスです"))

                    onStatusChanged(ConnectionMode.BUSY, "接続中：$name")
                    if (connectAndDiscoverLocked(device)) {
                        Result.success(Unit)
                    } else {
                        forceCloseGatt()
                        onStatusChanged(ConnectionMode.IDLE, "接続に失敗しました")
                        Result.failure(IllegalStateException("選択した照明に接続できませんでした"))
                    }
                } finally {
                    isBusy = false
                }
            }
            onResult(result)
        }
    }

    /**
     * 手動切断
     */
    fun disconnect() {
        scope.launch {
            bleMutex.withLock {
                forceCloseGatt()
                if (isBluetoothEnabled()) {
                    onStatusChanged(ConnectionMode.IDLE, "切断しました（操作時に自動再接続）")
                } else {
                    onStatusChanged(ConnectionMode.BT_OFF, "Bluetooth がオフです")
                }
            }
        }
    }

    /**
     * 機器選択ダイアログ用スキャン（見つかった機器を随時コールバック）
     */
    fun startManualScan(
        onDeviceFound: (ScannedLight) -> Unit,
        onError: (String) -> Unit
    ) {
        stopManualScan()
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            onError("Bluetooth をオンにしてください")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onError("BLE スキャナーを利用できません")
            return
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                    ?: safeDeviceName(dev)
                    ?: return
                onDeviceFound(ScannedLight(dev.address, name, result.rssi))
            }

            override fun onScanFailed(errorCode: Int) {
                onError("スキャン開始に失敗しました (code=$errorCode)")
            }
        }

        synchronized(scanLock) {
            activeScanCallback = callback
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching {
            scanner.startScan(null, settings, callback)
        }.onFailure {
            synchronized(scanLock) {
                if (activeScanCallback === callback) activeScanCallback = null
            }
            onError("スキャンを開始できませんでした: ${it.message}")
        }
    }

    /**
     * ペアリングモード時の20文字デバイス名から末尾5桁セキュリティコードを自動受信するスキャン
     */
    fun startPairingCodeScan(
        onNormalLightSeen: (name: String) -> Unit,
        onCodeCaptured: (address: String, baseName: String, sid: String) -> Unit,
        onError: (String) -> Unit
    ) {
        stopManualScan()
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            onError("Bluetooth をオンにしてください")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onError("BLE スキャナーを利用できません")
            return
        }

        val upperPrefix = prefs.namePrefix.uppercase()
        var captured = false

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (captured) return
                val dev = result.device ?: return
                val candidates = listOfNotNull(
                    result.scanRecord?.deviceName?.trim()?.takeIf { it.isNotEmpty() },
                    safeDeviceName(dev)?.trim()?.takeIf { it.isNotEmpty() }
                ).distinct()

                for (rawName in candidates) {
                    if (!rawName.uppercase().contains(upperPrefix)) continue
                    if (rawName.length >= 20) {
                        val sid = rawName.substring(15, 20)
                        if (!DaikoProtocol.isValidSid(sid)) continue
                        val baseName = rawName.substring(0, 15)
                        captured = true
                        stopManualScan()
                        onCodeCaptured(dev.address, baseName, sid)
                        return
                    } else {
                        onNormalLightSeen(rawName)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!captured) {
                    onError("スキャン開始に失敗しました (code=$errorCode)")
                }
            }
        }

        synchronized(scanLock) {
            activeScanCallback = callback
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()
        runCatching {
            scanner.startScan(null, settings, callback)
        }.onFailure {
            synchronized(scanLock) {
                if (activeScanCallback === callback) activeScanCallback = null
            }
            onError("スキャンを開始できませんでした: ${it.message}")
        }
    }

    fun stopManualScan() {
        val cb = synchronized(scanLock) {
            val current = activeScanCallback
            activeScanCallback = null
            current
        } ?: return
        runCatching {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(cb)
        }
    }

    fun release() {
        stopManualScan()
        runCatching { context.unregisterReceiver(btStateReceiver) }
        forceCloseGatt()
        scope.cancel()
    }

    private suspend fun connectAndDiscoverLocked(device: BluetoothDevice): Boolean {
        forceCloseGatt()

        val connDef = CompletableDeferred<Boolean>()
        val servDef = CompletableDeferred<Boolean>()

        val gatt = synchronized(gattLock) {
            connectDeferred = connDef
            servicesDeferred = servDef
            val created = device.connectGatt(
                context,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
            activeGatt = created
            created
        } ?: return false

        val connected = withTimeoutOrNull(6000L) { connDef.await() } ?: false
        val stillActiveAfterConnect = synchronized(gattLock) { activeGatt === gatt }
        if (!connected || !stillActiveAfterConnect) {
            forceCloseGatt()
            return false
        }

        val startedDiscover = runCatching { gatt.discoverServices() }.getOrDefault(false)
        if (!startedDiscover) {
            forceCloseGatt()
            return false
        }

        val discovered = withTimeoutOrNull(5000L) { servDef.await() } ?: false
        val stillActiveAfterDiscover = synchronized(gattLock) { activeGatt === gatt }
        if (!discovered || !stillActiveAfterDiscover) {
            forceCloseGatt()
            return false
        }

        val service = gatt.getService(DaikoProtocol.SERVICE_UUID)
        val ch = service?.getCharacteristic(DaikoProtocol.CHAR_WRITE_UUID)
        if (ch == null) {
            forceCloseGatt()
            return false
        }

        synchronized(gattLock) {
            if (activeGatt !== gatt) return false
            writeChar = ch
            isConnected = true
        }

        val label = safeDeviceName(device) ?: prefs.deviceName ?: device.address
        if (prefs.deviceName.isNullOrEmpty()) {
            prefs.deviceName = label
            onDeviceSaved()
        }
        onStatusChanged(ConnectionMode.CONNECTED, "接続中：$label")
        return true
    }

    @Suppress("DEPRECATION")
    private suspend fun writePacketLocked(packet: ByteArray): Boolean {
        val wDef = CompletableDeferred<Int>()
        val pair = synchronized(gattLock) {
            val g = activeGatt
            val c = writeChar
            if (g == null || c == null || !isConnected) {
                null
            } else {
                writeDeferred = wDef
                g to c
            }
        } ?: return false

        val (gatt, ch) = pair

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                ch,
                packet,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = packet
            gatt.writeCharacteristic(ch)
        }

        if (!started) {
            synchronized(gattLock) {
                if (writeDeferred === wDef) writeDeferred = null
            }
            return false
        }

        val status = withTimeoutOrNull(4000L) { wDef.await() }
        synchronized(gattLock) {
            if (writeDeferred === wDef) writeDeferred = null
        }
        return status == BluetoothGatt.GATT_SUCCESS
    }

    private suspend fun scanForTargetDeviceLocked(
        preferredAddress: String?,
        prefix: String,
        timeoutMs: Long
    ): Pair<BluetoothDevice, String?>? {
        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return null
        val foundDeferred = CompletableDeferred<Pair<BluetoothDevice, String?>?>()
        val upperPrefix = prefix.uppercase()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val devName = (result.scanRecord?.deviceName ?: safeDeviceName(dev) ?: "").trim()
                val addressMatch = preferredAddress != null &&
                    dev.address.equals(preferredAddress, ignoreCase = true)
                val prefixMatch = devName.uppercase().startsWith(upperPrefix)

                if (addressMatch || prefixMatch) {
                    if (!foundDeferred.isCompleted) {
                        foundDeferred.complete(dev to devName.ifEmpty { null })
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!foundDeferred.isCompleted) {
                    foundDeferred.complete(null)
                }
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val started = runCatching {
            scanner.startScan(null, settings, callback)
            true
        }.getOrDefault(false)

        if (!started) return null

        return try {
            withTimeoutOrNull(timeoutMs) { foundDeferred.await() }
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            var shouldCloseOrphan = false
            var notifyIdle = false

            synchronized(gattLock) {
                if (gatt !== activeGatt) {
                    shouldCloseOrphan = true
                } else if (status == BluetoothGatt.GATT_SUCCESS &&
                    newState == BluetoothProfile.STATE_CONNECTED
                ) {
                    isConnected = true
                    connectDeferred?.complete(true)
                } else {
                    isConnected = false
                    writeChar = null
                    connectDeferred?.complete(false)
                    servicesDeferred?.complete(false)
                    writeDeferred?.complete(
                        status.takeIf { it != BluetoothGatt.GATT_SUCCESS } ?: -1
                    )
                    activeGatt = null
                    shouldCloseOrphan = true
                    notifyIdle = true
                }
            }

            if (shouldCloseOrphan) {
                runCatching { gatt.close() }
            }

            if (notifyIdle && !isBusy) {
                if (isBluetoothEnabled()) {
                    val saved = prefs.deviceName
                    val text = if (saved != null) {
                        "待機中：$saved（操作時に自動再接続）"
                    } else {
                        "待機中（操作時に自動再接続）"
                    }
                    onStatusChanged(ConnectionMode.IDLE, text)
                } else {
                    onStatusChanged(ConnectionMode.BT_OFF, "Bluetooth がオフです")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            synchronized(gattLock) {
                if (gatt !== activeGatt) return
                servicesDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            synchronized(gattLock) {
                if (gatt !== activeGatt) return
                writeDeferred?.complete(status)
            }
        }
    }

    private fun forceCloseGatt() {
        val gattToClose = synchronized(gattLock) {
            val gatt = activeGatt
            activeGatt = null
            writeChar = null
            isConnected = false

            connectDeferred?.complete(false)
            servicesDeferred?.complete(false)
            writeDeferred?.complete(-1)
            connectDeferred = null
            servicesDeferred = null
            writeDeferred = null
            gatt
        }

        if (gattToClose != null) {
            runCatching { gattToClose.disconnect() }
            runCatching { gattToClose.close() }
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String? =
        runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
}
