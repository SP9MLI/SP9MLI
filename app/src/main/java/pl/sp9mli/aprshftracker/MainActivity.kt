package pl.sp9mli.aprshftracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.*
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Gravity
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.*

class MainActivity : ComponentActivity() {
    private lateinit var locationManager: LocationManager
    private lateinit var audioManager: AudioManager
    private lateinit var status: TextView
    private lateinit var coordinates: TextView
    private lateinit var details: TextView
    private lateinit var framePreview: TextView
    private lateinit var sourceField: EditText
    private lateinit var destinationField: EditText
    private lateinit var pathField: EditText
    private lateinit var symbolField: EditText
    private lateinit var commentField: EditText
    private lateinit var inputSpinner: Spinner
    private lateinit var outputSpinner: Spinner
    private lateinit var audioStatus: TextView
    private lateinit var levelText: TextView
    private lateinit var waterfall: WaterfallView
    private lateinit var monitorCheck: CheckBox
    private var started = false
    private var latestLocation: Location? = null
    private var inputs: List<AudioDeviceInfo> = emptyList()
    private var outputs: List<AudioDeviceInfo> = emptyList()
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var audioThread: Thread? = null
    private var audioRunning = false
    private var scoRequested = false
    private val handler = Handler(Looper.getMainLooper())
    private var selectedRate = 48000
    private var selectedInput: AudioDeviceInfo? = null
    private var selectedOutput: AudioDeviceInfo? = null
    private var playbackEnabled = false
    private var audioSessionMode = AudioManager.MODE_NORMAL
    private val prefs by lazy { getSharedPreferences("aprs_settings", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val ok = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (ok) startAudioCapture() else audioStatus.text = "Brak zgody na mikrofon/audio."
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            latestLocation = location
            coordinates.text = String.format(Locale.US, "%.6f, %.6f", location.latitude, location.longitude)
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(location.time))
            details.text = "Dokładność: ±${location.accuracy.toInt()} m\nŹródło: ${location.provider ?: "nieznane"}\nAktualizacja: $time"
            status.text = "GPS działa — pozycja aktualna."
            refreshFrame()
        }
        override fun onProviderEnabled(provider: String) { status.text = "Włączono: $provider" }
        override fun onProviderDisabled(provider: String) { status.text = "Wyłączono: $provider" }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { refreshAudioDevices() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { refreshAudioDevices() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 20, 22, 28)
        }
        fun text(value: String, size: Float = 16f) = TextView(this).apply {
            this.text = value
            textSize = size
            setPadding(0, 9, 0, 7)
        }
        fun field(label: String, key: String, default: String): EditText {
            root.addView(text(label, 14f))
            return EditText(this).apply {
                setSingleLine(true)
                setText(prefs.getString(key, default))
                textSize = 16f
                root.addView(this)
            }
        }
        fun heading(value: String) { root.addView(text(value, 20f)) }
        fun button(value: String, action: () -> Unit) {
            root.addView(Button(this).apply { text = value; setOnClickListener { action() } })
        }

        root.addView(text("SP9MLI · FX-4CR Bluetooth Audio Lab", 22f))
        root.addView(text("Diagnostyka tras audio Androida • wersja testowa"))
        status = text("GPS nieuruchomiony.")
        coordinates = text("Brak współrzędnych GPS", 21f)
        details = text("Uruchom GPS, aby pobrać pozycję.", 13f)
        root.addView(status); root.addView(coordinates); root.addView(details)
        button("URUCHOM / ODŚWIEŻ GPS") { requestGpsPermissionOrStart() }
        button("ZATRZYMAJ GPS") { stopGps(); status.text = "GPS zatrzymany." }

        heading("APRS — PODGLĄD")
        sourceField = field("Znak wywoławczy / SSID", "source", "SP9MLI-7")
        destinationField = field("Destination / TOCALL", "destination", "APEMLI")
        pathField = field("Ścieżka (testowa)", "path", "WIDE1-1")
        symbolField = field("Symbol APRS (tabela + kod)", "symbol", "/[")
        commentField = field("Komentarz", "comment", "FX4CR + Android HF tracker test")
        button("ZAPISZ USTAWIENIA APRS") {
            prefs.edit().putString("source", sourceField.text.toString().trim())
                .putString("destination", destinationField.text.toString().trim())
                .putString("path", pathField.text.toString().trim())
                .putString("symbol", symbolField.text.toString().trim())
                .putString("comment", commentField.text.toString().trim()).apply()
            status.text = "Ustawienia APRS zapisane."
            refreshFrame()
        }
        framePreview = text("Brak pozycji GPS.", 14f).also { it.setTextIsSelectable(true) }
        root.addView(framePreview)

