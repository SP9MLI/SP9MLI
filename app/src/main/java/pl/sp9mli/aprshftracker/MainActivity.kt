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
    private val btProfileStates = mutableMapOf<Int, String>()
    private lateinit var inputSpinner: Spinner
    private lateinit var outputSpinner: Spinner
    private lateinit var status: TextView
    private lateinit var levels: TextView
    private lateinit var waterfall: WaterfallView
    private lateinit var rangeField: EditText
    private lateinit var monitor: CheckBox
    private lateinit var routingMode: Spinner
    private var lastRouteSignature = ""
    private var recoveryEnabled = false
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
    private var oldMode = AudioManager.MODE_NORMAL
    private var rate = 12000
    private var maxHz = 4000
    private var playbackGain = 20
    private var selectedOutputId: Int = -1
    private val prefs by lazy { getSharedPreferences("audio_lab", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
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
            val wantedIn = inputs.getOrNull(inputSpinner.selectedItemPosition)
            val wantedOut = outputs.getOrNull(outputSpinner.selectedItemPosition)
            val inputOk = actualIn != null && wantedIn != null && actualIn.id == wantedIn.id
            val outputOk = !playback || (actualOut != null && wantedOut != null && actualOut.id == wantedOut.id)
            val signature = "IN:req=${wantedIn?.id},actual=${actualIn?.id};OUT:req=${wantedOut?.id},actual=${actualOut?.id};playback=$playback;mode=${routingMode.selectedItemPosition}"
            if (signature != lastRouteSignature) {
                lastRouteSignature = signature
                logEvent("ROUTE_STATE session=$sessionId inputRequested=${wantedIn?.let { typeName(it) } ?: "none"} inputActual=${actualIn?.let { typeName(it) } ?: "NULL/UNKNOWN"} inputStatus=${if (inputOk) "MATCH" else if (actualIn == null) "UNKNOWN" else "MISMATCH"} outputRequested=${wantedOut?.let { typeName(it) } ?: "none"} outputActual=${actualOut?.let { typeName(it) } ?: "NULL/UNKNOWN"} outputStatus=${if (!playback) "DISABLED" else if (outputOk) "MATCH" else if (actualOut == null) "UNKNOWN" else "MISMATCH"}")
            }
            if (recoveryEnabled) {
                if (actualIn != null && wantedIn != null && !inputOk) {
                    val accepted = rec?.setPreferredDevice(wantedIn)
                    logEvent("RECOVERY_INPUT requested=${typeName(wantedIn)} accepted=$accepted actualBefore=${typeName(actualIn)}")
                }
                if (playback && actualOut != null && wantedOut != null && !outputOk) {
                    val accepted = track?.setPreferredDevice(wantedOut)
                    logEvent("RECOVERY_OUTPUT requested=${typeName(wantedOut)} accepted=$accepted actualBefore=${typeName(actualOut)}")
                }
            }
            if (!inputOk || !outputOk) {
                status.text = "ROUTING • wejście=" + (actualIn?.let { typeName(it) } ?: "NIEZNANE") + " • wyjście=" + (actualOut?.let { typeName(it) } ?: "NIEZNANE") + if (recoveryEnabled) " • odzyskiwanie aktywne" else " • tylko obserwacja"
            } else {
                status.text = "ROUTING OK • wejście i wyjście zgodne z żądaniem"
            }
            handler.postDelayed(this, 1000)
        }
    }

    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) runBluetoothScan() else Toast.makeText(this, "Brak zgody BLUETOOTH_CONNECT – skanowanie ograniczone.", Toast.LENGTH_LONG).show()
    }

    private val btProfileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> btHeadset = proxy as? BluetoothHeadset
                BluetoothProfile.A2DP -> btA2dp = proxy as? BluetoothA2dp
                else -> if (Build.VERSION.SDK_INT >= 33 && profile == 22) btLeAudio = proxy
            }
            btProfileStates[profile] = "PROXY_CONNECTED"
            logEvent("BT_PROFILE_PROXY_CONNECTED profile=${profileName(profile)}")
        }
        override fun onServiceDisconnected(profile: Int) {
            btProfileStates[profile] = "PROXY_DISCONNECTED"
            logEvent("BT_PROFILE_PROXY_DISCONNECTED profile=${profileName(profile)}")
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
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(22, 18, 22, 24) }
        fun label(s: String, size: Float = 15f) = TextView(this).apply { text=s; textSize=size; setPadding(0,8,0,6) }
        fun button(s: String, action: () -> Unit) { root.addView(Button(this).apply { text=s; setOnClickListener { action() } }) }
        root.addView(label("SP9MLI  •  FX-4CR AUDIO LAB", 23f))
        root.addView(label("Audio capture 16 kHz PCM16  |  FFT waterfall  |  odsłuch opcjonalny", 13f))
        root.addView(label("WEJŚCIE AUDIO", 14f))
        inputSpinner = Spinner(this); root.addView(inputSpinner)
        root.addView(label("WYJŚCIE AUDIO", 14f))
        outputSpinner = Spinner(this); root.addView(outputSpinner)
        root.addView(label("TRYB NADZORU ROUTINGU", 14f))
        routingMode = Spinner(this)
        routingMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("PASYWNY – tylko obserwacja", "AUTO RECOVERY – próba przywrócenia"))
        routingMode.setSelection(if (prefs.getBoolean("recovery", false)) 1 else 0)
        recoveryEnabled = routingMode.selectedItemPosition == 1
        routingMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                recoveryEnabled = position == 1
                prefs.edit().putBoolean("recovery", recoveryEnabled).apply()
                logEvent("ROUTING_MODE_CHANGED recovery=$recoveryEnabled")
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        root.addView(routingMode)
        monitor = CheckBox(this).apply { text = "ODSŁUCH NA GŁOŚNIKU"; isChecked = prefs.getBoolean("playback", false) }
        playback = monitor.isChecked
        root.addView(monitor)
        monitor.setOnCheckedChangeListener { _, checked ->
            playback = checked
            saveSettings()
            if (running) updatePlaybackRoute()
            status.text = if (checked) "Odsłuch włączony – testujemy niezależny tor wyjściowy." else "Odsłuch wyłączony – sam wodospad."
        }
        button("ODŚWIEŻ URZĄDZENIA") { refreshDevices() }
        button("SKANUJ BLUETOOTH + PROFILE") { requestBluetoothScan() }
        button("DIAGNOSTYKA ROZWINIĘTA – URZĄDZENIA + ROUTING") {
            val report = deviceDiagnostics()
            val rec = recorder
            val track = player
            val extra = "\\n\\nSTAN STRUMIENI\\nAudioRecord: state=${rec?.state}, recording=${rec?.recordingState}, routed=${rec?.routedDevice?.let { typeName(it) } ?: "NULL/UNKNOWN"}\\nAudioTrack: state=${track?.state}, playState=${track?.playState}, routed=${track?.routedDevice?.let { typeName(it) } ?: "NULL/UNKNOWN"}\\nAudioManager: mode=${audioManager.mode}, speakerphone=${audioManager.isSpeakerphoneOn}, SCO=${audioManager.isBluetoothScoOn}\\nRecovery=$recoveryEnabled, captureRunning=$running, samples=$totalSamples"
            logEvent("DEVICE_DIAGNOSTICS\\n" + report + extra)
            android.app.AlertDialog.Builder(this).setTitle("Urządzenia audio – diagnostyka").setMessage(report + extra)
                .setPositiveButton("OK", null)
                .setNeutralButton("UDOSTĘPNIJ LOG") { _, _ -> exportLog.launch("FX4CR-AudioLab-diagnostics.txt") }
                .show()
        }
        button("ZAPISZ USTAWIENIA") { saveSettings(); Toast.makeText(this, "Ustawienia zapisane", Toast.LENGTH_SHORT).show() }
        status = label("Audio zatrzymane.")
        levels = label("Próbki: —  RMS: —  PEAK: —  dBFS: —", 13f)
        root.addView(status); root.addView(levels)
        button("ZAPISZ / UDOSTĘPNIJ LOG") { if (!logFile.exists()) logEvent("Eksport ręczny"); exportLog.launch("FX4CR-AudioLab-log.txt") }
        button("WYCZYŚĆ LOG") { synchronized(logLock) { logFile.writeText("") }; logEvent("Log wyczyszczony"); Toast.makeText(this, "Log wyczyszczony", Toast.LENGTH_SHORT).show() }
        button("START AUDIO") { requestPermission() }
        button("STOP AUDIO") { stopCapture() }
        root.addView(label("ZAKRES WODOSPADU (Hz)", 14f))
        val rangeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        rangeField = EditText(this).apply { setText(prefs.getInt("maxHz", 4000).toString()); inputType = android.text.InputType.TYPE_CLASS_NUMBER; setSingleLine(true) }
        rangeRow.addView(rangeField, LinearLayout.LayoutParams(0, dp(52), 1f))
        rangeRow.addView(Button(this).apply { text="USTAW"; setOnClickListener {
            val value = rangeField.text.toString().toIntOrNull()
            if (value == null || value !in 500..(rate/2)) Toast.makeText(this@MainActivity, "Zakres musi być 500–${rate/2} Hz", Toast.LENGTH_SHORT).show()
            else { maxHz=value; waterfall.maxHz=value; waterfall.invalidate() }
        } })
        root.addView(rangeRow)
        root.addView(label("Widmo audio w Hz. Domyślnie 0–4000 Hz; zakres zmienia tylko prezentację, nie próbki wejściowe.", 12f))
        waterfall = WaterfallView(this)
        waterfall.maxHz = maxHz
        root.addView(waterfall, LinearLayout.LayoutParams(-1, dp(300)))
        button("WYCZYŚĆ WODOSKAD") { waterfall.clear() }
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
        if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else runBluetoothScan()
    }

    @Suppress("MissingPermission")
    private fun runBluetoothScan() {
        val adapter = btAdapter
        if (adapter == null) {
            showBluetoothReport("Bluetooth adapter: BRAK\nTelefon nie udostępnia adaptera Bluetooth.")
            return
        }
        val report = StringBuilder()
        report.append("=== BLUETOOTH DIAGNOSTIC ===\\n")
        report.append("Adapter: enabled=${adapter.isEnabled}, state=${adapter.state}, name=${adapter.name ?: "n/a"}\\n")
        report.append("Discovery: discovering=${adapter.isDiscovering} (aktywny skan radiowy nie jest uruchamiany)\\n\\n")
        try {
            val bonded = adapter.bondedDevices ?: emptySet()
            report.append("PAIRED / BONDED DEVICES (${bonded.size})\\n")
            if (bonded.isEmpty()) report.append("Brak sparowanych urządzeń.\\n")
            bonded.sortedBy { it.name ?: it.address }.forEach { d ->
                report.append(deviceLine(d)).append("\\n")
            }
        } catch (e: Exception) {
            report.append("Bonded devices error: ${e.javaClass.simpleName}: ${e.message}\\n")
        }

        report.append("\\nPROFILE PROXIES / CONNECTED DEVICES\\n")
        fun profileDevices(label: String, proxy: BluetoothProfile?) {
            if (proxy == null) {
                report.append("$label: proxy niedostępne / oczekiwanie na usługę\\n")
                return
            }
            try {
                val list = proxy.connectedDevices ?: emptyList()
                report.append("$label: connected=${list.size}\\n")
                list.forEach { report.append("  ").append(deviceLine(it)).append("\\n") }
            } catch (e: Exception) {
                report.append("$label: odczyt niedostępny: ${e.javaClass.simpleName}: ${e.message}\\n")
            }
        }
        profileDevices("HFP/HSP HEADSET", btHeadset)
        profileDevices("A2DP", btA2dp)
        profileDevices("LE AUDIO", btLeAudio)
        report.append("Proxy states: ").append(btProfileStates.entries.joinToString { "${profileName(it.key)}=${it.value}" }).append("\\n")

        report.append("\\nANDROID AUDIO DEVICES (GET_DEVICES_ALL)\\n")
        try {
            audioManager.getDevices(AudioManager.GET_DEVICES_ALL).forEach { d ->
                report.append("id=${d.id} name=${d.productName} type=${d.type} source=${d.isSource} sink=${d.isSink} rates=${d.sampleRates?.contentToString()} channels=${d.channelCounts?.contentToString()} encodings=${d.encodings?.contentToString()}\\n")
            }
        } catch (e: Exception) { report.append("Audio devices error: ${e.message}\\n") }

        report.append("\\nCOMMUNICATION DEVICES\\n")
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                audioManager.availableCommunicationDevices.forEach { d ->
                    report.append("id=${d.id} name=${d.productName} type=${d.type} source=${d.isSource} sink=${d.isSink}\\n")
                }
                report.append("Communication device: ").append(audioManager.communicationDevice?.let { "${it.productName} type=${it.type} id=${it.id}" } ?: "none").append("\\n")
            } catch (e: Exception) { report.append("Communication API error: ${e.message}\\n") }
        } else report.append("API < 31\\n")

        report.append("\\nSCO / AUDIO STATE\\n")
        @Suppress("DEPRECATION")
        report.append("isBluetoothScoOn=${audioManager.isBluetoothScoOn}, mode=${audioManager.mode}, recorderRoute=${recorder?.routedDevice?.let { "${it.productName}/${it.type}/${it.id}" } ?: "none"}\\n")
        report.append("\\nUwagi: stan sparowania nie oznacza aktywnego profilu. Proxy i lista urządzeń audio są raportowane osobno.\\n")
        val text = report.toString()
        logEvent("BLUETOOTH_SCAN\\n$text")
        showBluetoothReport(text)

        // Asynchroniczne otwarcie proxy profili; ponowny raport po krótkim czasie pokaże ich stan.
        try {
            adapter.getProfileProxy(this, btProfileListener, BluetoothProfile.HEADSET)
            adapter.getProfileProxy(this, btProfileListener, BluetoothProfile.A2DP)
            if (Build.VERSION.SDK_INT >= 33) adapter.getProfileProxy(this, btProfileListener, 22)
            handler.postDelayed({
                val updated = buildBluetoothProfileSnapshot()
                logEvent("BLUETOOTH_PROFILE_REFRESH\\n$updated")
                showBluetoothReport(text + "\\n\\n=== PROFILE PROXY REFRESH ===\\n" + updated)
            }, 1200)
        } catch (e: Exception) {
            logEvent("BT_PROFILE_PROXY_ERROR ${e.javaClass.simpleName}: ${e.message}")
        }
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

    private fun refreshDevices() {
        val all=audioManager.getDevices(AudioManager.GET_DEVICES_ALL).toList()
        inputs=all.filter{it.isSource}; outputs=all.filter{it.isSink}
        runOnUiThread {
            inputSpinner.adapter=ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, inputs.map{typeName(it)}.ifEmpty{listOf("Brak wejść audio")})
            outputSpinner.adapter=ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, outputs.map{typeName(it)}.ifEmpty{listOf("Brak wyjść audio")})
            val inId=prefs.getInt("inputId", -1); val outId=prefs.getInt("outputId", -1)
            inputs.indexOfFirst{it.id==inId}.takeIf{it>=0}?.let{inputSpinner.setSelection(it)}
            outputs.indexOfFirst{it.id==outId}.takeIf{it>=0}?.let{outputSpinner.setSelection(it)} ?: outputs.indexOfFirst{it.type==AudioDeviceInfo.TYPE_BUILTIN_SPEAKER}.takeIf{it>=0}?.let{outputSpinner.setSelection(it)}
            status.text="Wykryto ${inputs.size} wejść i ${outputs.size} wyjść audio."
        }
    }
    private fun saveSettings() { prefs.edit().putInt("inputId", inputs.getOrNull(inputSpinner.selectedItemPosition)?.id ?: -1).putInt("outputId", outputs.getOrNull(outputSpinner.selectedItemPosition)?.id ?: -1).putInt("maxHz", maxHz).putBoolean("playback", playback).putInt("gain", playbackGain).apply() }
    private fun updatePlaybackRoute() {
        if (!running) return
        if (!playback) { try { player?.pause(); player?.flush(); player?.release() } catch (_:Exception) {}; player=null; playbackWorker?.interrupt(); playbackWorker=null; playbackQueue.clear(); return }
        if (player==null) {
            try {
                val min=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(min>0) player=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(max(min*2,rate/4)).setTransferMode(AudioTrack.MODE_STREAM).build().also { outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { d -> selectedOutputId=d.id; val ok=it.setPreferredDevice(d); runOnUiThread { status.text="Żądane wyjście: ${typeName(d)} • preferred=${if(ok) "OK" else "odrzucone"}" } }; it.setVolume(1.0f); it.play(); logEvent("PLAYBACK_TRACK_STARTED session=$sessionId state=${it.state} playState=${it.playState} requested=${outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { d -> typeName(d) } ?: "none"} preferred=${it.preferredDevice?.let { d -> typeName(d) } ?: "null"}"); if(running) startPlaybackWorker(it); it.addOnRoutingChangedListener({ changed -> logEvent("OUTPUT_ROUTING_CALLBACK session=$sessionId routed=${changed.routedDevice?.let { d -> typeName(d) } ?: "NULL/UNKNOWN"}") }, handler); handler.postDelayed({ val actual=it.routedDevice; logEvent("PLAYBACK_ROUTE_CHECK session=$sessionId actual=${actual?.let { d -> typeName(d) } ?: "null"}"); runOnUiThread { status.text="Wyjście odsłuchu: ${actual?.let{dev->typeName(dev)} ?: "brak raportowanego urządzenia"}" } },700) }
            } catch(e:Exception) { runOnUiThread { status.text="Błąd odsłuchu: ${e.message}" } }
        }
    }
    private fun startCapture() {
        stopCapture()
        val session = sessionId + 1
        sessionId = session
        saveSettings()
        val input=inputs.getOrNull(inputSpinner.selectedItemPosition) ?: run { status.text="Nie znaleziono wejścia audio."; return }
        val output:AudioDeviceInfo?=outputs.getOrNull(outputSpinner.selectedItemPosition)
        totalSamples=0L; lastReadCompletedAt=0L; readInProgressSince=0L
        logEvent("START session=$session input=" + typeName(input) + " output=" + (output?.let { typeName(it) } ?: "none") + " playback=" + playback)
        try {
            if(input.type==AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                oldMode=audioManager.mode
                audioManager.mode=AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION") audioManager.startBluetoothSco()
                @Suppress("DEPRECATION") audioManager.isBluetoothScoOn=true
                sco=true
                logEvent("SCO_START_REQUEST session=$session mode=${audioManager.mode} scoOn=${audioManager.isBluetoothScoOn}")
                status.text="Uruchamianie Bluetooth SCO/HFP – oczekiwanie na audio…"
                val recorderTask = Runnable {
                    if (session != sessionId) { logEvent("STALE_RECORDER_CALLBACK ignored session=$session current=$sessionId"); return@Runnable }
                    pendingRecorderStart=null
                    logEvent("RECORDER_CALLBACK_FIRE session=$session")
                    createRecorder(input,output,session)
                }
                pendingRecorderStart=recorderTask
                handler.postDelayed(recorderTask,1200)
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
                .setBufferSizeInBytes(max(min*2,r*2)).build()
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
        try {
            if(session != sessionId) { rec.release(); logEvent("RECORDER_RELEASE stale-before-start session=$session"); return }
            recorder=rec
            logEvent("RECORDER_CREATED session=$session rate=$rate state=${rec.state} bufferBytes=${max(min*2,r*2)}")
            rec.startRecording()
            if(rec.recordingState!=AudioRecord.RECORDSTATE_RECORDING) error("AudioRecord nie rozpoczął nagrywania")
            if(session != sessionId) { try { rec.stop() } catch(_:Exception) {}; rec.release(); return }
            running=true
            // Playback intentionally disabled in 0.4.1: isolate Bluetooth capture and waterfall.
            waterfall.sampleRate=rate
            routeWatchActive=true; handler.removeCallbacks(routeWatch); handler.post(routeWatch)
            logEvent("CAPTURE_STARTED session=$session rate=$rate recordingState=${rec.recordingState} route=${rec.routedDevice?.let { typeName(it) } ?: "NULL/UNKNOWN"} mode=${audioManager.mode}")
            rec.addOnRoutingChangedListener({ changed ->
                logEvent("INPUT_ROUTING_CALLBACK session=$session routed=${changed.routedDevice?.let { typeName(it) } ?: "NULL/UNKNOWN"}")
            }, handler)
            status.text="RECORDING • ${typeName(input)} • $rate Hz • szczegółowa diagnostyka aktywna"
            playbackQueue.clear(); fftQueue.clear()
            if(fftWorker?.isAlive != true) fftWorker=Thread { fftLoop() }.apply { name="FX4CR-FFT"; start() }
            worker=Thread { captureLoop(session,rec) }.apply { name="FX4CR-Capture"; start() }
            if (playback) updatePlaybackRoute()
            diagnosticActive=true; handler.removeCallbacks(diagnostic); handler.post(diagnostic)
        } catch(e:Exception) {
            logEvent("RECORDER_START_EXCEPTION session=$session ${e.javaClass.simpleName}: ${e.message}")
            status.text="Błąd startu: ${e.message}"
            if(session==sessionId) stopCapture()
        }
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
                total+=n; totalSamples=total
                val pcm=chunk.copyOf(n)
                var sum=0.0; var peak=0
                for(i in 0 until n) { val sample=pcm[i].toInt(); sum+=sample.toDouble()*sample; peak=max(peak,abs(sample)) }
                val rms=sqrt(sum/n).toInt()
                val db=if(rms==0)-120.0 else 20*log10(rms/32768.0)
                offerLatest(fftQueue,pcm)
                if(playback) offerLatest(playbackQueue,pcm)
                if(total==n.toLong() || total % 8192L < n) logEvent("CAPTURE session=$session samples=$total read=$n rate=$rate format=PCM16 recorder=${activeRecorder.state}/${activeRecorder.recordingState}")
                runOnUiThread { levels.text="Próbki: $total  RMS: $rms  PEAK: $peak  " + "%.1f".format(java.util.Locale.US,db) + " dBFS" }
            } else if(n<0) {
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
    private fun stopCapture() {
        val stoppingSession=sessionId
        sessionId++
        logEvent("STOP requested session=$stoppingSession nextSession=$sessionId running=$running SCO=$sco thread=" + Thread.currentThread().name)
        diagnosticActive=false; handler.removeCallbacks(diagnostic)
        pendingRecorderStart?.let { handler.removeCallbacks(it) }
        pendingRecorderStart=null
        running=false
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
        if(::status.isInitialized) status.text="Audio zatrzymane."
    }
    override fun onPause(){super.onPause()}
    override fun onDestroy(){stopCapture();try{audioManager.unregisterAudioDeviceCallback(deviceCallback)}catch(_:Exception){};super.onDestroy()}

    private class WaterfallView(c:Context):View(c) {
        private val size=4096
        private val samples=ShortArray(size)
        private var filled=0
        private val rows=Array(180){FloatArray(512)}
        private var rowCount=0
        private val lock=Any()
        private val paint=android.graphics.Paint().apply{isAntiAlias=false}
        private val bg=android.graphics.Paint().apply{color=android.graphics.Color.BLACK}
        var sampleRate=48000
        var maxHz=4000
        fun clear(){synchronized(lock){rowCount=0;filled=0;rows.forEach{it.fill(0f)}};postInvalidate()}
        fun addSamples(data:ShortArray,n:Int) {
            var offset=0
            while(offset<n) {
                val take=min(size-filled,n-offset)
                data.copyInto(samples,filled,offset,offset+take);filled+=take;offset+=take
                if(filled==size){calculateRow();filled=0}
            }
        }
        private fun calculateRow() {
            val re=DoubleArray(size);val im=DoubleArray(size)
            for(i in 0 until size){val w=0.5-0.5*cos(2*PI*i/(size-1));re[i]=samples[i]/32768.0*w}
            var j=0
            for(i in 1 until size){var bit=size shr 1;while(j and bit!=0){j=j xor bit;bit=bit shr 1};j=j xor bit;if(i<j){val t=re[i];re[i]=re[j];re[j]=t}}
            var len=2
            while(len<=size){val angle=-2*PI/len;val wr0=cos(angle);val wi0=sin(angle);var base=0
                while(base<size){var wr=1.0;var wi=0.0;for(k in 0 until len/2){val u=base+k;val v=u+len/2;val tr=wr*re[v]-wi*im[v];val ti=wr*im[v]+wi*re[v];re[v]=re[u]-tr;im[v]=im[u]-ti;re[u]+=tr;im[u]+=ti;val nw=wr*wr0-wi*wi0;wi=wr*wi0+wi*wr0;wr=nw};base+=len}
                len=len shl 1
            }
            val bins=FloatArray(512);val maxBin=(maxHz.toDouble()*size/sampleRate).toInt().coerceIn(1,size/2)
            for(x in bins.indices){val bin=(x.toDouble()/(bins.size-1)*maxBin).toInt().coerceIn(1,size/2-1);val mag=hypot(re[bin],im[bin])*2/size;bins[x]=((20*log10(max(mag,1e-7))+90)/65).toFloat().coerceIn(0f,1f)}
            synchronized(lock){for(r in rows.size-1 downTo 1)rows[r]=rows[r-1].copyOf();rows[0]=bins;rowCount=min(rowCount+1,rows.size)}
            postInvalidate()
        }
        override fun onDraw(canvas:android.graphics.Canvas){super.onDraw(canvas);canvas.drawRect(0f,0f,width.toFloat(),height.toFloat(),bg);val cw=width.toFloat()/512;val rh=height.toFloat()/rows.size
            synchronized(lock){for(r in 0 until rowCount)for(x in 0 until 512){paint.color=heat(rows[r][x]);canvas.drawRect(x*cw,r*rh,(x+1)*cw+1,(r+1)*rh+1,paint)}}
            paint.color=android.graphics.Color.WHITE;paint.textSize=12*resources.displayMetrics.scaledDensity
            canvas.drawText("0 Hz",8f,height-8f,paint);canvas.drawText("${maxHz/2} Hz",width/2f-25,height-8f,paint);canvas.drawText("$maxHz Hz",width-65f,height-8f,paint)
        }
        private fun heat(v:Float):Int{val x=(v*255).toInt();return android.graphics.Color.rgb(x.coerceIn(0,255),((x-70).coerceAtLeast(0)*1.25).toInt().coerceIn(0,255),((150-x).coerceAtLeast(0)*1.4).toInt().coerceIn(0,255))}
    }
}