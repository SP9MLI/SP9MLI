package pl.sp9mli.aprshftracker

import android.Manifest
import android.content.Context
import android.content.Intent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothSocket
import java.util.UUID
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.bluetooth.le.BluetoothLeScanner
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.*
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlin.math.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private lateinit var audioManager: AudioManager
    private var btAdapter: BluetoothAdapter? = null
    private var btHeadset: BluetoothHeadset? = null
    private var btA2dp: BluetoothA2dp? = null
    private var btLeAudio: BluetoothProfile? = null
    @Volatile private var catSocket: BluetoothSocket? = null
    @Volatile private var catRunning = false
    @Volatile private var catSession = 0L
    private var catThread: Thread? = null
    private lateinit var frequencyLabel: TextView
    private lateinit var modeLabel: TextView
    @Volatile private var catFrequencyHz = 0L
    @Volatile private var catModeCode = ""
    private val catSppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val btProfileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> btHeadset = proxy as? BluetoothHeadset
                BluetoothProfile.A2DP -> btA2dp = proxy as? BluetoothA2dp
                22 -> btLeAudio = proxy
            }
            btProfileStates[profile] = "CONNECTED"
            logEvent("BT_PROFILE_CONNECTED profile=$profile")
            // A connected HFP/A2DP profile can publish its AudioDeviceInfo endpoint
            // after the proxy callback. Refresh again after Android has updated routing.
            handler.post {
                refreshDevices()
                
                val connected = try { proxy.connectedDevices } catch (_: Exception) { emptyList<BluetoothDevice>() }
                connected.forEach { d -> logEvent("BT_PROFILE_DEVICE_CONNECTED profile=$profile name=${try { d.name } catch (_: Exception) { "unknown" }}") }
            }
            handler.postDelayed({ refreshDevices() }, 1000)
            handler.postDelayed({ refreshDevices() }, 3000)
        }
        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.HEADSET -> btHeadset = null
                BluetoothProfile.A2DP -> btA2dp = null
                22 -> btLeAudio = null
            }
            btProfileStates[profile] = "DISCONNECTED"
            logEvent("BT_PROFILE_DISCONNECTED profile=$profile")
            handler.post { refreshDevices();  }
        }
    }
    private val btProfileStates = mutableMapOf<Int, String>()
    private val classicFound = linkedMapOf<String, String>()
    private val bleFound = linkedMapOf<String, String>()
    private var bleScanner: BluetoothLeScanner? = null
    private var classicReceiverRegistered = false
    private val btScanPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) startFullBluetoothScan() else showBluetoothReport("Brak zgody na skanowanie Bluetooth: " + result.filterValues { !it }.keys.joinToString())
    }
    private val classicReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val d = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    if (d != null) {
                        val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                        val line = deviceLine(d) + " RSSI=" + rssi + "dBm class=" + (try { d.bluetoothClass?.toString() } catch (_: Exception) { null })
                        classicFound[d.address ?: line] = line; logEvent("BT_CLASSIC_FOUND " + line)
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> logEvent("BT_CLASSIC_DISCOVERY_STARTED")
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    logEvent("BT_CLASSIC_DISCOVERY_FINISHED")
                    // Refresh audio endpoints after discovery; keep FX-4 devices at the top.
                    handler.postDelayed({ refreshDevices();  }, 500)
                }
            }
        }
    }
    private val bleCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device; val rec = result.scanRecord
            val services = rec?.serviceUuids?.joinToString { it.uuid.toString() } ?: "none"
            val name = rec?.deviceName ?: try { d.name } catch (_: Exception) { null } ?: "(bez nazwy)"
            val md = rec?.manufacturerSpecificData
            val manufacturer = if (md == null || md.size() == 0) "none" else (0 until md.size()).joinToString { i -> "0x" + md.keyAt(i).toString(16) + ":" + (md.valueAt(i)?.size ?: 0) + "B" }
            val line = "name=" + name + " address=" + (try { d.address } catch (_: Exception) { "n/a" }) + " RSSI=" + result.rssi + "dBm services=" + services + " manufacturer=" + manufacturer
            bleFound[d.address ?: line] = line; logEvent("BT_BLE_FOUND " + line)
        }
        override fun onScanFailed(errorCode: Int) { logEvent("BT_BLE_SCAN_FAILED code=" + errorCode) }
    }

    private lateinit var inputSpinner: Spinner
    private lateinit var outputSpinner: Spinner
    private lateinit var status: TextView
    private lateinit var levels: TextView
    private lateinit var waterfall: WaterfallView
    private lateinit var rangeField: EditText
    private lateinit var monitor: CheckBox
    private lateinit var btQualityLabel: TextView
    private lateinit var btQualityBar: ProgressBar
    private lateinit var linkStatus: TextView
    private var restoringDeviceSelection = false
    @Volatile private var btAudioInputActive = false
    @Volatile private var btAudioQuality = 0
    @Volatile private var btLastGoodReadAt = 0L
    @Volatile private var btPreviousReadStartAt = 0L
    @Volatile private var btSilentSamplesRun = 0L
    private var lastRouteSignature = ""
    private var recoveryEnabled = true
    private var inputs: List<AudioDeviceInfo> = emptyList()
    private var outputs: List<AudioDeviceInfo> = emptyList()
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var worker: Thread? = null
    private var playbackWorker: Thread? = null
    private var fftWorker: Thread? = null
    @Volatile private var running = false
    @Volatile private var playback = false
    private val playbackQueue = ArrayBlockingQueue<ShortArray>(12)
    private val fftQueue = ArrayBlockingQueue<ShortArray>(12)
    private var sco = false
    private var scoReceiverRegistered = false
    private var scoRequestedSession = 0L
    private var pendingScoInput: AudioDeviceInfo? = null
    private var pendingScoOutput: AudioDeviceInfo? = null
    private var oldMode = AudioManager.MODE_NORMAL
    private val scoTimeout = Runnable {
        val session = scoRequestedSession
        if (session == sessionId && pendingScoInput != null && recorder == null) {
            logEvent("SCO_CONNECT_TIMEOUT session=$session scoOn=${audioManager.isBluetoothScoOn}")
            pendingScoInput = null
            pendingScoOutput = null
            status.text = "Bluetooth SCO nie zestawiło się w ciągu 8 s. Sprawdź profil audio radia."
            stopCapture()
        }
    }
    private val scoDisconnectRecovery = Runnable {
        if (autoRecoverWanted && running && btAudioInputActive) {
            logEvent("SCO_LINK_LOST_RECOVERY session=$sessionId")
            status.text = "NO LINK • utracono Bluetooth SCO/HFP; oczekuję na powrót wybranego urządzenia."
            updateLinkStatus(false)
            stopCapture()
            if (::status.isInitialized) status.text = "NO LINK • ponawiam połączenie z wybranym urządzeniem."
        }
    }
    private val scoStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
            logEvent("SCO_STATE_BROADCAST state=$state session=$sessionId requestedSession=$scoRequestedSession scoOn=${audioManager.isBluetoothScoOn}")
            when (state) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    if (running && btAudioInputActive) handler.removeCallbacks(scoDisconnectRecovery)
                    val session = scoRequestedSession
                    val input = pendingScoInput
                    val output = pendingScoOutput
                    if (session == sessionId && input != null && recorder == null) {
                        handler.removeCallbacks(scoTimeout)
                        pendingScoInput = null
                        pendingScoOutput = null
                        logEvent("SCO_CONNECTED_READY session=$session")
                        createRecorder(input, output, session)
                    } else {
                        logEvent("SCO_CONNECTED_IGNORED staleOrNoPending session=$session current=$sessionId")
                    }
                }
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    if (pendingScoInput != null) status.text = "Bluetooth SCO rozłączone – oczekiwanie na ponowne zestawienie…"
                    if (running && btAudioInputActive && autoRecoverWanted) {
                        logEvent("SCO_LINK_LOST_HARD_STOP session=${sessionId}")
                        updateLinkStatus(false)
                        waterfall.setLinkLost(true)
                        status.text = "NO LINK • Bluetooth rozłączony; audio zatrzymane, oczekuję na to samo urządzenie."
                        handler.removeCallbacks(scoDisconnectRecovery)
                        stopCapture()
                    }
                }
                AudioManager.SCO_AUDIO_STATE_CONNECTING -> {
                    status.text = "Bluetooth SCO/HFP – zestawianie połączenia…"
                }
            }
        }
    }
    private var rate = 12000
    private var maxHz = 3000
    private var minHz = 0
    private var waterfallSpeed = 0.5f
    private var playbackGain = 20
    private var waterfallGainDb = 15
    private var selectedOutputId: Int = -1
    private val prefs by lazy { getSharedPreferences("audio_lab", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var audioStartRequested = false
    @Volatile private var autoRecoverWanted = false
    @Volatile private var captureStartedAt = 0L
    @Volatile private var lastPositiveReadAt = 0L
    @Volatile private var selectedInputName = ""
    @Volatile private var selectedOutputName = ""
    private val linkRecoveryTicker = object : Runnable {
        override fun run() {
            if (!autoRecoverWanted || isFinishing) return
            if (!running && !audioStartRequested && ::inputSpinner.isInitialized) {
                refreshDevices()
                val savedName = selectedInputName.ifBlank { prefs.getString("inputName", "") ?: "" }
                val wantedIndex = if (savedName.isNotBlank()) inputs.indexOfFirst { matchesSavedInput(it, savedName) } else -1
                if (wantedIndex >= 0) {
                    inputSpinner.setSelection(wantedIndex)
                    logEvent("AUTO_RECOVERY_DEVICE_FOUND name=" + typeName(inputs[wantedIndex]))
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        startCapture()
                    } else {
                        status.text = "NO LINK • brak uprawnienia do audio; wymagane ponowne zezwolenie."
                    }
                } else {
                    updateLinkStatus(false)
                    if (::status.isInitialized) status.text = "NO LINK • oczekuję na powrót wybranego wejścia: " + savedName
                }
            }
            if (autoRecoverWanted) handler.postDelayed(this, 4000)
        }
    }
    private var autoBluetoothScanEnabled = true
    private var lastAudioDeviceSignature = ""
    // Poll Android's published audio endpoints while the app is foregrounded and idle.
    // This complements AudioDeviceCallback and the slower Classic/BLE discovery cycle.
    private val autoBluetoothRefreshTicker = object : Runnable {
        override fun run() {
            if (!autoBluetoothScanEnabled) return
            if (!running && !audioStartRequested && recorder == null && pendingRecorderStart == null && pendingScoInput == null) {
                refreshDevices()
                
            }
            handler.postDelayed(this, 5000)
        }
    }
    private val autoBluetoothScanTicker = object : Runnable {
        override fun run() {
            if (!autoBluetoothScanEnabled) return
            if (!running && !audioStartRequested && recorder == null && pendingRecorderStart == null && pendingScoInput == null) {
                logEvent("BT_AUTO_SCAN_TRIGGER idle=true")
                startFullBluetoothScan(automatic = true)
            } else {
                logEvent("BT_AUTO_SCAN_SKIPPED running=$running startRequested=$audioStartRequested")
                handler.postDelayed(this, 60000)
            }
        }
    }
    private val autoBluetoothScanStop = Runnable {
        stopFullBluetoothScan()
        if (!running && !audioStartRequested) {
            refreshDevices()
            
            logEvent("BT_AUTO_SCAN_REFRESH_COMPLETE")
        }
        if (autoBluetoothScanEnabled) handler.postDelayed(autoBluetoothScanTicker, 60000)
    }
    private val btQualityTicker = object : Runnable {
        override fun run() {
            if (!btAudioInputActive) return
            updateBluetoothQualityUi()
            handler.postDelayed(this, 300)
        }
    }
    private var routeWatchActive = false
    private val logFile by lazy { File(filesDir, "fx4cr_audio_lab.log") }
    private val logLock = Any()
    private var lastSampleLogAt = 0L
    @Volatile private var sessionId = 0L
    @Volatile private var totalSamples = 0L
    @Volatile private var lastReadCompletedAt = 0L
    @Volatile private var readInProgressSince = 0L
    private var pendingRecorderStart: Runnable? = null
    private var diagnosticActive = false
    private val diagnostic = object : Runnable {
        override fun run() {
            if (!diagnosticActive) return
            val rec = recorder
            val now = android.os.SystemClock.elapsedRealtime()
            val age = if (lastReadCompletedAt == 0L) -1L else now - lastReadCompletedAt
            val blocked = if (readInProgressSince == 0L) 0L else now - readInProgressSince
            logEvent("DIAG session=$sessionId running=$running samples=$totalSamples readAgeMs=$age readBlockedMs=$blocked recorder=${rec?.state}/${rec?.recordingState} input=${rec?.routedDevice?.let { typeName(it) } ?: "null"} SCO=$sco captureThread=${worker?.state} fftThread=${fftWorker?.state} playbackThread=${playbackWorker?.state} fftQ=${fftQueue.size} playbackQ=${playbackQueue.size}")
            handler.postDelayed(this, 1000)
        }
    }
    private val exportLog = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) try {
            contentResolver.openOutputStream(uri)?.use { out -> logFile.inputStream().use { it.copyTo(out) } }
            Toast.makeText(this, "Log wyeksportowany", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) { Toast.makeText(this, "Błąd eksportu: ${e.message}", Toast.LENGTH_LONG).show() }
    }
    private fun logEvent(message: String) {
        try { synchronized(logLock) {
            if (logFile.exists() && logFile.length() > 512 * 1024) logFile.writeText("Log obcięty po przekroczeniu 512 KB\\n")
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            logFile.appendText("$stamp | $message\\n")
        } } catch (_: Exception) { }
    }
    private val routeWatch = object : Runnable {
        override fun run() {
            if (!routeWatchActive || !running) return
            val rec = recorder
            val track = player
            val actualIn = if (Build.VERSION.SDK_INT >= 24) rec?.routedDevice else null
            val actualOut = track?.routedDevice
            val lockedName = selectedInputName.ifBlank { prefs.getString("inputName", "") ?: "" }
            val lockedOutput = selectedOutputName.ifBlank { prefs.getString("outputName", "") ?: "" }
            val wantedIn = if (lockedName.isNotBlank()) inputs.firstOrNull { matchesSavedInput(it, lockedName) } else null
            val wantedOut = if (lockedOutput.isNotBlank()) outputs.firstOrNull { matchesSavedOutput(it, lockedOutput) } else null
            // Fail closed for every selected input: null/unknown or a different endpoint
            // is never accepted as a valid route (especially the built-in microphone).
            val inputOk = lockedName.isNotBlank() && wantedIn != null && actualIn != null &&
                matchesSavedInput(actualIn, lockedName)
            val outputRequired = playback && track != null
            val outputOk = !outputRequired || (wantedOut != null && actualOut != null &&
                matchesSavedOutput(actualOut, lockedOutput))
            val signature = "IN:req=${wantedIn?.id},actual=${actualIn?.id};OUT:req=${wantedOut?.id},actual=${actualOut?.id};playback=$playback;outputRequired=$outputRequired;recovery=AUTO"
            if (signature != lastRouteSignature) {
                lastRouteSignature = signature
                logEvent("ROUTE_STATE session=$sessionId inputRequested=${wantedIn?.let { typeName(it) } ?: "none"} inputActual=${actualIn?.let { typeName(it) } ?: "NULL/UNKNOWN"} inputStatus=${if (inputOk) "MATCH/UNKNOWN" else "MISMATCH"} outputRequested=${wantedOut?.let { typeName(it) } ?: "none"} outputActual=${actualOut?.let { typeName(it) } ?: "NULL/UNKNOWN"} outputStatus=${if (!playback) "DISABLED" else if (outputOk) "MATCH/UNKNOWN" else "MISMATCH"}")
            }
            if (!inputOk || (outputRequired && !outputOk)) {
                logEvent("LOCKED_ROUTE_LOST inputRequested=$lockedName inputActual=${actualIn?.let { typeName(it) } ?: "NULL/UNKNOWN"} inputEndpointPresent=${wantedIn != null} outputRequested=$lockedOutput outputActual=${actualOut?.let { typeName(it) } ?: "NULL/UNKNOWN"} outputRequired=$outputRequired outputEndpointPresent=${wantedOut != null}")
                updateLinkStatus(false)
                waterfall.setLinkLost(true)
                status.text = if (!inputOk) "NO LINK • utracono wybrane wejście; mikrofon telefonu jest zablokowany."
                    else "NO LINK • utracono wybrane wyjście audio; odsłuch zatrzymany."
                stopCapture()
                return
            }
            if (!inputOk || !outputOk) {
                logEvent("AUTO_ROUTE_RECOVERY requestedInput=" + (wantedIn?.let { typeName(it) } ?: "none") + " requestedOutput=" + (wantedOut?.let { typeName(it) } ?: "none"))
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val sampleAge = if (lastPositiveReadAt == 0L) now - captureStartedAt else now - lastPositiveReadAt
            val allowedSilence = if (lastPositiveReadAt == 0L) 12000L else 6000L
            if (running && captureStartedAt > 0L && sampleAge > allowedSilence) {
                logEvent("AUDIO_LINK_STALE session=$sessionId ageMs=$sampleAge limitMs=$allowedSilence samples=$totalSamples readBlockedMs=" +
                    (if (readInProgressSince == 0L) 0L else now - readInProgressSince) + "; restarting selected input")
                updateLinkStatus(false)
                status.text = "NO LINK • brak próbek z wybranego wejścia; ponawiam połączenie."
                stopCapture()
                if (::status.isInitialized) status.text = "NO LINK • ponawiam połączenie z wybranym urządzeniem."
            }
            handler.postDelayed(this, 1000)
        }
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startCapture()
        else status.text = "Brak zgody na dostęp do audio."
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val scoFilter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(scoStateReceiver, scoFilter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(scoStateReceiver, scoFilter)
        scoReceiverRegistered = true
        logEvent("SCO_RECEIVER_REGISTERED")
        loadSettings()
        val darkBg = android.graphics.Color.rgb(8, 10, 13)
        val textColor = android.graphics.Color.rgb(235, 239, 244)
        val accent = android.graphics.Color.rgb(0, 190, 170)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(18)); setBackgroundColor(darkBg) }
        fun label(s: String, size: Float = 15f) = TextView(this).apply { text=s; textSize=size; setTextColor(textColor); setPadding(0,dp(6),0,dp(4)) }
        val headerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        headerRow.addView(label("USTAWIENIA: WCZYTANO I ZASTOSOWANO", 13f).apply {
            setTextColor(android.graphics.Color.rgb(40, 150, 90))
            setPadding(0, 0, 0, 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        linkStatus = label("NO LINK", 13f).apply {
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.rgb(190, 45, 45))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        headerRow.addView(linkStatus)
        root.addView(headerRow)
        btQualityBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        root.addView(btQualityBar, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(7); bottomMargin = dp(8) })
        btQualityLabel = label("", 1f).apply { visibility = View.GONE }
        root.addView(label("SP9MLI  •  FX-4CR AUDIO LAB", 23f))
        root.addView(label("WEJŚCIE AUDIO", 14f))
        inputSpinner = Spinner(this).apply { setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.rgb(130,140,150))) }; root.addView(inputSpinner)
        inputSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (inputs.isNotEmpty() && !restoringDeviceSelection) {
                    logEvent("INPUT_SELECTION_CHANGED requested=" + typeName(inputs[position]))
                    saveSettings()
                    if (running) status.text = "Zmieniono wejście. Zatrzymaj i uruchom audio ponownie, aby przełączyć źródło."
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        root.addView(label("WYJŚCIE AUDIO", 14f))
        outputSpinner = Spinner(this).apply { setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.rgb(130,140,150))) }; root.addView(outputSpinner)
        outputSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (outputs.isNotEmpty() && !restoringDeviceSelection) {
                    val selected = outputs[position]
                    logEvent("OUTPUT_SELECTION_CHANGED requested=" + typeName(selected))
                    saveSettings()
                    if (running && playback) applyOutputRoute(selected)
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        recoveryEnabled = true
        monitor = CheckBox(this).apply { text = "ODSŁUCH NA GŁOŚNIKU"; setTextColor(textColor); buttonTintList = android.content.res.ColorStateList.valueOf(accent); isChecked = prefs.getBoolean("playback", false) }
        playback = monitor.isChecked
        root.addView(monitor)
        monitor.setOnCheckedChangeListener { _, checked ->
            playback = checked
            if (running) updatePlaybackRoute()
            saveSettings()
            status.text = if (checked) "Odsłuch włączony – testujemy niezależny tor wyjściowy." else "Odsłuch wyłączony – sam wodospad."
        }

        // Compact START/STOP row sits between speaker monitoring and the waterfall.
        val audioButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        val startAudioButton = Button(this).apply {
            text = "START AUDIO"; setTextColor(textColor)
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.rgb(0, 112, 96)))
            setOnClickListener {
                autoRecoverWanted = true
                selectedInputName = inputs.getOrNull(inputSpinner.selectedItemPosition)?.let { typeName(it) } ?: ""
                selectedOutputName = outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { typeName(it) } ?: ""
                status.text = "Uruchamiam audio z zapamiętanymi urządzeniami…"
                requestPermission()
            }
        }
        val stopAudioButton = Button(this).apply {
            text = "STOP AUDIO"; setTextColor(textColor)
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.rgb(145, 42, 48)))
            setOnClickListener {
                autoRecoverWanted = false
                handler.removeCallbacks(linkRecoveryTicker)
                handler.removeCallbacks(scoDisconnectRecovery)
                stopCapture()
            }
        }
        audioButtons.addView(startAudioButton, LinearLayout.LayoutParams(0, dp(52), 1f).apply { rightMargin = dp(5) })
        audioButtons.addView(stopAudioButton, LinearLayout.LayoutParams(0, dp(52), 1f).apply { leftMargin = dp(5) })
        root.addView(audioButtons)

        root.addView(label("CZĘSTOTLIWOŚĆ RADIA", 13f))
        val catReadout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(3), 0, dp(9))
        }
        frequencyLabel = label("OCZEKIWANIE NA CAT", 11f).apply {
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL))
            letterSpacing = 0f
        }
        modeLabel = label("", 20f).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setTextColor(android.graphics.Color.rgb(50, 220, 135))
            setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD))
            visibility = View.GONE
        }
        catReadout.addView(frequencyLabel, LinearLayout.LayoutParams(0, dp(48), 1f))
        catReadout.addView(modeLabel, LinearLayout.LayoutParams(-2, dp(48)).apply { leftMargin = dp(12); rightMargin = dp(12) })
        root.addView(catReadout)

        waterfall = WaterfallView(this)
        waterfall.minHz = minHz
        waterfall.maxHz = maxHz
        waterfall.speedMultiplier = waterfallSpeed
        waterfall.gainDb = waterfallGainDb
        root.addView(waterfall, LinearLayout.LayoutParams(-1, dp(300)))

        val waterfallGainLabel = label("Wzmocnienie: +${waterfallGainDb} dB", 12f)
        root.addView(waterfallGainLabel)
        val waterfallGainSlider = SeekBar(this).apply {
            max = 40
            progress = waterfallGainDb.coerceIn(0, 40)
            minHeight = dp(18)
            styleInstrumentSlider(this)
        }
        waterfallGainSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                waterfallGainDb = progress
                waterfall.gainDb = progress
                waterfallGainLabel.text = "Wzmocnienie: +${progress} dB"
                waterfall.invalidate()
                if (fromUser) saveSettings()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        root.addView(waterfallGainSlider, LinearLayout.LayoutParams(-1, dp(58)).apply { leftMargin = dp(8); rightMargin = dp(8) })

        val speedLabel = label("Prędkość: %.2f×".format(Locale.US, waterfallSpeed), 12f)
        root.addView(speedLabel)
        val speedSlider = SeekBar(this).apply {
            max = 90
            progress = ((waterfallSpeed - 0.1f) * 100f).roundToInt().coerceIn(0, 90)
            minHeight = dp(18)
            styleInstrumentSlider(this)
        }
        speedSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                waterfallSpeed = 0.1f + progress / 100f
                waterfall.speedMultiplier = waterfallSpeed
                speedLabel.text = "Prędkość: %.2f×".format(Locale.US, waterfallSpeed)
                if (fromUser) saveSettings()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        root.addView(speedSlider, LinearLayout.LayoutParams(-1, dp(58)).apply { leftMargin = dp(8); rightMargin = dp(8) })

        val bandLabel = label("", 14f)
        fun updateBandLabel(low: Int, high: Int) {
            val value = android.text.SpannableString("Zakres widma wodospadu: ${low}–${high} Hz")
            val start = value.indexOf(": ") + 2
            value.setSpan(android.text.style.RelativeSizeSpan(0.86f), start, value.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            bandLabel.text = value
        }
        updateBandLabel(minHz, maxHz)
        root.addView(bandLabel)
        val bandRange = BandRangeView(this, minHz, maxHz) { low, high ->
            minHz = low; maxHz = high
            waterfall.minHz = low; waterfall.maxHz = high
            updateBandLabel(low, high)
            waterfall.invalidate()
            saveSettings()
        }
        root.addView(bandRange, LinearLayout.LayoutParams(-1, dp(116)).apply { leftMargin = dp(8); rightMargin = dp(8) })

        status = label("Audio zatrzymane.")
        levels = label("Próbki: —  RMS: —  PEAK: —  dBFS: —", 13f)
        root.addView(status); root.addView(levels)
        setContentView(ScrollView(this).apply { addView(root) })
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        refreshDevices()
        
    }


    private fun profileName(profile: Int): String = when (profile) {
        BluetoothProfile.HEADSET -> "HFP/HSP (HEADSET)"
        BluetoothProfile.A2DP -> "A2DP"
        BluetoothProfile.GATT -> "GATT"
        BluetoothProfile.GATT_SERVER -> "GATT_SERVER"
        22 -> "LE_AUDIO"
        else -> "PROFILE_$profile"
    }

    private fun requestBluetoothScan() {
        handler.removeCallbacks(autoBluetoothScanTicker)
        handler.removeCallbacks(autoBluetoothScanStop)
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.BLUETOOTH_SCAN)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (missing.isNotEmpty()) btScanPermissions.launch(missing.toTypedArray()) else startFullBluetoothScan()
    }
    @Suppress("MissingPermission")
    private fun startFullBluetoothScan(automatic: Boolean = false) {
        val a = btAdapter ?: run { if (!automatic) showBluetoothReport("Brak adaptera Bluetooth"); return }
        if (!a.isEnabled) { if (!automatic) showBluetoothReport("Bluetooth jest wyłączony"); return }
        handler.removeCallbacks(autoBluetoothScanStop)
        stopFullBluetoothScan(); classicFound.clear(); bleFound.clear()
        try {
            val filter = IntentFilter().apply { addAction(BluetoothDevice.ACTION_FOUND); addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED); addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED) }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(classicReceiver, filter, Context.RECEIVER_NOT_EXPORTED) else @Suppress("DEPRECATION") registerReceiver(classicReceiver, filter)
            classicReceiverRegistered = true
            logEvent("BT_CLASSIC_START accepted=" + a.startDiscovery())
        } catch (e: Exception) { logEvent("BT_CLASSIC_START_ERROR " + e.message) }
        try {
            bleScanner = a.bluetoothLeScanner
            val scanner = bleScanner
            if (scanner != null) { scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), bleCallback); logEvent("BT_BLE_START accepted=true") }
            else logEvent("BT_BLE_SCANNER_UNAVAILABLE")
        } catch (e: Exception) { logEvent("BT_BLE_START_ERROR " + e.javaClass.simpleName + ": " + e.message) }
        try { a.getProfileProxy(this, btProfileListener, BluetoothProfile.HEADSET); a.getProfileProxy(this, btProfileListener, BluetoothProfile.A2DP); if (Build.VERSION.SDK_INT >= 33) a.getProfileProxy(this, btProfileListener, 22) } catch (e: Exception) { logEvent("BT_PROFILE_ERROR " + e.message) }
        logEvent("BT_FULL_SCAN_STARTED automatic=$automatic")
        if (!automatic) {
            status.text = "Aktywny skan Classic + BLE; wyniki zbierane przez 30 s"
            handler.postDelayed({ stopFullBluetoothScan(); val report = fullScanReport(); logEvent("BT_FULL_REPORT\n" + report); showBluetoothReport(report) }, 30000)
        } else {
            handler.postDelayed(autoBluetoothScanStop, 12000)
        }
    }
    @Suppress("MissingPermission")
    private fun stopFullBluetoothScan() {
        try { btAdapter?.cancelDiscovery() } catch (_: Exception) {}
        try { bleScanner?.stopScan(bleCallback) } catch (_: Exception) {}
        bleScanner = null
        if (classicReceiverRegistered) { try { unregisterReceiver(classicReceiver) } catch (_: Exception) {}; classicReceiverRegistered = false }
        logEvent("BT_SCAN_STOPPED classic=" + classicFound.size + " ble=" + bleFound.size)
    }
    @Suppress("MissingPermission")
    private fun fullScanReport(): String {
        val b = StringBuilder("=== PEŁNY SKAN BLUETOOTH ===\n")
        b.append("Android API=").append(Build.VERSION.SDK_INT).append(" enabled=").append(try { btAdapter?.isEnabled } catch (_: Exception) { null }).append("\n")
        b.append("\nPAIRED / BONDED\n")
        try { (btAdapter?.bondedDevices ?: emptySet()).forEach { b.append(deviceLine(it)).append("\n") } } catch (e: Exception) { b.append("Error: ").append(e.message).append("\n") }
        b.append("\nCLASSIC DISCOVERY RESULTS (RSSI / class)\n"); classicFound.values.forEach { b.append(it).append("\n") }; if (classicFound.isEmpty()) b.append("Brak wyników ACTION_FOUND\n")
        b.append("\nBLE ADVERTISEMENTS (RSSI / UUID / manufacturer data)\n"); bleFound.values.forEach { b.append(it).append("\n") }; if (bleFound.isEmpty()) b.append("Brak odebranych reklam BLE\n")
        b.append("\nCONNECTED PROFILE PROXIES\n")
        fun profile(n: String, p: BluetoothProfile?) { b.append(n).append(" proxy=").append(if (p == null) "NOT_EXPOSED/NOT_READY" else "READY").append("\n"); if (p != null) try { p.connectedDevices.forEach { b.append("  ").append(deviceLine(it)).append(" state=").append(p.getConnectionState(it)).append("\n") } } catch (e: Exception) { b.append("  error=").append(e.message).append("\n") } }
        profile("HEADSET (HFP/HSP API)", btHeadset); profile("A2DP", btA2dp); profile("LE_AUDIO", btLeAudio)
        b.append("\nANDROID AUDIO ENDPOINTS\n")
        try { audioManager.getDevices(AudioManager.GET_DEVICES_ALL).forEach { d -> b.append("id=").append(d.id).append(" name=").append(d.productName).append(" type=").append(typeName(d)).append(" source=").append(d.isSource).append(" sink=").append(d.isSink).append(" rates=").append(d.sampleRates?.contentToString()).append(" channels=").append(d.channelCounts?.contentToString()).append(" encodings=").append(d.encodings?.contentToString()).append("\n") } } catch (e: Exception) { b.append("Audio error: ").append(e.message).append("\n") }
        if (Build.VERSION.SDK_INT >= 31) try { b.append("\nCOMMUNICATION DEVICES\n"); audioManager.availableCommunicationDevices.forEach { b.append(it.id).append(" ").append(it.productName).append(" ").append(typeName(it)).append("\n") }; b.append("Active=").append(audioManager.communicationDevice?.let { typeName(it) } ?: "none") } catch (e: Exception) { b.append("Communication API: ").append(e.message) }
        b.append("\n\nUWAGI\nClassic discovery i BLE scan to różne mechanizmy. Urządzenie połączone może nie nadawać reklam i nie pojawić się w ACTION_FOUND. Android nie ujawnia aplikacji wszystkich profili systemowych. Usługi GATT wymagają osobnego połączenia; skan nie łączy się automatycznie z obcymi urządzeniami.")
        return b.toString()
    }
    @Suppress("MissingPermission")
    private fun deviceLine(d: BluetoothDevice): String {
        val address = try { d.address } catch (_: Exception) { "permission-denied" }
        val masked = if (address.length >= 5) "**:**:**:**:" + address.takeLast(5) else address
        val name = try { d.name ?: "(bez nazwy)" } catch (_: Exception) { "(brak uprawnień do nazwy)" }
        val bond = try { d.bondState } catch (_: Exception) { -1 }
        val type = try { d.type } catch (_: Exception) { -1 }
        val bondText = when (bond) { BluetoothDevice.BOND_BONDED -> "BONDED"; BluetoothDevice.BOND_BONDING -> "BONDING"; BluetoothDevice.BOND_NONE -> "NONE"; else -> "UNKNOWN($bond)" }
        return "name=$name address=$masked bond=$bondText deviceType=$type"
    }

    private fun buildBluetoothProfileSnapshot(): String {
        val b = StringBuilder()
        b.append("HFP/HSP proxy=").append(if (btHeadset == null) "NULL" else "READY").append("\\n")
        b.append("A2DP proxy=").append(if (btA2dp == null) "NULL" else "READY").append("\\n")
        b.append("LE Audio proxy=").append(if (btLeAudio == null) "NULL" else "READY").append("\\n")
        return b.toString()
    }

    private fun showBluetoothReport(report: String) {
        runOnUiThread {
            android.app.AlertDialog.Builder(this)
                .setTitle("Bluetooth – szczegółowa diagnostyka")
                .setMessage(report)
                .setPositiveButton("OK", null)
                .setNeutralButton("UDOSTĘPNIJ LOG") { _, _ -> exportLog.launch("FX4CR-Bluetooth-diagnostics.txt") }
                .show()
        }
    }

    private fun styleInstrumentSlider(slider: SeekBar) {
        val trackHeight = dp(6)
        val track = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(3).toFloat()
            setColor(android.graphics.Color.rgb(58, 66, 74))
        }
        val progress = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(3).toFloat()
            setColor(android.graphics.Color.rgb(0, 160, 145))
        }
        slider.progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
            track,
            android.graphics.drawable.ClipDrawable(progress, android.view.Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)
        )).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        slider.thumb = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(4).toFloat()
            setColor(android.graphics.Color.rgb(0, 175, 158))
            setSize(dp(30), dp(18))
        }
        slider.thumbOffset = dp(15)
        slider.setPadding(dp(15), dp(13), dp(15), dp(13))
        slider.minimumHeight = dp(42)
    }

    private fun dp(v:Int) = (v * resources.displayMetrics.density).toInt()
    private fun requestPermission() {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) p.add(Manifest.permission.BLUETOOTH_CONNECT)
        val missing = p.filter { ContextCompat.checkSelfPermission(this,it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startCapture() else permission.launch(missing.toTypedArray())
    }
    private fun typeName(d:AudioDeviceInfo):String {
        val t = when(d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mikrofon telefonu"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "głośnik telefonu"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO / HFP / HSP"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio Headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Audio Speaker"
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> "Bluetooth LE Audio Broadcast"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "zestaw przewodowy"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB audio"
            else -> "typ ${d.type}"
        }
        return "ID ${d.id} • ${d.productName} • $t"
    }
    private fun matchesSavedInput(device: AudioDeviceInfo, savedName: String): Boolean {
        if (typeName(device) == savedName) return true
        val parts = savedName.split(" • ")
        if (parts.size < 3) return false
        val savedProduct = parts[1].trim()
        val savedType = parts.last().trim()
        val currentType = typeName(device).substringAfterLast(" • ").trim()
        return device.productName.toString().trim().equals(savedProduct, ignoreCase = true) &&
            currentType.equals(savedType, ignoreCase = true)
    }
    private fun matchesSavedOutput(device: AudioDeviceInfo, savedName: String): Boolean {
        if (savedName.isBlank()) return false
        if (typeName(device) == savedName) return true
        val parts = savedName.split(" • ")
        if (parts.size < 3) return false
        val savedProduct = parts[1].trim()
        val savedType = parts.last().trim()
        val currentType = typeName(device).substringAfterLast(" • ").trim()
        return device.productName.toString().trim().equals(savedProduct, ignoreCase = true) &&
            currentType.equals(savedType, ignoreCase = true)
    }
    private fun deviceDiagnostics(): String {
        val all = audioManager.getDevices(AudioManager.GET_DEVICES_ALL).toList()
        fun describe(d: AudioDeviceInfo): String {
            val role = when { d.isSource && d.isSink -> "WEJŚCIE + WYJŚCIE"; d.isSource -> "WEJŚCIE"; d.isSink -> "WYJŚCIE"; else -> "BRAK ROLI" }
            val rates = d.sampleRates?.joinToString() ?: "brak danych"
            val channels = d.channelCounts?.joinToString() ?: "brak danych"
            val enc = d.encodings?.joinToString() ?: "brak danych"
            return typeName(d) + "\\n  rola=" + role + ", type=" + d.type + ", source=" + d.isSource + ", sink=" + d.isSink + "\\n  sampleRates=[" + rates + "]\\n  channelCounts=[" + channels + "]\\n  encodings=[" + enc + "]"
        }
        val inputsText = all.filter { it.isSource }.joinToString("\\n\\n") { describe(it) }.ifEmpty { "Brak wejść" }
        val outputsText = all.filter { it.isSink }.joinToString("\\n\\n") { describe(it) }.ifEmpty { "Brak wyjść" }
        val comm = if (Build.VERSION.SDK_INT >= 31) audioManager.availableCommunicationDevices.joinToString("\\n\\n") { describe(it) }.ifEmpty { "Brak urządzeń komunikacyjnych" } else "API poniżej 31"
        return "WEJŚCIA AUDIO\\n" + inputsText + "\\n\\nWYJŚCIA AUDIO\\n" + outputsText + "\\n\\nURZĄDZENIA KOMUNIKACYJNE\\n" + comm
    }

    private fun isFx4Endpoint(device: AudioDeviceInfo): Boolean {
        val name = device.productName.toString().uppercase(Locale.ROOT)
        val compact = name.filter { it.isLetterOrDigit() }
        return Regex("FX[-_ ]?4").containsMatchIn(name) || compact.contains("FX4")
    }

    private fun refreshDevices() {
        val all=audioManager.getDevices(AudioManager.GET_DEVICES_ALL).toList()
        val newInputs=all.filter{it.isSource}.sortedWith(
            compareBy<AudioDeviceInfo> { !isFx4Endpoint(it) }
                .thenBy { it.productName.toString().uppercase(Locale.ROOT) }
                .thenBy { it.id }
        )
        val newOutputs=all.filter{it.isSink}
        val signature=(newInputs.map { "${it.id}:${it.type}:${it.productName}" } + listOf("|") + newOutputs.map { "${it.id}:${it.type}:${it.productName}" }).joinToString(";")
        if (signature == lastAudioDeviceSignature) return
        lastAudioDeviceSignature=signature
        inputs=newInputs
        outputs=newOutputs
        logEvent("BT_AUDIO_ENDPOINTS_CHANGED inputs=${inputs.size} outputs=${outputs.size}")
        runOnUiThread {
            restoringDeviceSelection = true
            inputSpinner.adapter=object : ArrayAdapter<AudioDeviceInfo>(this, android.R.layout.simple_spinner_dropdown_item, inputs) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View = styledDeviceView(position, convertView)
                override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View = styledDeviceView(position, convertView)
                private fun styledDeviceView(position: Int, convertView: View?): View {
                    val v = (convertView as? TextView) ?: TextView(this@MainActivity).apply { setPadding(dp(12), dp(10), dp(12), dp(10)); textSize = 14f }
                    v.setTextColor(android.graphics.Color.rgb(235,239,244))
                    v.setBackgroundColor(android.graphics.Color.rgb(24,28,34))
                    val device = getItem(position)!!
                    val name = typeName(device)
                    // Keep every FX-4 endpoint at the top and emphasize the complete row,
                    // not only the matching substring, in both collapsed and expanded spinner states.
                    val isFx4 = isFx4Endpoint(device)
                    v.typeface = android.graphics.Typeface.create(
                        "sans-serif",
                        if (isFx4) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
                    )
                    v.text = name
                    return v
                }
            }
            outputSpinner.adapter=object : ArrayAdapter<AudioDeviceInfo>(this, android.R.layout.simple_spinner_dropdown_item, outputs) {
                private fun styledDeviceView(position: Int, convertView: View?): View {
                    val v = (convertView as? TextView) ?: TextView(this@MainActivity).apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
                    v.textSize = 14f
                    v.setTextColor(android.graphics.Color.rgb(235,239,244))
                    v.setBackgroundColor(android.graphics.Color.rgb(24,28,34))
                    v.text = typeName(getItem(position)!!)
                    return v
                }
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View = styledDeviceView(position, convertView)
                override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View = styledDeviceView(position, convertView)
            }
            val inId=prefs.getInt("inputId", -1); val outId=prefs.getInt("outputId", -1)
            val inName=prefs.getString("inputName", "") ?: ""; val outName=prefs.getString("outputName", "") ?: ""
            val inIndex = if (inName.isNotBlank()) inputs.indexOfFirst { matchesSavedInput(it, inName) }.takeIf { it >= 0 }
                else inputs.indexOfFirst { it.id == inId }.takeIf { it >= 0 }
            val savedOutputIndex=outputs.indexOfFirst{typeName(it)==outName}.takeIf{it>=0} ?: outputs.indexOfFirst{it.id==outId}.takeIf{it>=0}
            val outIndex=if(outName.isBlank() && outId<0) outputs.indexOfFirst{it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER}.takeIf{it>=0} ?: savedOutputIndex else savedOutputIndex
            if (inName.isNotBlank() && inIndex == null) {
                logEvent("SAVED_INPUT_WAIT exactDevice=$inName; default microphone must not be used")
                inputSpinner.isEnabled = false
            } else {
                inputSpinner.isEnabled = true
                inIndex?.let{inputSpinner.setSelection(it)}
            }
            outIndex?.let{outputSpinner.setSelection(it)} ?: outputs.indexOfFirst{it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER}.takeIf{it>=0}?.let{outputSpinner.setSelection(it)}
            status.text="Wykryto ${inputs.size} wejść i ${outputs.size} wyjść audio."
            handler.post { restoringDeviceSelection = false }
        }
    }
    private fun loadSettings() {
        maxHz = prefs.getInt("maxHz", 3000).coerceIn(1, 5000)
        playback = prefs.getBoolean("playback", false)
        playbackGain = prefs.getInt("gain", 20).coerceIn(1, 40)
        recoveryEnabled = true
        waterfallGainDb = prefs.getInt("waterfallGainDb", 15).coerceIn(0, 40)
        minHz = prefs.getInt("minHz", 0).coerceIn(0, 4999)
        waterfallSpeed = prefs.getFloat("waterfallSpeed", 0.5f).coerceIn(0.1f, 1.0f)
        logEvent("SETTINGS_LOADED maxHz=$maxHz playback=$playback playbackGain=$playbackGain recovery=$recoveryEnabled waterfallGainDb=$waterfallGainDb inputId=${prefs.getInt("inputId", -1)} outputId=${prefs.getInt("outputId", -1)}")
    }
    private fun updateLinkStatus(connected: Boolean) {
        if (!::linkStatus.isInitialized) return
        linkStatus.text = if (connected) "LINK OK" else "NO LINK"
        linkStatus.setBackgroundColor(if (connected) android.graphics.Color.rgb(35, 145, 75) else android.graphics.Color.rgb(190, 45, 45))
    }

    // Quality percentage is derived from PCM continuity/read timing, never Bluetooth RSSI.
    private fun updateBluetoothQualityUi() {
        if (!::btQualityBar.isInitialized || !::btQualityLabel.isInitialized) return
        if (!btAudioInputActive) {
            btQualityBar.progress = 0
            btQualityLabel.text = ""
            val fresh = lastPositiveReadAt > 0L && android.os.SystemClock.elapsedRealtime() - lastPositiveReadAt < 1500L
            updateLinkStatus(running && fresh)
            return
        }
        val age = if (btLastGoodReadAt == 0L) Long.MAX_VALUE else android.os.SystemClock.elapsedRealtime() - btLastGoodReadAt
        val score = when { age > 1200 -> 0; age > 600 -> min(btAudioQuality, 20); age > 300 -> min(btAudioQuality, 45); else -> btAudioQuality }
        btQualityBar.progress = score
        updateLinkStatus(running && btLastGoodReadAt > 0L && age < 1200L)
        val color = when { score >= 75 -> android.graphics.Color.rgb(35, 165, 85); score >= 45 -> android.graphics.Color.rgb(220, 165, 35); else -> android.graphics.Color.rgb(210, 55, 55) }
        if (Build.VERSION.SDK_INT >= 21) btQualityBar.progressTintList = android.content.res.ColorStateList.valueOf(color)
        btQualityLabel.setTextColor(color)
        btQualityLabel.text = if (score < 45) "⚠ Audio link unstable • jakość strumienia PCM: $score%" else "Bluetooth audio • jakość strumienia PCM: $score%"
    }

    private fun saveSettings() {
        prefs.edit()
            .putInt("inputId", inputs.getOrNull(inputSpinner.selectedItemPosition)?.id ?: -1)
            .putInt("outputId", outputs.getOrNull(outputSpinner.selectedItemPosition)?.id ?: -1)
            .putString("inputName", inputs.getOrNull(inputSpinner.selectedItemPosition)?.let { typeName(it) } ?: "")
            .putString("outputName", outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { typeName(it) } ?: "")
            .putInt("maxHz", maxHz.coerceIn(0, 5000))
            .putBoolean("playback", playback)
            .putInt("gain", playbackGain)
            .putBoolean("recovery", true)
            .putInt("waterfallGainDb", waterfallGainDb)
            .putInt("minHz", minHz.coerceIn(0, maxHz.coerceAtLeast(1) - 1))
            .putFloat("waterfallSpeed", waterfallSpeed.coerceIn(0.1f, 1.0f))
            .apply()
        logEvent("SETTINGS_SAVED maxHz=$maxHz playback=$playback playbackGain=$playbackGain recovery=$recoveryEnabled waterfallGainDb=$waterfallGainDb")
    }
    private fun applyOutputRoute(device: AudioDeviceInfo) {
        val track = player
        if (track == null) { logEvent("OUTPUT_ROUTE_DEFERRED no AudioTrack yet requested=" + typeName(device)); return }
        try {
            val accepted = track.setPreferredDevice(device)
            val actual = track.routedDevice
            logEvent("OUTPUT_ROUTE_REQUEST requested=" + typeName(device) + " accepted=" + accepted + " actual=" + (actual?.let { typeName(it) } ?: "NULL/UNKNOWN"))
            status.text = "Wyjście żądane: " + typeName(device) + " • accepted=" + accepted + " • faktyczne: " + (actual?.let { typeName(it) } ?: "niepotwierdzone")
            handler.postDelayed({
                val verified = track.routedDevice
                logEvent("OUTPUT_ROUTE_VERIFY requested=" + typeName(device) + " actual=" + (verified?.let { typeName(it) } ?: "NULL/UNKNOWN"))
                if (player === track) status.text = "Wyjście: " + (verified?.let { typeName(it) } ?: "Android nie raportuje trasy")
            }, 900)
        } catch (e: Exception) {
            logEvent("OUTPUT_ROUTE_EXCEPTION " + e.javaClass.simpleName + ": " + e.message)
            status.text = "Błąd zmiany wyjścia: " + e.message
        }
    }
    private fun updatePlaybackRoute() {
        if (!running) return
        if (!playback) { try { player?.pause(); player?.flush(); player?.release() } catch (_:Exception) {}; player=null; playbackWorker?.interrupt(); playbackWorker=null; playbackQueue.clear(); return }
        val selectedDevice = outputs.getOrNull(outputSpinner.selectedItemPosition)
        if (player != null && selectedDevice != null) { applyOutputRoute(selectedDevice); return }
        if (player==null) {
            try {
                val min=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(min>0) player=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(max(min*2,rate/4)).setTransferMode(AudioTrack.MODE_STREAM).build().also { outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { d -> selectedOutputId=d.id; val ok=it.setPreferredDevice(d); runOnUiThread { status.text="Żądane wyjście: ${typeName(d)} • preferred=${if(ok) "OK" else "odrzucone"}" } }; it.setVolume(1.0f); it.play(); logEvent("PLAYBACK_TRACK_STARTED session=$sessionId state=${it.state} playState=${it.playState} requested=${outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { d -> typeName(d) } ?: "none"} preferred=${it.preferredDevice?.let { d -> typeName(d) } ?: "null"}"); if(running) startPlaybackWorker(it); it.addOnRoutingChangedListener({ changed -> logEvent("OUTPUT_ROUTING_CALLBACK session=$sessionId routed=${changed.routedDevice?.let { d -> typeName(d) } ?: "NULL/UNKNOWN"}") }, handler); handler.postDelayed({ val actual=it.routedDevice; logEvent("PLAYBACK_ROUTE_CHECK session=$sessionId actual=${actual?.let { d -> typeName(d) } ?: "null"}"); runOnUiThread { status.text="Wyjście odsłuchu: ${actual?.let{dev->typeName(dev)} ?: "brak raportowanego urządzenia"}" } },700) }
            } catch(e:Exception) { runOnUiThread { status.text="Błąd odsłuchu: ${e.message}" } }
        }
    }
    private fun startCapture() {
        audioStartRequested = true
        autoRecoverWanted = true
        handler.removeCallbacks(linkRecoveryTicker)
        handler.removeCallbacks(autoBluetoothScanTicker)
        handler.removeCallbacks(autoBluetoothScanStop)
        stopFullBluetoothScan()
        stopCapture()
        audioStartRequested = true
        val session = sessionId + 1
        sessionId = session
        val savedInputName = selectedInputName.ifBlank { prefs.getString("inputName", "") ?: "" }
        val selectedIndex = if (savedInputName.isNotBlank()) inputs.indexOfFirst { matchesSavedInput(it, savedInputName) }
            else inputSpinner.selectedItemPosition.takeIf { it in inputs.indices } ?: -1
        val input = inputs.getOrNull(selectedIndex) ?: run {
            audioStartRequested = false
            updateLinkStatus(false)
            status.text = "NO LINK • oczekuję na powrót wybranego wejścia: " + savedInputName
            handler.removeCallbacks(linkRecoveryTicker)
            handler.postDelayed(linkRecoveryTicker, 4000)
            return
        }
        if (selectedIndex >= 0) inputSpinner.setSelection(selectedIndex)
        // Persist the selected endpoint at the moment Start is pressed, even when the spinner
        // was already on its default item and Android did not emit a selection callback.
        selectedInputName = typeName(input)
        val savedOutputName = selectedOutputName.ifBlank { prefs.getString("outputName", "") ?: "" }
        val outputIndex = if (savedOutputName.isNotBlank()) outputs.indexOfFirst { matchesSavedOutput(it, savedOutputName) }
            else outputSpinner.selectedItemPosition.takeIf { it in outputs.indices } ?: -1
        val output:AudioDeviceInfo? = outputs.getOrNull(outputIndex)
        if (playback && output == null) {
            audioStartRequested = false
            updateLinkStatus(false)
            waterfall.setLinkLost(true)
            status.text = "NO LINK • oczekuję na powrót wybranego wyjścia audio: $savedOutputName"
            handler.removeCallbacks(linkRecoveryTicker)
            handler.postDelayed(linkRecoveryTicker, 4000)
            return
        }
        if (selectedOutputName.isBlank() && output != null) selectedOutputName = typeName(output)
        if (output != null) outputSpinner.setSelection(outputIndex)
        prefs.edit().putString("inputName", selectedInputName).putInt("inputId", input.id)
            .putString("outputName", selectedOutputName).putInt("outputId", output?.id ?: -1).apply()
        waterfall.setLinkLost(false)
        totalSamples=0L; lastReadCompletedAt=0L; readInProgressSince=0L
        lastPositiveReadAt=0L; captureStartedAt=0L
        logEvent("START session=$session input=" + typeName(input) + " output=" + (output?.let { typeName(it) } ?: "none") + " playback=" + playback)
        try {
            if(input.type==AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                // Restore the SCO startup sequence from the proven 0.8.0 implementation:
                // request SCO, then allow the Android Bluetooth audio route to settle for 1200 ms
                // before creating AudioRecord. Do not treat isBluetoothScoOn as proof of PCM readiness.
                oldMode=audioManager.mode
                audioManager.mode=AudioManager.MODE_IN_COMMUNICATION
                pendingScoInput = input
                pendingScoOutput = output
                scoRequestedSession = session
                @Suppress("DEPRECATION") audioManager.startBluetoothSco()
                @Suppress("DEPRECATION") audioManager.isBluetoothScoOn=true
                sco=true
                logEvent("SCO_START_REQUEST session=$session mode=${audioManager.mode} scoOn=${audioManager.isBluetoothScoOn} waitingForBroadcast=true")
                status.text="Uruchamianie Bluetooth SCO/HFP – oczekiwanie na potwierdzenie połączenia…"
                handler.removeCallbacks(scoTimeout)
                handler.postDelayed(scoTimeout,8000)
            } else createRecorder(input,output,session)
        } catch(e:Exception) {
            logEvent("START_EXCEPTION session=$session ${e.javaClass.simpleName}: ${e.message}")
            status.text="Błąd audio: ${e.message}"
            if(session==sessionId) stopCapture()
        }
    }

    private fun createRecorder(input:AudioDeviceInfo, output:AudioDeviceInfo?, session:Long) {
        if(session != sessionId || isFinishing) { logEvent("CREATE_RECORDER_ABORT stale session=$session current=$sessionId"); return }
        val r=16000
        val encoding=AudioFormat.ENCODING_PCM_16BIT
        val min=AudioRecord.getMinBufferSize(r,AudioFormat.CHANNEL_IN_MONO,encoding)
        val bufferBytes=max(min*2,r*2)
        logEvent("RECORDER_CONFIG session=$session rate=$r encoding=PCM16 minBuffer=$min")
        if(min<=0) {
            logEvent("RECORDER_CREATE_FAILED session=$session minBufferSize=$min")
            status.text="Android nie obsługuje konfiguracji 16 kHz PCM16 (kod $min)."
            if(session==sessionId) stopCapture()
            return
        }
        val rec=try {
            AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(r).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(encoding).build())
                .setBufferSizeInBytes(bufferBytes).build()
        } catch(e:Exception) {
            logEvent("RECORDER_CREATE_FAILED session=$session ${e.javaClass.simpleName}: ${e.message}")
            status.text="Błąd tworzenia AudioRecord: " + e.message
            if(session==sessionId) stopCapture()
            return
        }
        if(rec.state!=AudioRecord.STATE_INITIALIZED) {
            logEvent("RECORDER_CREATE_FAILED session=$session state=${rec.state} rate=$r PCM16")
            rec.release(); status.text="AudioRecord nie został zainicjalizowany."
            if(session==sessionId) stopCapture()
            return
        }
        val preferred=rec.setPreferredDevice(input)
        logEvent("RECORDER_PREFERRED_DEVICE session=$session requested=${typeName(input)} accepted=$preferred")
        rate=r
        btAudioInputActive = input.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        btAudioQuality = 0
        btLastGoodReadAt = 0L
        btPreviousReadStartAt = 0L
        btSilentSamplesRun = 0L
        handler.removeCallbacks(btQualityTicker)
        if (btAudioInputActive) handler.post(btQualityTicker)
        updateBluetoothQualityUi()
        try {
            if(session != sessionId) { rec.release(); logEvent("RECORDER_RELEASE stale-before-start session=$session"); return }
            recorder=rec
            logEvent("RECORDER_CREATED session=$session rate=$rate state=${rec.state} bufferBytes=$bufferBytes")
            rec.startRecording()
            if(rec.recordingState!=AudioRecord.RECORDSTATE_RECORDING) error("AudioRecord nie rozpoczął nagrywania")
            if(session != sessionId) { try { rec.stop() } catch(_:Exception) {}; rec.release(); return }

            if (input.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                // Do not read a single sample until Android confirms that the actual
                // AudioRecord route is the exact Bluetooth endpoint selected by Start.
                status.text = "Weryfikuję wejście Bluetooth — mikrofon telefonu jest zablokowany…"
                handler.postDelayed({
                    if (session != sessionId || recorder !== rec || isFinishing) return@postDelayed
                    val actual = rec.routedDevice
                    if (actual == null || !matchesSavedInput(actual, selectedInputName)) {
                        logEvent("BT_ROUTE_VERIFY_FAILED session=$session requested=$selectedInputName actual=${actual?.let { typeName(it) } ?: "NULL/UNKNOWN"}; refusing microphone fallback")
                        updateLinkStatus(false)
                        waterfall.setLinkLost(true)
                        status.text = "NO LINK • nie potwierdzono wejścia Bluetooth; mikrofon telefonu zablokowany."
                        stopCapture()
                    } else {
                        logEvent("BT_ROUTE_VERIFY_OK session=$session actual=${typeName(actual)}")
                        activateCapture(rec,input,output,session,bufferBytes)
                    }
                }, 700)
            } else {
                activateCapture(rec,input,output,session,bufferBytes)
            }
        } catch(e:Exception) {
            logEvent("RECORDER_START_EXCEPTION session=$session ${e.javaClass.simpleName}: ${e.message}")
            status.text="Błąd startu: " + e.message
            if(session==sessionId) stopCapture()
        }
    }

    private fun activateCapture(rec:AudioRecord, input:AudioDeviceInfo, output:AudioDeviceInfo?, session:Long, bufferBytes:Int) {
        if (session != sessionId || recorder !== rec || isFinishing) {
            logEvent("ACTIVATE_CAPTURE_ABORT stale session=$session current=$sessionId")
            return
        }
        running=true
        waterfall.setLinkLost(false)
        captureStartedAt = android.os.SystemClock.elapsedRealtime()
        lastPositiveReadAt = 0L
        waterfall.sampleRate=rate
        routeWatchActive=true
        handler.removeCallbacks(routeWatch)
        handler.post(routeWatch)
        logEvent("CAPTURE_STARTED session=$session rate=$rate recordingState=${rec.recordingState} route=${rec.routedDevice?.let { typeName(it) } ?: "NULL/UNKNOWN"} mode=${audioManager.mode}")
        startCatForAudioInput(input, session)
        rec.addOnRoutingChangedListener({ changed ->
            val routed = changed.routedDevice
            logEvent("INPUT_ROUTING_CALLBACK session=$session routed=${routed?.let { typeName(it) } ?: "NULL/UNKNOWN"}")
            if (routed == null || !matchesSavedInput(routed, selectedInputName)) {
                logEvent("INPUT_ROUTING_CALLBACK_REJECT session=$session actual=${routed?.let { typeName(it) } ?: "NULL/UNKNOWN"} expected=$selectedInputName")
                if (session == sessionId && running) {
                    updateLinkStatus(false)
                    waterfall.setLinkLost(true)
                    status.text = "NO LINK • trasa wejściowa utracona; przechwytywanie zatrzymane."
                    stopCapture()
                }
            }
        }, handler)
        status.text="RECORDING • ${typeName(input)} • $rate Hz • wejście potwierdzone"
        playbackQueue.clear()
        fftQueue.clear()
        if(fftWorker?.isAlive != true) fftWorker=Thread { fftLoop() }.apply { name="FX4CR-FFT"; start() }
        worker=Thread { captureLoop(session,rec) }.apply { name="FX4CR-Capture"; start() }
        if (playback) updatePlaybackRoute()
        diagnosticActive=true
        handler.removeCallbacks(diagnostic)
        handler.post(diagnostic)
    }

    private fun offerLatest(queue: ArrayBlockingQueue<ShortArray>, data: ShortArray) {
        val copy = data.copyOf()
        if (!queue.offer(copy)) { queue.poll(); queue.offer(copy) }
    }

    private fun captureLoop(session:Long, activeRecorder:AudioRecord) {
        val chunk=ShortArray(1024)
        var total=0L
        var readNumber=0L
        while(running && session==sessionId) {
            val readStart=android.os.SystemClock.elapsedRealtime()
            readInProgressSince=readStart
            val n=try { activeRecorder.read(chunk,0,chunk.size,AudioRecord.READ_BLOCKING) }
                catch(e:Exception) { if(running && session==sessionId) logEvent("READ_EXCEPTION session=$session ${e.javaClass.simpleName}: ${e.message}"); -1 }
            val readEnd=android.os.SystemClock.elapsedRealtime()
            readInProgressSince=0L; lastReadCompletedAt=readEnd; readNumber++
            val duration=readEnd-readStart
            if(duration>250 || n<=0 || readNumber==1L || readNumber%50L==0L)
                logEvent("READ_RESULT session=$session seq=$readNumber n=$n durationMs=$duration totalBefore=$total state=${activeRecorder.state}/${activeRecorder.recordingState} route=${activeRecorder.routedDevice?.let { typeName(it) } ?: "null"}")
            if(n>0) {
                lastPositiveReadAt = readEnd
                if (btAudioInputActive) {
                    // Inspect actual PCM content as well as read timing. A quick AudioRecord.read()
                    // may only drain buffered samples, so its execution time alone is not a link metric.
                    val previousStart = btPreviousReadStartAt
                    val expectedMs = max(1L, (n.toLong() * 1000L) / rate.coerceAtLeast(1))
                    val intervalMs = if (previousStart == 0L) expectedMs else readStart - previousStart
                    var silentRun = btSilentSamplesRun
                    var maxSilentRun = silentRun
                    var nearZero = 0
                    for (i in 0 until n) {
                        if (abs(chunk[i].toInt()) <= 2) {
                            silentRun++
                            nearZero++
                            if (silentRun > maxSilentRun) maxSilentRun = silentRun
                        } else {
                            silentRun = 0L
                        }
                    }
                    btSilentSamplesRun = silentRun
                    val silentMs = maxSilentRun * 1000L / rate.coerceAtLeast(1)
                    val silentRatio = nearZero.toFloat() / n.coerceAtLeast(1)
                    val timingScore = when {
                        previousStart == 0L -> 70
                        intervalMs <= expectedMs * 2 -> 100
                        intervalMs <= expectedMs * 3 -> 65
                        intervalMs <= expectedMs * 5 -> 25
                        else -> 0
                    }
                    val pcmScore = when {
                        silentMs >= 1200L -> 0
                        silentMs >= 600L -> 10
                        silentMs >= 300L -> 25
                        silentMs >= 180L && silentRatio > 0.90f -> 45
                        silentRatio > 0.98f -> 65
                        else -> 100
                    }
                    val readScore = min(timingScore, pcmScore)
                    btAudioQuality = when {
                        readScore < btAudioQuality -> readScore
                        else -> min(100, btAudioQuality + max(1, (readScore - btAudioQuality) / 6))
                    }
                    btPreviousReadStartAt = readStart
                    btLastGoodReadAt = readEnd
                    if (readScore < 65 || readNumber % 10L == 0L) {
                        logEvent("BT_QUALITY session=$session score=$btAudioQuality timing=$timingScore pcm=$pcmScore silentMs=$silentMs silentRatio=$silentRatio intervalMs=$intervalMs expectedMs=$expectedMs")
                    }
                    handler.post { updateBluetoothQualityUi() }
                }
                total+=n; totalSamples=total
                val pcm=chunk.copyOf(n)
                var sum=0.0; var peak=0; var minSample=Short.MAX_VALUE.toInt(); var maxSample=Short.MIN_VALUE.toInt(); var nonZero=0
                for(i in 0 until n) {
                    val sample=pcm[i].toInt()
                    sum+=sample.toDouble()*sample
                    peak=max(peak,abs(sample))
                    minSample=min(minSample,sample)
                    maxSample=max(maxSample,sample)
                    if(sample!=0) nonZero++
                }
                val rms=sqrt(sum/n).toInt()
                val db=if(rms==0)-120.0 else 20*log10(rms/32768.0)
                val routed=activeRecorder.routedDevice
                val preferred=activeRecorder.preferredDevice
                if(readNumber==1L || readNumber%50L==0L) logEvent("PCM_DIAG session=$session seq=$readNumber n=$n min=$minSample max=$maxSample nonZero=$nonZero rms=$rms peak=$peak requestedPreferred=${preferred?.let { typeName(it) } ?: "NULL"} actualRoute=${routed?.let { typeName(it) } ?: "NULL"}")
                offerLatest(fftQueue,pcm)
                if(playback) offerLatest(playbackQueue,pcm)
                if(total==n.toLong() || total % 8192L < n) logEvent("CAPTURE session=$session samples=$total read=$n rate=$rate format=PCM16 recorder=${activeRecorder.state}/${activeRecorder.recordingState}")
                runOnUiThread { levels.text="Próbki: $total  RMS: $rms  PEAK: $peak  " + "%.1f".format(java.util.Locale.US,db) + " dBFS\nPCM MIN: $minSample  MAX: $maxSample  NIEZEROWE: $nonZero/$n\nWEJŚCIE: ${routed?.let { typeName(it) } ?: "NULL"}  PREFERRED: ${preferred?.let { typeName(it) } ?: "NULL"}" }
            } else if(n<0) {
                if (btAudioInputActive) { btAudioQuality = 0; handler.post { updateBluetoothQualityUi() } }
                logEvent("READ_ERROR session=$session code=$n state=${activeRecorder.state} recordingState=${activeRecorder.recordingState}")
                break
            }
        }
        logEvent("CAPTURE_THREAD_EXIT session=$session currentSession=$sessionId running=$running total=$total readSeq=$readNumber recorder=${activeRecorder.state}/${activeRecorder.recordingState}")
        if(running && session==sessionId) runOnUiThread { status.text="AudioRecord zakończył odczyt — sprawdź log." }
    }
    private fun fftLoop() {
        while(running || fftQueue.isNotEmpty()) {
            try { val samples=fftQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue; waterfall.addSamples(samples, samples.size) }
            catch(_:InterruptedException) { if(!running) break }
            catch(e:Exception) { logEvent("FFT_ERROR " + e.javaClass.simpleName + ": " + e.message) }
        }
        logEvent("FFT_THREAD_EXIT")
    }

    private fun startPlaybackWorker(track: AudioTrack) {
        if(playbackWorker?.isAlive == true) return
        playbackWorker=Thread {
            while(running) {
                try {
                    val samples=playbackQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val amplified=ShortArray(samples.size)
                    for(i in samples.indices) amplified[i]=(samples[i].toInt()*playbackGain).coerceIn(Short.MIN_VALUE.toInt(),Short.MAX_VALUE.toInt()).toShort()
                    val written=track.write(amplified,0,amplified.size,AudioTrack.WRITE_BLOCKING)
                    if(written<0) logEvent("ERROR AudioTrack.write=" + written)
                    else if(written>0 && playbackQueue.isEmpty()) logEvent("PLAYBACK_WRITE session=$sessionId samples=$written trackState=${track.state}/${track.playState} route=${track.routedDevice?.let { d -> typeName(d) } ?: "null"}")
                } catch(_:InterruptedException) { break }
                catch(e:Exception) { if(running) logEvent("PLAYBACK_ERROR " + e.javaClass.simpleName + ": " + e.message) }
            }
            logEvent("PLAYBACK_THREAD_EXIT")
        }.apply { name="FX4CR-Playback"; start() }
    }
    private fun setCatStatus(message: String) {
        if (!::frequencyLabel.isInitialized) return
        frequencyLabel.text = message
        frequencyLabel.textSize = 11f
        frequencyLabel.setTextColor(android.graphics.Color.WHITE)
        frequencyLabel.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL))
        frequencyLabel.letterSpacing = 0f
    }

    private fun setCatFrequency(rawHz: Long) {
        if (!::frequencyLabel.isInitialized) return
        val hz = if (rawHz in 100_000L until 1_000_000L) rawHz * 10L else rawHz
        frequencyLabel.text = "%d.%03d %03d".format(Locale.US, hz / 1_000_000L, (hz % 1_000_000L) / 1_000L, hz % 1_000L)
        frequencyLabel.textSize = 32f
        frequencyLabel.setTextColor(android.graphics.Color.rgb(50, 220, 135))
        frequencyLabel.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD))
        frequencyLabel.letterSpacing = 0.02f
        catFrequencyHz = hz
        if (::waterfall.isInitialized) waterfall.setRadioFrequency(hz)
    }

    private fun setCatMode(code: String) {
        if (!::modeLabel.isInitialized) return
        modeLabel.text = when (code.trim()) {
            "1" -> "LSB"; "2" -> "USB"; "3" -> "CW"; "4" -> "FM"; "5" -> "AM"
            "6" -> "FSK"; "7" -> "CW-R"; "8" -> "DATA"; "9" -> "FSK-R"; else -> "MD$code"
        }
        modeLabel.visibility = View.VISIBLE
        catModeCode = code.trim()
        if (::waterfall.isInitialized) {
            waterfall.setLsbMode(catModeCode == "1")
            waterfall.setRadioMode(when (catModeCode) {
                "1" -> "LSB"; "2" -> "USB"; "3" -> "CW"; "4" -> "FM"; "5" -> "AM"
                "6" -> "FSK"; "7" -> "CW-R"; "8" -> "DATA"; "9" -> "FSK-R"; else -> "MD$catModeCode"
            })
        }
    }

    @Suppress("MissingPermission")
    private fun findCatDeviceForInput(input: AudioDeviceInfo): BluetoothDevice? {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            logEvent("CAT_DEVICE_LOOKUP_DENIED missing=BLUETOOTH_CONNECT")
            return null
        }
        val bonded = try { btAdapter?.bondedDevices?.toList() ?: emptyList() }
            catch (e: Exception) { logEvent("CAT_BONDED_DEVICES_ERROR " + e.message); emptyList() }
        if (bonded.isEmpty()) return null
        val audioAddress = if (Build.VERSION.SDK_INT >= 28) input.address.trim() else ""
        if (audioAddress.isNotBlank()) {
            bonded.firstOrNull { it.address.equals(audioAddress, ignoreCase = true) }?.let {
                logEvent("CAT_DEVICE_MATCH method=address name=${it.name} address=${it.address}")
                return it
            }
        }
        val product = input.productName.toString().trim()
        val exact = bonded.firstOrNull { (try { it.name } catch (_: Exception) { null })?.trim()?.equals(product, ignoreCase = true) == true }
        if (exact != null) {
            logEvent("CAT_DEVICE_MATCH method=exact_name name=${exact.name} address=${exact.address} audioName=$product")
            return exact
        }
        if (product.length >= 5) {
            val normalized = product.filter { it.isLetterOrDigit() }
            val partial = bonded.firstOrNull { device ->
                val candidate = (try { device.name } catch (_: Exception) { null })?.filter { it.isLetterOrDigit() } ?: ""
                candidate.length >= 5 && normalized.isNotBlank() &&
                    (candidate.contains(normalized, ignoreCase = true) || normalized.contains(candidate, ignoreCase = true))
            }
            if (partial != null) {
                logEvent("CAT_DEVICE_MATCH method=normalized_name name=${partial.name} address=${partial.address} audioName=$product")
                return partial
            }
        }
        logEvent("CAT_DEVICE_NOT_FOUND audioName=$product audioAddress=$audioAddress bondedCount=${bonded.size}")
        return null
    }

    private fun startCatForAudioInput(audioInput: AudioDeviceInfo, session: Long) {
        disconnectCat()
        if (audioInput.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
            audioInput.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
            audioInput.type != AudioDeviceInfo.TYPE_BLE_HEADSET) {
            setCatStatus("CAT niedostępny dla wybranego wejścia")
            logEvent("CAT_AUTO_SKIP nonBluetoothInput=${typeName(audioInput)}")
            return
        }
        val device = try { findCatDeviceForInput(audioInput) } catch (e: Exception) {
            logEvent("CAT_AUTO_LOOKUP_ERROR ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (device == null) {
            setCatStatus("CAT: nie znaleziono sparowanego urządzenia")
            return
        }

        catSession = session
        catRunning = true
        setCatStatus("ŁĄCZENIE CAT…")
        logEvent("CAT_AUTO_START session=$session device=${device.name} address=${device.address}")

        catThread = Thread {
            while (catRunning && catSession == session && session == sessionId && running &&
                !Thread.currentThread().isInterrupted) {
                var socket: BluetoothSocket? = null
                var queryThread: Thread? = null
                val queryActive = java.util.concurrent.atomic.AtomicBoolean(false)
                try {
                    val activeSocket = device.createRfcommSocketToServiceRecord(catSppUuid)
                    socket = activeSocket
                    catSocket = activeSocket
                    activeSocket.connect()
                    if (!catRunning || catSession != session || session != sessionId || !running) break

                    logEvent("CAT_CONNECTED session=$session name=${device.name} address=${device.address}")
                    runOnUiThread {
                        if (catRunning && catSession == session) setCatStatus("OCZEKIWANIE NA CZĘSTOTLIWOŚĆ")
                    }

                    val catInput = activeSocket.inputStream
                    val output = activeSocket.outputStream
                    val lastRxAt = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
                    val queryNumber = java.util.concurrent.atomic.AtomicLong(0L)
                    queryActive.set(true)

                    // Polling runs independently from the blocking RFCOMM reader.
                    // Therefore a missing first reply never prevents the next FA/MD request.
                    queryThread = Thread {
                        while (queryActive.get() && catRunning && catSession == session &&
                            session == sessionId && running && !Thread.currentThread().isInterrupted) {
                            try {
                                val n = queryNumber.incrementAndGet()
                                output.write("FA;MD;".toByteArray(Charsets.US_ASCII))
                                output.flush()
                                if (n == 1L || n % 10L == 0L) {
                                    logEvent("CAT_QUERY session=$session n=$n commands=FA;MD;")
                                }
                                val silentMs = android.os.SystemClock.elapsedRealtime() - lastRxAt.get()
                                if (silentMs > 8000L) {
                                    logEvent("CAT_RX_WATCHDOG session=$session silenceMs=$silentMs reconnect=true")
                                    try { activeSocket.close() } catch (_: Exception) {}
                                    break
                                }
                                Thread.sleep(800L)
                            } catch (e: Exception) {
                                if (queryActive.get() && catRunning && catSession == session) {
                                    logEvent("CAT_QUERY_ERROR ${e.javaClass.simpleName}: ${e.message}")
                                }
                                try { activeSocket.close() } catch (_: Exception) {}
                                break
                            }
                        }
                    }.apply { name = "FX4CR-CAT-query"; isDaemon = true; start() }

                    val rx = StringBuilder()
                    val faPattern = Regex("FA\\s*([0-9]{6,11})", RegexOption.IGNORE_CASE)
                    val mdPattern = Regex("MD\\s*([0-9])", RegexOption.IGNORE_CASE)
                    var lastFrequencyHz = -1L
                    var lastMode = ""

                    while (catRunning && catSession == session && session == sessionId && running &&
                        !Thread.currentThread().isInterrupted) {
                        val value = catInput.read()
                        if (value < 0) throw java.io.IOException("RFCOMM stream closed")
                        lastRxAt.set(android.os.SystemClock.elapsedRealtime())
                        val c = value.toChar()
                        if (c == ';') {
                            val frame = rx.toString()
                            rx.setLength(0)
                            val fa = faPattern.find(frame)
                            if (fa != null) {
                                var hz = fa.groupValues[1].toLongOrNull()
                                // FX-4CR firmware may return the HF frequency with one
                                // omitted trailing zero (e.g. 715000 instead of 7150000).
                                if (hz != null && hz in 100_000L until 1_000_000L) hz *= 10L
                                if (hz != null && hz in 100_000L..999_999_999L) {
                                    if (hz != lastFrequencyHz) {
                                        logEvent("CAT_FREQUENCY session=$session query=${queryNumber.get()} hz=$hz")
                                        lastFrequencyHz = hz
                                    }
                                    val stableHz = hz
                                    runOnUiThread {
                                        if (catRunning && catSession == session && session == sessionId) {
                                            setCatFrequency(stableHz)
                                        }
                                    }
                                } else {
                                    logEvent("CAT_INVALID_FREQUENCY session=$session frame=${frame.take(48)}")
                                }
                            }
                            val md = mdPattern.find(frame)
                            if (md != null) {
                                val code = md.groupValues[1]
                                if (code != lastMode) {
                                    lastMode = code
                                    logEvent("CAT_MODE session=$session code=$code")
                                    runOnUiThread {
                                        if (catRunning && catSession == session && session == sessionId) setCatMode(code)
                                    }
                                }
                            }
                            if (frame.isNotBlank()) logEvent("CAT_RX session=$session data=${frame.take(80)}")
                        } else if (c.code != 13 && c.code != 10) {
                            rx.append(c)
                            if (rx.length > 128) rx.delete(0, rx.length - 64)
                        }
                    }
                } catch (e: Exception) {
                    if (catRunning && catSession == session && session == sessionId && running) {
                        logEvent("CAT_ERROR session=$session ${e.javaClass.simpleName}: ${e.message}")
                        runOnUiThread {
                            if (catRunning && catSession == session) setCatStatus("PONAWIAM CAT…")
                        }
                    }
                } finally {
                    queryActive.set(false)
                    try { queryThread?.interrupt() } catch (_: Exception) {}
                    try { socket?.close() } catch (_: Exception) {}
                    if (catSocket === socket) catSocket = null
                }

                if (catRunning && catSession == session && session == sessionId && running) {
                    runOnUiThread {
                        if (catRunning && catSession == session && session == sessionId) setCatStatus("PONAWIAM CAT…")
                    }
                    try { Thread.sleep(1200L) } catch (_: InterruptedException) { break }
                }
            }
            logEvent("CAT_WORKER_EXIT session=$session")
        }.apply { name = "FX4CR-CAT"; start() }
    }

    private fun disconnectCat() {
        catRunning = false
        catSession = 0L
        val socket = catSocket
        catSocket = null
        try { socket?.close() } catch (_: Exception) {}
        val thread = catThread
        catThread = null
        thread?.interrupt()
        catFrequencyHz = 0L
        catModeCode = ""
        if (::waterfall.isInitialized) { waterfall.setRadioFrequency(0L); waterfall.setLsbMode(false); waterfall.setRadioMode("USB") }
        if (::frequencyLabel.isInitialized) setCatStatus("OCZEKIWANIE NA CAT")
        if (::modeLabel.isInitialized) { modeLabel.text = ""; modeLabel.visibility = View.GONE }
    }

    private fun stopCapture() {
        val stoppingSession=sessionId
        sessionId++
        logEvent("STOP requested session=$stoppingSession nextSession=$sessionId running=$running SCO=$sco thread=" + Thread.currentThread().name)
        diagnosticActive=false; handler.removeCallbacks(diagnostic)
        pendingRecorderStart?.let { handler.removeCallbacks(it) }
        pendingRecorderStart=null
        handler.removeCallbacks(scoTimeout)
        handler.removeCallbacks(scoDisconnectRecovery)
        pendingScoInput = null
        pendingScoOutput = null
        scoRequestedSession = 0L
        running=false
        audioStartRequested = false
        disconnectCat()
        btAudioInputActive = false
        handler.removeCallbacks(btQualityTicker)
        updateBluetoothQualityUi()
        routeWatchActive=false; handler.removeCallbacks(routeWatch)
        try{recorder?.stop()}catch(_:Exception){}
        try{recorder?.release()}catch(_:Exception){}
        recorder=null
        try{player?.pause();player?.flush();player?.stop();player?.release()}catch(_:Exception){}
        player=null; worker?.interrupt(); worker=null; playbackWorker?.interrupt(); playbackWorker=null; fftWorker?.interrupt(); fftWorker=null; playbackQueue.clear(); fftQueue.clear()
        if(sco) {
            try{@Suppress("DEPRECATION") audioManager.isBluetoothScoOn=false; @Suppress("DEPRECATION") audioManager.stopBluetoothSco(); audioManager.mode=oldMode}catch(_:Exception){}
            sco=false
        }
        logEvent("STOP completed stoppedSession=$stoppingSession currentSession=$sessionId")
        updateLinkStatus(false)
        if (::waterfall.isInitialized) waterfall.setLinkLost(autoRecoverWanted && selectedInputName.contains("Bluetooth SCO", ignoreCase = true))
        if(::status.isInitialized) status.text = if (autoRecoverWanted) "NO LINK • oczekuję na ponowne połączenie z wybranym urządzeniem." else "Audio zatrzymane."
        if (autoRecoverWanted && !isFinishing) {
            handler.removeCallbacks(linkRecoveryTicker)
            handler.postDelayed(linkRecoveryTicker, 2500)
        }
        if (autoBluetoothScanEnabled && !autoRecoverWanted && ::status.isInitialized) {
            handler.removeCallbacks(autoBluetoothScanTicker)
            handler.postDelayed(autoBluetoothScanTicker, 3000)
        }
    }
    override fun onResume() {
        super.onResume()
        autoBluetoothScanEnabled = true
        handler.removeCallbacks(autoBluetoothRefreshTicker)
        handler.postDelayed(autoBluetoothRefreshTicker, 1000)
        if (!running && !audioStartRequested) {
            handler.removeCallbacks(autoBluetoothScanTicker)
            handler.postDelayed(autoBluetoothScanTicker, 3000)
        }
    }
    override fun onPause(){
        autoBluetoothScanEnabled = false
        handler.removeCallbacks(autoBluetoothRefreshTicker)
        handler.removeCallbacks(autoBluetoothScanTicker)
        handler.removeCallbacks(autoBluetoothScanStop)
        stopFullBluetoothScan()
        super.onPause()
    }
    override fun onDestroy(){
        autoRecoverWanted = false
        handler.removeCallbacks(linkRecoveryTicker)
        handler.removeCallbacks(scoDisconnectRecovery)
        disconnectCat()
        stopFullBluetoothScan()
        stopCapture()
        try { audioManager.unregisterAudioDeviceCallback(deviceCallback) } catch (_:Exception) {}
        if (scoReceiverRegistered) {
            try { unregisterReceiver(scoStateReceiver) } catch (_:Exception) {}
            scoReceiverRegistered = false
        }
        super.onDestroy()
    }

    private class WaterfallView(c:Context):View(c) {
        // FFT size is selected from BOTH displayed bandwidth and scroll speed.
        // Narrow zoom gets more frequency resolution; faster scrolling shortens
        // the analysis window to improve time response.
        @Volatile var speedMultiplier=0.5f
            set(value) { field=value.coerceIn(0.1f,1.0f); resetAnalysis() }
        @Volatile var sampleRate=16000
        @Volatile var minHz=0
            set(value) { field=value.coerceAtLeast(0); resetAnalysis() }
        @Volatile var maxHz=4000
            set(value) { field=value.coerceAtLeast(minHz+1); resetAnalysis() }
        @Volatile var gainDb=0
        @Volatile private var radioFrequencyHz=0L
        @Volatile private var lsbMode=false
        @Volatile private var radioMode="USB"
        @Volatile private var linkLost=false
        private val linkLostPaint=android.graphics.Paint().apply { color=android.graphics.Color.RED; strokeWidth=2f; isAntiAlias=false }
        private val rulerBackground=android.graphics.Paint().apply { color=android.graphics.Color.argb(218, 5, 15, 17) }
        private val rulerText=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color=android.graphics.Color.rgb(177, 225, 207); textAlign=android.graphics.Paint.Align.CENTER; typeface=android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        private val rulerTick=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=android.graphics.Color.rgb(88, 205, 157); strokeWidth=resources.displayMetrics.density }
        private val rulerMajorTick=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=android.graphics.Color.rgb(130, 239, 188); strokeWidth=1.5f*resources.displayMetrics.density }

        fun setRadioFrequency(hz:Long) { radioFrequencyHz=hz.coerceAtLeast(0L); postInvalidate() }
        fun setLsbMode(lsb:Boolean) { lsbMode=lsb; postInvalidate() }
        fun setRadioMode(mode:String) { radioMode=mode; postInvalidate() }

        fun setLinkLost(lost:Boolean) {
            linkLost=lost
            postInvalidate()
        }

        private var activeSize=0
        private var activeHop=0
        private var samples=ShortArray(16384)
        private var filled=0
        private val rows=Array(180){FloatArray(512)}
        private var rowCount=0
        private val lock=Any()
        private val paint=android.graphics.Paint().apply{isAntiAlias=false}
        private val bg=android.graphics.Paint().apply{color=android.graphics.Color.BLACK}

        private fun selectedFftSize(): Int {
            val bandwidth=(maxHz-minHz).coerceAtLeast(1)
            val resolutionDriven=when {
                bandwidth<=500 -> 16384
                bandwidth<=1000 -> 8192
                bandwidth<=2000 -> 4096
                else -> 2048
            }
            val speedAdjusted=(resolutionDriven/speedMultiplier).toInt().coerceAtLeast(1024)
            var n=1024
            while((n shl 1)<=speedAdjusted && n<16384) n=n shl 1
            return n.coerceIn(1024,16384)
        }

        private fun resetAnalysis() {
            synchronized(lock) {
                activeSize=0
                filled=0
            }
        }

        private fun configureAnalysis() {
            val newSize=selectedFftSize()
            val newHop=(newSize/(4f*speedMultiplier.coerceIn(0.1f,1.0f))).toInt().coerceAtLeast(128)
            if(newSize!=activeSize || newHop!=activeHop) {
                activeSize=newSize
                activeHop=newHop
                samples=ShortArray(newSize)
                filled=0
            }
        }

        fun clear() {
            synchronized(lock) {
                rowCount=0
                filled=0
                rows.forEach{it.fill(0f)}
            }
            postInvalidate()
        }

        fun addSamples(data:ShortArray,n:Int) {
            synchronized(lock) {
                configureAnalysis()
                var offset=0
                while(offset<n) {
                    val take=min(activeSize-filled,n-offset)
                    data.copyInto(samples,filled,offset,offset+take)
                    filled+=take
                    offset+=take
                    if(filled==activeSize) {
                        calculateRow()
                        val remaining=activeSize-activeHop
                        if(remaining>0) System.arraycopy(samples,activeHop,samples,0,remaining)
                        filled=remaining
                    }
                }
            }
        }

        private fun calculateRow() {
            val size=activeSize
            val re=DoubleArray(size)
            val im=DoubleArray(size)
            for(i in 0 until size) {
                val window=0.5-0.5*cos(2*PI*i/(size-1))
                re[i]=samples[i]/32768.0*window
            }
            var j=0
            for(i in 1 until size) {
                var bit=size shr 1
                while(j and bit!=0) { j=j xor bit; bit=bit shr 1 }
                j=j xor bit
                if(i<j) { val t=re[i]; re[i]=re[j]; re[j]=t }
            }
            var len=2
            while(len<=size) {
                val angle=-2*PI/len
                val wr0=cos(angle)
                val wi0=sin(angle)
                var base=0
                while(base<size) {
                    var wr=1.0
                    var wi=0.0
                    for(k in 0 until len/2) {
                        val u=base+k
                        val v=u+len/2
                        val tr=wr*re[v]-wi*im[v]
                        val ti=wr*im[v]+wi*re[v]
                        re[v]=re[u]-tr; im[v]=im[u]-ti
                        re[u]+=tr; im[u]+=ti
                        val nw=wr*wr0-wi*wi0
                        wi=wr*wi0+wi*wr0; wr=nw
                    }
                    base+=len
                }
                len=len shl 1
            }

            val low=minHz.coerceIn(0,sampleRate/2-1)
            val high=maxHz.coerceIn(low+1,sampleRate/2)
            val lowPosition=low.toDouble()*size/sampleRate
            val highPosition=high.toDouble()*size/sampleRate
            val output=FloatArray(512)

            for(x in output.indices) {
                val left=lowPosition+(highPosition-lowPosition)*x/output.size
                val right=lowPosition+(highPosition-lowPosition)*(x+1)/output.size
                val first=left.toInt().coerceIn(1,size/2-1)
                val last=ceil(right).toInt().coerceIn(first+1,size/2)
                var peak=0.0
                for(bin in first until last) {
                    val magnitude=hypot(re[bin],im[bin])*2.0/size
                    if(magnitude>peak) peak=magnitude
                }
                // When a pixel covers less than one FFT bin, interpolate the
                // neighbouring magnitudes instead of repeatedly selecting one bin.
                if(last<=first+1) {
                    val position=((left+right)*0.5).coerceIn(1.0,(size/2-1).toDouble())
                    val a=floor(position).toInt()
                    val b=(a+1).coerceAtMost(size/2-1)
                    val fraction=(position-a).toFloat()
                    val ma=hypot(re[a],im[a])*2.0/size
                    val mb=hypot(re[b],im[b])*2.0/size
                    peak=max(peak,ma+(mb-ma)*fraction)
                }
                output[x]=((20*log10(max(peak,1e-7))+90+gainDb)/65).toFloat().coerceIn(0f,1f)
            }
            synchronized(rows) {
                for(r in rows.size-1 downTo 1) rows[r]=rows[r-1].copyOf()
                rows[0]=output
                rowCount=min(rowCount+1,rows.size)
            }
            postInvalidate()
        }

        override fun onDraw(canvas:android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f,0f,width.toFloat(),height.toFloat(),bg)
            val cw=width.toFloat()/512
            val rh=height.toFloat()/rows.size
            synchronized(rows) {
                for(r in 0 until rowCount) for(x in 0 until 512) {
                    paint.color=heat(rows[r][x])
                    canvas.drawRect(x*cw,r*rh,(x+1)*cw+1,(r+1)*rh+1,paint)
                }
            }
            drawFrequencyRuler(canvas)
            if (linkLost) canvas.drawRect(0f, height.toFloat()-2f, width.toFloat(), height.toFloat(), linkLostPaint)
        }

        private fun drawFrequencyRuler(canvas:android.graphics.Canvas) {
            val baseHz=radioFrequencyHz
            if (baseHz <= 0L || width <= 0 || maxHz <= minHz) return
            val density=resources.displayMetrics.density
            val bandHeight=27f*density
            val usableWidth=width.toFloat()
            val span=(maxHz-minHz).coerceAtLeast(1)
            val textSize=10f*resources.displayMetrics.scaledDensity
            rulerText.textSize=textSize
            val majorStep=1000
            val minorStep=250
            canvas.drawRect(0f,0f,usableWidth,bandHeight,rulerBackground)
            val axisY=bandHeight-1.5f*density
            canvas.drawLine(0f,axisY,usableWidth,axisY,rulerTick)
            val first=((minHz+minorStep-1)/minorStep)*minorStep
            var hz=first
            var previousRight=-Float.MAX_VALUE
            while(hz<=maxHz) {
                val x=(hz-minHz).toFloat()/span*usableWidth
                val isMajor=(hz % majorStep)==0
                val tickPaint=if(isMajor) rulerMajorTick else rulerTick
                val tickTop=if(isMajor) 5f*density else 14f*density
                canvas.drawLine(x,tickTop,x,bandHeight+7f*density,tickPaint)
                if(isMajor) {
                    // Absolute RF scale: USB/AM/FM/CW add audio offset; LSB subtracts it.
                    val rfHz=if(lsbMode) baseHz-hz.toLong() else baseHz+hz.toLong()
                    val label=if(rfHz>0L) {
                        val units10=(rfHz+5L)/10L
                        String.format(Locale.US,"%d.%05d",units10/100_000L,units10%100_000L)
                    } else "—"
                    val labelWidth=rulerText.measureText(label)
                    val left=(x-labelWidth/2f).coerceAtLeast(3f*density)
                    val right=(left+labelWidth).coerceAtMost(usableWidth-3f*density)
                    if(left>=previousRight+5f*density || previousRight==-Float.MAX_VALUE) {
                        canvas.drawText(label,(left+right)/2f,15f*density,rulerText)
                        previousRight=right
                    }
                }
                hz+=minorStep
            }
            rulerText.textAlign=android.graphics.Paint.Align.RIGHT
            rulerText.textSize=8f*resources.displayMetrics.scaledDensity
            canvas.drawText("$radioMode · RF",usableWidth-4f*density,bandHeight-4f*density,rulerText)
            rulerText.textAlign=android.graphics.Paint.Align.CENTER
        }

        private fun heat(v:Float):Int {
            val x=v.coerceIn(0f,1f)
            val stops=arrayOf(
                floatArrayOf(0.00f,0f,0f,38f),
                floatArrayOf(0.18f,0f,18f,150f),
                floatArrayOf(0.42f,0f,105f,255f),
                floatArrayOf(0.68f,0f,235f,255f),
                floatArrayOf(0.86f,75f,255f,80f),
                floatArrayOf(1.00f,255f,255f,0f)
            )
            var i=0
            while(i<stops.size-2 && x>stops[i+1][0]) i++
            val a=stops[i]; val b=stops[i+1]
            val t=((x-a[0])/(b[0]-a[0])).coerceIn(0f,1f)
            fun channel(c:Int)=((a[c]+(b[c]-a[c])*t).toInt()).coerceIn(0,255)
            return android.graphics.Color.rgb(channel(1),channel(2),channel(3))
        }
    }
    private class BandRangeView(context: Context, initialLow: Int, initialHigh: Int, private val changed: (Int, Int) -> Unit) : View(context) {
        private val density = resources.displayMetrics.density
        private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(65,72,80); strokeWidth = 4f * density; strokeCap = android.graphics.Paint.Cap.ROUND }
        private val activePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(0, 190, 170); strokeWidth = 4f * density; strokeCap = android.graphics.Paint.Cap.ROUND }
        private val handlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(0, 190, 170) }
        private var low = initialLow.coerceIn(0, 4998)
        private var high = initialHigh.coerceIn(low + 1, 5000)
        private var activeHandle = 0
        private val radius = 17f * density
        private val hitRadius = 30f * density
        init { setPadding((17f * density).toInt(), 0, (17f * density).toInt(), 0) }
        private fun xFor(value: Int): Float = paddingLeft + (width - paddingLeft - paddingRight).toFloat() * value / 5000f
        private fun valueFor(x: Float): Int = (((x - paddingLeft) / (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)) * 5000f).toInt().coerceIn(0, 5000)
        private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(28, 0, 190, 170) }
        private val curvePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(0, 160, 145); strokeWidth = 2f * density; style = android.graphics.Paint.Style.STROKE; strokeJoin = android.graphics.Paint.Join.ROUND }
        private val axisPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(115, 125, 135); strokeWidth = 1f * density }
        private val tickText = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(170, 180, 190); textSize = 9f * resources.displayMetrics.scaledDensity; textAlign = android.graphics.Paint.Align.CENTER }
        private val handleEdge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(225, 235, 238); style = android.graphics.Paint.Style.STROKE; strokeWidth = 1.5f * density }
        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val left=xFor(0); val right=xFor(5000)
            val graphTop=8f*density; val graphBottom=61f*density
            val lowX=xFor(low); val highX=xFor(high)
            // Trapezoidal filter response is a dedicated view above the frequency scale.
            val path=android.graphics.Path().apply {
                moveTo(left,graphBottom); lineTo(lowX,graphBottom); lineTo(lowX,graphTop+8f*density)
                lineTo(highX,graphTop+8f*density); lineTo(highX,graphBottom); close()
            }
            canvas.drawPath(path,fillPaint)
            val response=android.graphics.Path().apply {
                moveTo(left,graphBottom); lineTo(lowX,graphTop+8f*density)
                lineTo(highX,graphTop+8f*density); lineTo(right,graphBottom)
            }
            canvas.drawPath(response,curvePaint)
            canvas.drawLine(left,graphBottom,right,graphBottom,axisPaint)
            canvas.drawCircle(lowX,graphTop+8f*density,radius,handlePaint)
            canvas.drawCircle(highX,graphTop+8f*density,radius,handlePaint)
            canvas.drawCircle(lowX,graphTop+8f*density,radius,handleEdge)
            canvas.drawCircle(highX,graphTop+8f*density,radius,handleEdge)
            tickText.textAlign=android.graphics.Paint.Align.CENTER
            for (hz in 0..5000 step 250) {
                val x=xFor(hz); val major=hz%1000==0 || hz==5000
                canvas.drawLine(x,graphBottom,x,graphBottom+(if(major) 7f else 4f)*density,axisPaint)
                if(major) canvas.drawText(if(hz==0) "0" else "${hz/1000}k",x,graphBottom+21f*density,tickText)
            }
            tickText.textAlign=android.graphics.Paint.Align.LEFT
            tickText.typeface=android.graphics.Typeface.create("sans-serif-medium",android.graphics.Typeface.BOLD)
            canvas.drawText("LOW  ${low} Hz",left,graphTop+2f*density,tickText)
            tickText.textAlign=android.graphics.Paint.Align.RIGHT
            canvas.drawText("HIGH  ${high} Hz",right,graphTop+2f*density,tickText)
            tickText.textAlign=android.graphics.Paint.Align.CENTER
            tickText.typeface=android.graphics.Typeface.DEFAULT
        }
        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val lx=xFor(low); val hx=xFor(high)
                    activeHandle = if (kotlin.math.abs(event.x-lx) <= kotlin.math.abs(event.x-hx)) 0 else 1
                    if (kotlin.math.abs(event.x-if(activeHandle==0) lx else hx) > hitRadius) activeHandle = if(event.x < (lx+hx)/2f) 0 else 1
                    parent?.requestDisallowInterceptTouchEvent(true); updateFromTouch(event.x); return true
                }
                android.view.MotionEvent.ACTION_MOVE -> { updateFromTouch(event.x); return true }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { updateFromTouch(event.x); parent?.requestDisallowInterceptTouchEvent(false); performClick(); return true }
            }
            return true
        }
        private fun updateFromTouch(x: Float) {
            val value=valueFor(x)
            if(activeHandle==0) low=value.coerceAtMost(high-1) else high=value.coerceAtLeast(low+1)
            changed(low,high); invalidate()
        }
        override fun performClick(): Boolean { super.performClick(); return true }
    }

}