        heading("BLUETOOTH / AUDIO — URZĄDZENIA WYKRYTE PRZEZ ANDROIDA")
        root.addView(text("Lista obejmuje wszystkie systemowe wejścia i wyjścia audio, nie tylko FX-4CR. Typ i ID pomagają rozpoznać profil.", 13f))
        root.addView(text("WEJŚCIE AUDIO (źródło dźwięku)", 15f))
        inputSpinner = Spinner(this); root.addView(inputSpinner)
        root.addView(text("WYJŚCIE AUDIO (odsłuch)", 15f))
        outputSpinner = Spinner(this); root.addView(outputSpinner)
        button("ODŚWIEŻ LISTĘ URZĄDZEŃ") { refreshAudioDevices() }
        monitorCheck = CheckBox(this).apply {
            text = "Odsłuchuj przechwycone audio na wybranym wyjściu"
            isChecked = false
            setOnCheckedChangeListener { _, checked -> playbackEnabled = checked }
        }
        root.addView(monitorCheck)
        audioStatus = text("Audio zatrzymane.")
        levelText = text("Poziom: —", 15f)
        root.addView(audioStatus); root.addView(levelText)
        button("START — TESTUJ WYBRANE WEJŚCIE") { requestAudioPermissionOrStart() }
        button("STOP AUDIO / ZWOLNIJ BLUETOOTH") { stopAudioCapture() }
        heading("WODOSPAD AUDIO — FFT")
        root.addView(text("Wodospad pokazuje widmo próbek audio odebranych przez Androida. Jeśli nie ma próbek, pozostanie pusty.", 13f))
        waterfall = WaterfallView(this)
        root.addView(waterfall, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(210)))
        button("WYCZYŚĆ WODOSPAD") { waterfall.clear() }
        heading("DIAGNOSTYKA")
        root.addView(text("Po START sprawdź: wybrane wejście, format próbkowania, stan AudioRecord, poziom RMS i wodospad. Zero próbek lub stały poziom bliski zeru oznacza, że Android nie dostarcza użytecznego sygnału.", 13f))

        setContentView(ScrollView(this).apply { addView(root) })
        latestLocation = savedInstanceState?.let {
            val lat = it.getDouble("lat", Double.NaN); val lon = it.getDouble("lon", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) null else Location("saved").apply { latitude = lat; longitude = lon }
        }
        latestLocation?.let { updateLocationDisplay(it) }
        refreshFrame()
        refreshAudioDevices()
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun deviceLabel(device: AudioDeviceInfo): String {
        val direction = if (device.isSource) "IN" else "OUT"
        return "$direction  ID ${device.id}  •  ${device.productName}  •  ${typeName(device.type)}"
    }

    private fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "wbudowana słuchawka"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "głośnik telefonu"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mikrofon telefonu"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO / HFP"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "zestaw przewodowy"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "słuchawki przewodowe"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "wejście/wyjście analogowe"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "wejście/wyjście cyfrowe"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telefonia"
        else -> "typ=$type"
    }

    private fun refreshAudioDevices() {
        val all = audioManager.getDevices(AudioManager.GET_DEVICES_ALL).toList()
        inputs = all.filter { it.isSource }
        outputs = all.filter { it.isSink }
        runOnUiThread {
            inputSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                inputs.map { deviceLabel(it) }.ifEmpty { listOf("Brak wejść audio") })
            outputSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                outputs.map { deviceLabel(it) }.ifEmpty { listOf("Brak wyjść audio") })
            audioStatus.text = "Wykryto: ${inputs.size} wejść audio, ${outputs.size} wyjść audio. Bluetooth SCO/A2DP są osobnymi trasami."
        }
    }

    private fun requestAudioPermissionOrStart() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        val missing = permissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startAudioCapture() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startAudioCapture() {
        if (audioRunning) stopAudioCapture()
        if (inputs.isEmpty()) { audioStatus.text = "Android nie zgłasza żadnego wejścia audio."; return }
        selectedInput = inputs.getOrNull(inputSpinner.selectedItemPosition)
        selectedOutput = outputs.getOrNull(outputSpinner.selectedItemPosition)
        if (selectedInput == null) { audioStatus.text = "Nie wybrano wejścia."; return }
        val wantsSco = selectedInput?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        try {
            if (wantsSco) {
                audioSessionMode = audioManager.mode
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                scoRequested = true
                audioStatus.text = "Żądanie uruchomienia Bluetooth SCO/HFP…"
                handler.postDelayed({ createRecorder() }, 1200)
            } else {
                createRecorder()
            }
        } catch (e: Exception) {
            audioStatus.text = "Błąd uruchamiania audio: ${e.javaClass.simpleName}: ${e.message}"
            stopAudioCapture()
        }
    }

    private fun createRecorder() {
        if (isFinishing || selectedInput == null) return
        val rates = intArrayOf(48000, 44100, 16000, 8000)
        var created: AudioRecord? = null
        var chosenRate = 0
        for (rate in rates) {
            try {
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                val candidate = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(max(min * 2, rate / 2))
                    .build()
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    candidate.setPreferredDevice(selectedInput)
                    created = candidate; chosenRate = rate; break
                } else candidate.release()
            } catch (_: Exception) { }
        }
        if (created == null) {
            audioStatus.text = "Nie udało się utworzyć AudioRecord. Sprawdź uprawnienie i wybrane wejście."
            stopAudioCapture(); return
        }
        try {
            recorder = created
            selectedRate = chosenRate
            if (playbackEnabled) createPlayer()
            created.startRecording()
            if (created.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                audioStatus.text = "AudioRecord nie wszedł w stan RECORDING."
                stopAudioCapture(); return
            }
            audioRunning = true
            audioStatus.text = "RECORDING • ${deviceLabel(selectedInput!!)} • ${selectedRate} Hz • preferredDevice=${created.routedDevice?.id ?: "brak"}"
            audioThread = Thread({ captureLoop() }, "FX4CR-AudioCapture").apply { start() }
        } catch (e: Exception) {
            audioStatus.text = "Błąd startu AudioRecord: ${e.javaClass.simpleName}: ${e.message}"
            stopAudioCapture()
        }
    }

    private fun createPlayer() {
        val rate = selectedRate
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(max(min * 2, rate / 4))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        if (selectedOutput != null) track.setPreferredDevice(selectedOutput)
        track.setVolume(0.65f)
        track.play()
        player = track
    }

    private fun captureLoop() {
        val buffer = ShortArray(1024)
        var samples = 0L
        while (audioRunning) {
            val count = try { recorder?.read(buffer, 0, buffer.size) ?: -1 } catch (_: Exception) { -1 }
            if (count > 0) {
                samples += count
                var sum = 0.0
                var peak = 0
                for (i in 0 until count) {
                    val v = buffer[i].toInt()
                    sum += v.toDouble() * v
                    peak = max(peak, abs(v))
                }
                val rms = sqrt(sum / count).toInt()
                val db = if (rms <= 0) -120.0 else 20.0 * log10(rms / 32768.0)
                val rmsNow = rms
                val peakNow = peak
                val total = samples
                val snapshot = buffer.copyOf(count)
                runOnUiThread {
                    levelText.text = "Próbki: $total • RMS: $rmsNow • PEAK: $peakNow • poziom: ${"%.1f".format(Locale.US, db)} dBFS"
                    if (audioRunning) audioStatus.text = "Odbiór próbek działa • ${selectedRate} Hz • wejście ID ${selectedInput?.id}"
                }
                waterfall.addSamples(snapshot, count)
                if (playbackEnabled) {
                    try { player?.write(buffer, 0, count, AudioTrack.WRITE_BLOCKING) } catch (_: Exception) { }
                }
            } else {
                runOnUiThread { audioStatus.text = "AudioRecord.read() zwrócił: $count (błąd/brak danych)" }
                try { Thread.sleep(100) } catch (_: InterruptedException) { }
            }
        }
    }

    private fun stopAudioCapture() {
        audioRunning = false
        try { recorder?.stop() } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        try { player?.pause(); player?.flush(); player?.stop(); player?.release() } catch (_: Exception) { }
        player = null
        audioThread?.interrupt()
        audioThread = null
        if (scoRequested) {
            try {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                audioManager.mode = audioSessionMode
            } catch (_: Exception) { }
            scoRequested = false
        }
        audioStatus.text = "Audio zatrzymane. Bluetooth zwolniony."
    }

    private fun updateLocationDisplay(location: Location) {
        coordinates.text = String.format(Locale.US, "%.6f, %.6f", location.latitude, location.longitude)
    }
    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }
    private fun requestGpsPermissionOrStart() {
        if (hasLocationPermission()) startGps()
        else gpsPermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    private val gpsPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true || grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true) startGps()
        else status.text = "Brak zgody na lokalizację."
    }
    @Suppress("MissingPermission")
    private fun startGps() {
        if (!hasLocationPermission()) return
        try {
            val providers = locationManager.getProviders(true)
            if (providers.isEmpty()) { status.text = "Brak włączonego dostawcy lokalizacji."; return }
            val provider = if (providers.contains(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER
                else if (providers.contains(LocationManager.NETWORK_PROVIDER)) LocationManager.NETWORK_PROVIDER else providers.first()
            locationManager.getLastKnownLocation(provider)?.let { listener.onLocationChanged(it) }
            locationManager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
            started = true; status.text = "Oczekiwanie na pozycję z $provider…"
        } catch (e: Exception) { status.text = "Błąd GPS: ${e.javaClass.simpleName}: ${e.message}" }
    }
    private fun stopGps() { if (started) locationManager.removeUpdates(listener); started = false }

    private fun refreshFrame() {
        val loc = latestLocation
        if (loc == null) { framePreview.text = "Brak pozycji GPS — uruchom GPS, aby zbudować ramkę."; return }
        val source = sourceField.text.toString().trim().ifBlank { "SP9MLI-7" }
        val destination = destinationField.text.toString().trim().ifBlank { "APEMLI" }
        val path = pathField.text.toString().trim()
        val symbol = symbolField.text.toString().trim().ifBlank { "/[" }
        val comment = commentField.text.toString().trim()
        if (symbol.length != 2) { framePreview.text = "Symbol musi mieć dokładnie 2 znaki, np. /["; return }
        val route = if (path.isBlank()) "" else ",$path"
        framePreview.text = "$source>$destination$route:!${formatCoordinate(loc.latitude, true)}$symbol${formatCoordinate(loc.longitude, false)}$comment"
    }
    private fun formatCoordinate(value: Double, latitude: Boolean): String {
        val absolute = abs(value); var degrees = absolute.toInt()
        var minutes = round((absolute - degrees) * 6000.0) / 100.0
        if (minutes >= 60.0) { degrees++; minutes = 0.0 }
        val hemisphere = if (latitude) { if (value >= 0) "N" else "S" } else { if (value >= 0) "E" else "W" }
        return if (latitude) String.format(Locale.US, "%02d%05.2f%s", degrees, minutes, hemisphere)
            else String.format(Locale.US, "%03d%05.2f%s", degrees, minutes, hemisphere)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        latestLocation?.let { outState.putDouble("lat", it.latitude); outState.putDouble("lon", it.longitude) }
        super.onSaveInstanceState(outState)
    }
    override fun onPause() { super.onPause(); stopGps(); stopAudioCapture() }
    override fun onDestroy() {
        stopAudioCapture()
        try { audioManager.unregisterAudioDeviceCallback(deviceCallback) } catch (_: Exception) { }
        super.onDestroy()
    }

    private class WaterfallView(context: Context) : View(context) {
        private val history = Array(110) { FloatArray(96) }
        private var rows = 0
        private val paint = android.graphics.Paint().apply { isAntiAlias = false }
        private val bg = android.graphics.Paint().apply { color = android.graphics.Color.BLACK }
        private val lock = Any()
        fun clear() { synchronized(lock) { rows = 0; history.forEach { it.fill(0f) } }; postInvalidate() }
        fun addSamples(samples: ShortArray, count: Int) {
            val n = 96
            val bins = FloatArray(n)
            val usable = min(count, 256)
            if (usable < 64) return
            for (k in 0 until n) {
                var re = 0.0; var im = 0.0
                for (i in 0 until usable) {
                    val window = 0.5 - 0.5 * cos(2.0 * Math.PI * i / (usable - 1))
                    val v = samples[i] / 32768.0 * window
                    val angle = 2.0 * Math.PI * k * i / usable
                    re += v * cos(angle); im -= v * sin(angle)
                }
                val mag = sqrt(re * re + im * im) / usable
                bins[k] = (20.0 * log10(max(mag, 0.000001)) + 90.0).toFloat().coerceIn(0f, 60f) / 60f
            }
            synchronized(lock) {
                for (r in history.size - 1 downTo 1) history[r] = history[r - 1].copyOf()
                history[0] = bins
                rows = min(rows + 1, history.size)
            }
            postInvalidate()
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
            val rowH = height.toFloat() / history.size
            val colW = width.toFloat() / 96f
            synchronized(lock) {
                for (r in 0 until rows) for (c in 0 until 96) {
                    val v = history[r][c]
                    val color = heatColor(v)
                    paint.color = color
                    canvas.drawRect(c * colW, r * rowH, (c + 1) * colW + 1, (r + 1) * rowH + 1, paint)
                }
            }
            paint.color = android.graphics.Color.WHITE
            paint.textSize = 11f * resources.displayMetrics.scaledDensity
            canvas.drawText("FFT • audio baseband • czas ↓", 8f, height - 8f, paint)
        }
        private fun heatColor(v: Float): Int {
            val x = (v * 255).toInt().coerceIn(0, 255)
            val red = (x * 1.0).toInt().coerceIn(0,255)
            val green = ((x - 70).coerceAtLeast(0) * 1.25).toInt().coerceIn(0,255)
            val blue = ((150 - x).coerceAtLeast(0) * 1.4).toInt().coerceIn(0,255)
            return android.graphics.Color.rgb(red, green, blue)
        }
    }
}
