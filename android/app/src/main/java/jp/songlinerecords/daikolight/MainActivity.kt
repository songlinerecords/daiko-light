package jp.songlinerecords.daikolight

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import jp.songlinerecords.daikolight.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var bleManager: DaikoBleManager

    private var lightState = LightState()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sliderRunnable: Runnable? = null
    private var toastHideRunnable: Runnable? = null

    private var pendingAfterReady: (() -> Unit)? = null
    private var settingsExpanded = false
    private var activeDialog: AlertDialog? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            val action = pendingAfterReady
            pendingAfterReady = null
            action?.invoke()
        } else {
            pendingAfterReady = null
            showToast("Bluetooth の権限を許可してください")
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (bleManager.isBluetoothEnabled()) {
            binding.btWarningBanner.visibility = View.GONE
            val action = pendingAfterReady
            pendingAfterReady = null
            action?.invoke()
        } else {
            pendingAfterReady = null
            showToast("Bluetooth がオフのままです")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        prefs = AppPrefs(this)
        lightState = prefs.loadLightState()

        bleManager = DaikoBleManager(
            context = applicationContext,
            prefs = prefs,
            onStatusChanged = { mode, text ->
                runOnUiThreadSafe { updateStatusUi(mode, text) }
            },
            onBluetoothStateChanged = { enabled ->
                runOnUiThreadSafe {
                    binding.btWarningBanner.visibility = if (enabled) View.GONE else View.VISIBLE
                }
            },
            onDeviceSaved = {
                runOnUiThreadSafe { refreshSavedDeviceUi() }
            }
        )

        setupControls()
        refreshSettingsUi()
        refreshSavedDeviceUi()
        syncSlidersFromState()
        refreshFavUi()
        binding.footerVersion.text = "まだともる Android v${BuildConfig.VERSION_NAME}（大光電機 Bluetooth照明用・非公式）"
    }

    override fun onResume() {
        super.onResume()
        bleManager.refreshInitialStatus()
    }

    override fun onDestroy() {
        sliderRunnable?.let { mainHandler.removeCallbacks(it) }
        toastHideRunnable?.let { mainHandler.removeCallbacks(it) }
        activeDialog?.dismiss()
        activeDialog = null
        bleManager.release()
        super.onDestroy()
    }

    private fun applySystemBarInsets() {
        val basePaddingH = dpToPx(14)
        val basePaddingTop = dpToPx(8)
        val basePaddingBottom = dpToPx(12)
        val baseToastBottom = dpToPx(24)
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.contentContainer.setPadding(
                basePaddingH,
                basePaddingTop + bars.top,
                basePaddingH,
                basePaddingBottom + bars.bottom
            )
            val lp = binding.toastView.layoutParams as android.widget.FrameLayout.LayoutParams
            lp.bottomMargin = baseToastBottom + bars.bottom
            binding.toastView.layoutParams = lp
            insets
        }
    }

    private fun setupControls() {
        // Bluetooth オフ時の案内バナー
        binding.btWarningBanner.setOnClickListener {
            ensureBleReady {
                showToast("Bluetooth をオンにしました")
            }
        }

        // 右上：機器選択
        binding.btnSelectDevice.setOnClickListener {
            ensureBleReady { openDevicePickerDialog() }
        }

        // メイン電源・プリセット
        binding.btnFull.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetFull(it) },
                newState = LightState(on = true, brightness = 100, warmth = 50, night = 0),
                syncSliders = true,
                toastMsg = "全灯（100%・昼白色）"
            )
        }

        binding.btnOff.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetOff(it) },
                newState = lightState.copy(on = false, night = 0),
                syncSliders = false,
                toastMsg = "消灯しました"
            )
        }

        binding.btnWhite.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetWhite(it) },
                newState = LightState(on = true, brightness = 100, warmth = 0, night = 0),
                syncSliders = true,
                toastMsg = "白色（100%）"
            )
        }

        binding.btnWarm.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetWarm(it) },
                newState = LightState(on = true, brightness = 70, warmth = 100, night = 0),
                syncSliders = true,
                toastMsg = "暖色（70%）"
            )
        }

        binding.btnDim.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetDim(it) },
                newState = LightState(on = true, brightness = 0, warmth = 100, night = 0),
                syncSliders = true,
                toastMsg = "暗め（最低明るさ・最大暖色）"
            )
        }

        binding.btnNight.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetNight(it, 1) },
                newState = lightState.copy(on = false, night = 1),
                syncSliders = false,
                toastMsg = "保安灯（最暗）"
            )
        }

        // スライダー
        val sliderListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val b = binding.brightnessSeekBar.progress
                val w = binding.warmthSeekBar.progress
                binding.brightnessVal.text = "$b%"
                binding.warmthVal.text = DaikoProtocol.warmthLabel(w)

                sliderRunnable?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable {
                    sendAction(
                        packetBuilder = { DaikoProtocol.packetSet(it, b, w) },
                        newState = LightState(on = true, brightness = b, warmth = w, night = 0),
                        syncSliders = false,
                        toastMsg = null
                    )
                }
                sliderRunnable = r
                mainHandler.postDelayed(r, 140L)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                seekBar?.parent?.requestDisallowInterceptTouchEvent(true)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                sliderRunnable?.let { mainHandler.removeCallbacks(it) }
                val b = binding.brightnessSeekBar.progress
                val w = binding.warmthSeekBar.progress
                sendAction(
                    packetBuilder = { DaikoProtocol.packetSet(it, b, w) },
                    newState = LightState(on = true, brightness = b, warmth = w, night = 0),
                    syncSliders = false,
                    toastMsg = "明るさ $b% / ${DaikoProtocol.warmthLabel(w)}"
                )
            }
        }
        binding.brightnessSeekBar.setOnSeekBarChangeListener(sliderListener)
        binding.warmthSeekBar.setOnSeekBarChangeListener(sliderListener)

        // お気に入り3枠（タップ呼び出し・長押し保存）
        val favViews = listOf(binding.btnFav0, binding.btnFav1, binding.btnFav2)
        favViews.forEachIndexed { idx, view ->
            view.setOnClickListener {
                val scene = prefs.loadFavorite(idx)
                if (scene == null) {
                    showToast("長押しで現在の明るさ・色を保存できます")
                } else {
                    sendAction(
                        packetBuilder = { DaikoProtocol.packetSet(it, scene.brightness, scene.warmth) },
                        newState = LightState(
                            on = true,
                            brightness = scene.brightness,
                            warmth = scene.warmth,
                            night = 0
                        ),
                        syncSliders = true,
                        toastMsg = "シーン${idx + 1}（明${scene.brightness}% / 暖${scene.warmth}%）"
                    )
                }
            }
            view.setOnLongClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                prefs.saveFavorite(idx, FavoriteScene(lightState.brightness, lightState.warmth))
                refreshFavUi()
                showToast("シーン${idx + 1} に保存しました")
                true
            }
        }

        // おやすみタイマー
        binding.btnTimer30.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetTimer(it, DaikoProtocol.TIMER_30) },
                newState = null,
                syncSliders = false,
                toastMsg = "おやすみタイマー 30分"
            )
        }
        binding.btnTimer60.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetTimer(it, DaikoProtocol.TIMER_60) },
                newState = null,
                syncSliders = false,
                toastMsg = "おやすみタイマー 60分"
            )
        }
        binding.btnTimerOff.setOnClickListener {
            sendAction(
                packetBuilder = { DaikoProtocol.packetTimer(it, DaikoProtocol.TIMER_OFF) },
                newState = null,
                syncSliders = false,
                toastMsg = "タイマー解除"
            )
        }

        // 初期設定（折りたたみ）
        binding.settingsHeader.setOnClickListener {
            setSettingsExpanded(!settingsExpanded)
        }

        binding.btnAutoGetSid.setOnClickListener {
            ensureBleReady { openPairingCodeDialog() }
        }

        binding.btnSaveSettings.setOnClickListener { saveSettingsFromInput() }
        binding.prefixInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveSettingsFromInput()
                true
            } else {
                false
            }
        }

        binding.btnDisconnect.setOnClickListener {
            bleManager.disconnect()
            showToast("切断しました")
        }

        binding.btnClearDevice.setOnClickListener {
            bleManager.disconnect()
            prefs.clearSavedDevice()
            refreshSavedDeviceUi()
            bleManager.refreshInitialStatus()
            showToast("記憶中の照明を解除しました")
        }
    }

    private fun saveSettingsFromInput() {
        val sid = binding.sidInput.text.toString().trim()
        val prefix = binding.prefixInput.text.toString().trim().ifEmpty { "DAIKO" }
        if (!DaikoProtocol.isValidSid(sid)) {
            showToast("セキュリティコードは半角5文字で入力してください")
            return
        }
        prefs.sid = sid
        prefs.namePrefix = prefix
        hideKeyboard()
        refreshSettingsUi()
        setSettingsExpanded(false)
        showToast("設定を保存しました")
    }

    private fun sendAction(
        packetBuilder: (String) -> ByteArray,
        newState: LightState?,
        syncSliders: Boolean,
        toastMsg: String?
    ) {
        val sid = prefs.sid
        if (!DaikoProtocol.isValidSid(sid)) {
            setSettingsExpanded(true)
            showToast("先に初期設定で5桁の半角セキュリティコードを入力してください")
            return
        }

        ensureBleReady {
            val packet = runCatching { packetBuilder(sid) }.getOrElse {
                showToast(it.message ?: "パケット生成エラー")
                return@ensureBleReady
            }

            if (newState != null) {
                lightState = newState
                prefs.saveLightState(lightState)
                if (syncSliders) {
                    syncSlidersFromState()
                }
            }

            bleManager.enqueueSend(packet) { result ->
                runOnUiThreadSafe {
                    result.onSuccess {
                        if (!toastMsg.isNullOrEmpty()) {
                            showToast(toastMsg)
                        }
                    }.onFailure { err ->
                        showToast(err.message ?: "送信に失敗しました")
                    }
                }
            }
        }
    }

    private fun ensureBleReady(onReady: () -> Unit) {
        val missing = requiredBlePermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            pendingAfterReady = { ensureBleReady(onReady) }
            permissionLauncher.launch(missing.toTypedArray())
            return
        }

        if (!bleManager.isBluetoothEnabled()) {
            pendingAfterReady = onReady
            val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            runCatching { enableBtLauncher.launch(enableIntent) }.onFailure {
                pendingAfterReady = null
                showToast("端末の設定から Bluetooth をオンにしてください")
            }
            return
        }

        onReady()
    }

    private fun requiredBlePermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun openPairingCodeDialog() {
        val totalSeconds = 60
        var remaining = totalSeconds
        var detectedNormalName: String? = null
        var countdownRunnable: Runnable? = null

        fun buildMessage(): String {
            val statusLine = if (detectedNormalName != null) {
                "照明を検出中（$detectedNormalName）：ペアリング操作をお待ちしています..."
            } else {
                "照明の電波を探しています..."
            }
            return "残り ${remaining} 秒\n$statusLine\n\n" +
                "【ペアリングモードにする手順】\n" +
                "1. 付属リモコンの「暖色（右上）」「◄白色（中左）」「暖色►（中右）」の3ボタンを同時に約5秒長押し\n" +
                "2. 照明から「ピピピ」と音が鳴ると自動で読み取ります"
        }

        activeDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle("セキュリティコードを自動取得")
            .setMessage(buildMessage())
            .setNegativeButton("キャンセル") { d, _ ->
                d.dismiss()
            }
            .create()

        fun stopAll() {
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }
            countdownRunnable = null
            bleManager.stopManualScan()
            if (activeDialog === dialog) activeDialog = null
        }

        dialog.setOnDismissListener { stopAll() }
        dialog.setOnCancelListener { stopAll() }
        activeDialog = dialog
        dialog.show()

        val tick = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || !dialog.isShowing) return
                remaining -= 1
                if (remaining <= 0) {
                    stopAll()
                    dialog.dismiss()
                    showToast("タイムアウトしました。もう一度お試しください")
                } else {
                    dialog.setMessage(buildMessage())
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
        countdownRunnable = tick
        mainHandler.postDelayed(tick, 1000L)

        bleManager.startPairingCodeScan(
            onNormalLightSeen = { name ->
                runOnUiThreadSafe {
                    if (!dialog.isShowing) return@runOnUiThreadSafe
                    if (detectedNormalName != name) {
                        detectedNormalName = name
                        dialog.setMessage(buildMessage())
                    }
                }
            },
            onCodeCaptured = { address, baseName, sid ->
                runOnUiThreadSafe {
                    stopAll()
                    if (dialog.isShowing) dialog.dismiss()
                    prefs.sid = sid
                    prefs.deviceAddress = address
                    prefs.deviceName = baseName
                    refreshSettingsUi()
                    refreshSavedDeviceUi()
                    setSettingsExpanded(false)
                    bleManager.refreshInitialStatus()
                    showToast("コードを取得して保存しました（${sid.take(2)}***）")
                }
            },
            onError = { msg ->
                runOnUiThreadSafe {
                    stopAll()
                    if (dialog.isShowing) dialog.dismiss()
                    showToast(msg)
                }
            }
        )
    }

    private fun openDevicePickerDialog() {
        val foundMap = LinkedHashMap<String, ScannedLight>()
        val displayList = mutableListOf("照明を検索中...")
        val deviceOrder = mutableListOf<ScannedLight>()

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            displayList
        )

        val prefixUpper = prefs.namePrefix.uppercase()

        activeDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle("接続する照明を選択")
            .setAdapter(adapter) { d, which ->
                val chosen = deviceOrder.getOrNull(which) ?: return@setAdapter
                bleManager.stopManualScan()
                d.dismiss()
                bleManager.connectToDevice(chosen.address, chosen.name) { res ->
                    runOnUiThreadSafe {
                        res.onSuccess {
                            showToast("接続しました：${chosen.name}")
                        }.onFailure {
                            showToast(it.message ?: "接続に失敗しました")
                        }
                    }
                }
            }
            .setNegativeButton("閉じる") { d, _ ->
                d.dismiss()
            }
            .create()

        dialog.setOnDismissListener {
            bleManager.stopManualScan()
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.setOnCancelListener {
            bleManager.stopManualScan()
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()

        bleManager.startManualScan(
            onDeviceFound = { light ->
                runOnUiThreadSafe {
                    if (!dialog.isShowing) return@runOnUiThreadSafe
                    foundMap[light.address] = light
                    val sorted = foundMap.values.sortedWith(
                        compareByDescending<ScannedLight> { it.name.uppercase().startsWith(prefixUpper) }
                            .thenByDescending { it.rssi }
                    )
                    deviceOrder.clear()
                    deviceOrder.addAll(sorted)
                    displayList.clear()
                    sorted.forEach { item ->
                        val mark = if (item.name.uppercase().startsWith(prefixUpper)) "★ " else ""
                        displayList.add("$mark${item.name}\n${item.address} (${item.rssi} dBm)")
                    }
                    adapter.notifyDataSetChanged()
                }
            },
            onError = { msg ->
                runOnUiThreadSafe {
                    if (dialog.isShowing) dialog.dismiss()
                    showToast(msg)
                }
            }
        )
    }

    private fun updateStatusUi(mode: ConnectionMode, text: String) {
        val dotRes = when (mode) {
            ConnectionMode.CONNECTED -> R.drawable.dot_connected
            ConnectionMode.BUSY -> R.drawable.dot_busy
            ConnectionMode.BT_OFF -> R.drawable.dot_error
            ConnectionMode.IDLE -> R.drawable.dot_idle
        }
        binding.statusDot.setBackgroundResource(dotRes)
        binding.statusText.text = text
    }

    private fun refreshSettingsUi() {
        val sid = prefs.sid
        binding.sidInput.setText(sid)
        binding.prefixInput.setText(prefs.namePrefix)

        if (DaikoProtocol.isValidSid(sid)) {
            binding.sidBadge.text = "設定済み (${sid.take(2)}***)"
            binding.sidBadge.setTextColor(ContextCompat.getColor(this, R.color.success_text))
        } else {
            binding.sidBadge.text = "未設定（要入力）"
            binding.sidBadge.setTextColor(ContextCompat.getColor(this, R.color.warm))
            setSettingsExpanded(true)
        }
    }

    private fun refreshSavedDeviceUi() {
        val addr = prefs.deviceAddress
        val name = prefs.deviceName
        if (addr != null) {
            binding.savedDeviceInfo.text = "記憶中の照明：${name ?: "DAIKO"} ($addr)"
            binding.btnClearDevice.visibility = View.VISIBLE
        } else {
            binding.savedDeviceInfo.text = "記憶中の照明：なし（初回操作で自動登録）"
            binding.btnClearDevice.visibility = View.GONE
        }
    }

    private fun setSettingsExpanded(expanded: Boolean) {
        settingsExpanded = expanded
        binding.settingsBody.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.scrollView.post {
            if (expanded) {
                binding.scrollView.smoothScrollTo(0, binding.scrollView.bottom)
            } else {
                binding.scrollView.smoothScrollTo(0, 0)
            }
        }
    }

    private fun syncSlidersFromState() {
        binding.brightnessSeekBar.progress = lightState.brightness
        binding.brightnessVal.text = "${lightState.brightness}%"
        binding.warmthSeekBar.progress = lightState.warmth
        binding.warmthVal.text = DaikoProtocol.warmthLabel(lightState.warmth)
    }

    private fun refreshFavUi() {
        val subs = listOf(binding.favSub0, binding.favSub1, binding.favSub2)
        subs.forEachIndexed { idx, tv ->
            val f = prefs.loadFavorite(idx)
            tv.text = if (f != null) "明${f.brightness}% / 暖${f.warmth}%" else "未保存"
        }
    }

    private fun showToast(message: String) {
        toastHideRunnable?.let { mainHandler.removeCallbacks(it) }
        binding.toastView.text = message
        binding.toastView.visibility = View.VISIBLE
        binding.toastView.animate().cancel()
        binding.toastView.animate().alpha(1f).setDuration(150L).start()

        val hide = Runnable {
            binding.toastView.animate()
                .alpha(0f)
                .setDuration(180L)
                .withEndAction { binding.toastView.visibility = View.GONE }
                .start()
        }
        toastHideRunnable = hide
        mainHandler.postDelayed(hide, 2200L)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        currentFocus?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
    }

    private fun runOnUiThreadSafe(block: () -> Unit) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            block()
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
