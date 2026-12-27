package pl.sp9mli.aprshftracker

import android.Manifest
import android.content.Context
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
    private lateinit var inputSpinner: Spinner
    private lateinit var outputSpinner: Spinner
    private lateinit var status: TextView
    private lateinit var levels: TextView
    private lateinit var waterfall: WaterfallView
    private lateinit var rangeField: EditText
    private lateinit var monitor: CheckBox
    private var inputs: List<AudioDeviceInfo> = emptyList()
    private var outputs: List<AudioDeviceInfo> = emptyList()
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var worker: Thread? = null
    private var playbackWorker: Thread? = null
    @Volatile private var toneWorker: Thread? = null
    private var fftWorker: Thread? = null
    @Volatile private var running = false
    @Volatile private var playback = false
    private val playbackQueue = ArrayBlockingQueue<ShortArray>(12)
    private val fftQueue = ArrayBlockingQueue<ShortArray>(12)
    private var sco = false
    private var modernCommunicationRoute = false
    private var lastLoggedRecordingConfig = ""
    private var oldMode = AudioManager.MODE_NORMAL
    private var rate = 12000
    private var maxHz = 4000
    private var playbackGain = 20
    private lateinit var gainLabel: TextView
    private var selectedOutputId: Int = -1
    private var communicationSpeakerTest = false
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
            val wantedOut = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: outputs.getOrNull(outputSpinner.selectedItemPosition)
            val inputOk = actualIn == null || wantedIn == null || actualIn.id == wantedIn.id
            val outputOk = !playback || actualOut == null || wantedOut == null || actualOut.id == wantedOut.id
            if (!inputOk) rec?.setPreferredDevice(wantedIn)
            if (playback && !outputOk) track?.setPreferredDevice(wantedOut)
            if (!inputOk || !outputOk) {
                status.text = "ROUTING: przywracanie trasy • wejście=" + (actualIn?.let { typeName(it) } ?: "niezgłoszone") + " • wyjście=" + (actualOut?.let { typeName(it) } ?: "niezgłoszone")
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

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val summary = configs.joinToString(" || ") { config ->
                val device = config.audioDevice
                val silenced = if (Build.VERSION.SDK_INT >= 29) config.isClientSilenced else false
                "source=" + config.clientAudioSource + " device=" + (device?.let { typeName(it) } ?: "null") + " silenced=" + silenced + " session=" + config.clientAudioSessionId
            }
            if (summary != lastLoggedRecordingConfig) {
                lastLoggedRecordingConfig = summary
                logEvent("RECORDING_CONFIG_CHANGED activeCount=" + configs.size + " " + summary)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(22, 18, 22, 24) }
        fun label(s: String, size: Float = 15f) = TextView(this).apply { text=s; textSize=size; setPadding(0,8,0,6) }
        fun button(s: String, action: () -> Unit) { root.addView(Button(this).apply { text=s; setOnClickListener { action() } }) }
        root.addView(label("SP9MLI  •  FX-4CR AUDIO LAB", 23f))
        root.addView(label("Audio capture 16 kHz PCM16  |  FFT waterfall  |  odsłuch opcjonalny", 13f))
        root.addView(label("WEJŚCIE AUDIO", 14f))
        inputSpinner = Spinner(this); root.addView(inputSpinner)
        root.addView(label("WYJŚCIE AUDIO", 14f))
        outputSpinner = Spinner(this); root.addView(outputSpinner)
        playbackGain = prefs.getInt("gain", 20).coerceIn(1, 40)
        monitor = CheckBox(this).apply { text = "ODSŁUCH NA GŁOŚNIKU"; isChecked = prefs.getBoolean("playback", false) }
        playback = monitor.isChecked
        root.addView(monitor)
        gainLabel = label("WZMOCNIENIE ODSŁUCHU: ${playbackGain}×", 14f)
        root.addView(gainLabel)
        root.addView(SeekBar(this).apply {
            max = 39
            progress = playbackGain - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    playbackGain = progress + 1
                    gainLabel.text = "WZMOCNIENIE ODSŁUCHU: ${playbackGain}×"
                    saveSettings()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
        monitor.setOnCheckedChangeListener { _, checked ->
            playback = checked
            saveSettings()
            if (running) updatePlaybackRoute()
            status.text = if (checked) "Odsłuch włączony – testujemy niezależny tor wyjściowy." else "Odsłuch wyłączony – sam wodospad."
        }
        button("ODŚWIEŻ URZĄDZENIA") { refreshDevices() }
        button("TEST ROUTINGU: GŁOŚNIK SYSTEMOWY") { toggleCommunicationSpeakerTest() }
        button("TEST GŁOŚNIKA: TON 1 kHz / 1 s") { playSpeakerTestTone() }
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
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO/HFP"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "zestaw przewodowy"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB audio"
            else -> "typ ${d.type}"
        }
        return "ID ${d.id} • ${d.productName} • $t"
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
    private fun toggleCommunicationSpeakerTest() {
        if (running) {
            status.text = "Zatrzymaj nasłuch przed testem routingu – test może zmienić trasę SCO."
            logEvent("COMM_DEVICE_TEST_BLOCKED reason=capture_running")
            return
        }
        if (Build.VERSION.SDK_INT < 31) {
            Toast.makeText(this, "setCommunicationDevice wymaga Androida 12 lub nowszego.", Toast.LENGTH_LONG).show()
            return
        }
        val speaker = audioManager.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }
        if (!communicationSpeakerTest) {
            if (speaker == null) {
                logEvent("COMM_DEVICE_TEST speaker_not_available available=" + audioManager.availableCommunicationDevices.joinToString { typeName(it) })
                status.text = "Android nie udostępnia głośnika jako urządzenia komunikacyjnego."
                return
            }
            val accepted = audioManager.setCommunicationDevice(speaker)
            communicationSpeakerTest = accepted
            logEvent("COMM_DEVICE_TEST setSpeaker accepted=$accepted requested=${typeName(speaker)} mode=${audioManager.mode} input=${recorder?.routedDevice?.let { typeName(it) } ?: "null"}")
            status.text = "Test routingu głośnika: ${if (accepted) "zażądano" else "odrzucono"} • sprawdź audio i wodospad."
        } else {
            audioManager.clearCommunicationDevice()
            communicationSpeakerTest = false
            logEvent("COMM_DEVICE_TEST cleared mode=${audioManager.mode} input=${recorder?.routedDevice?.let { typeName(it) } ?: "null"}")
            status.text = "Przywrócono domyślny routing komunikacyjny."
        }
        if (running && playback) {
            try { player?.pause(); player?.flush(); player?.release() } catch (_: Exception) {}
            player = null
            playbackWorker?.interrupt()
            playbackWorker = null
            playbackQueue.clear()
            updatePlaybackRoute()
        }
        handler.postDelayed({
            logEvent("COMM_DEVICE_TEST_AFTER input=${recorder?.routedDevice?.let { typeName(it) } ?: "null"} output=${player?.routedDevice?.let { typeName(it) } ?: "null"} SCO=$sco mode=${audioManager.mode}")
        }, 1500)
    }

    private fun playSpeakerTestTone() {
        if (running) {
            status.text = "Zatrzymaj nasłuch przed testem tonu – nie uruchamiamy drugiego AudioTrack podczas odbioru."
            logEvent("TONE_TEST_BLOCKED reason=capture_running")
            return
        }
        val existing = toneWorker
        if (existing?.isAlive == true) {
            status.text = "Test tonu już trwa."
            return
        }
        val speaker = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        if (speaker == null) {
            status.text = "Nie wykryto głośnika telefonu."
            logEvent("TONE_TEST_ABORT builtin_speaker_not_found")
            return
        }
        val testRate = 16000
        val samples = ShortArray(testRate)
        val amplitude = 0.18
        for (i in samples.indices) {
            samples[i] = (sin(2.0 * PI * 1000.0 * i / testRate) * Short.MAX_VALUE * amplitude).toInt().toShort()
        }
        toneWorker = Thread {
            var track: AudioTrack? = null
            try {
                val min = AudioTrack.getMinBufferSize(testRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) error("getMinBufferSize=$min")
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(testRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                    .setBufferSizeInBytes(max(min, testRate / 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                val accepted = track.setPreferredDevice(speaker)
                track.setVolume(1.0f)
                track.play()
                val before = track.routedDevice
                logEvent("TONE_TEST_START freq=1000Hz durationMs=1000 amplitude=0.18 mode=MEDIA modeManager=${audioManager.mode} preferredAccepted=$accepted requested=${typeName(speaker)} actualBefore=${before?.let { typeName(it) } ?: "null"} musicVolume=${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)} voiceVolume=${audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)} trackState=${track.state}/${track.playState}")
                val written = track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                logEvent("TONE_TEST_WRITE written=$written expected=${samples.size} trackState=${track.state}/${track.playState} actual=${track.routedDevice?.let { typeName(it) } ?: "null"}")
                Thread.sleep(1200)
                logEvent("TONE_TEST_END actual=${track.routedDevice?.let { typeName(it) } ?: "null"}")
                runOnUiThread { status.text = "Test tonu zakończony. Czy było słychać 1 kHz?" }
            } catch (e: Exception) {
                logEvent("TONE_TEST_ERROR ${e.javaClass.simpleName}: ${e.message}")
                runOnUiThread { status.text = "Błąd testu głośnika: ${e.message}" }
            } finally {
                try { track?.pause(); track?.flush(); track?.stop(); track?.release() } catch (_: Exception) {}
                toneWorker = null
            }
        }.apply { name = "FX4CR-SpeakerToneTest"; start() }
    }

    private fun updatePlaybackRoute() {
        if (!running) return
        if (!playback) {
            try { player?.pause(); player?.flush(); player?.release() } catch (_:Exception) {}
            player=null; playbackWorker?.interrupt(); playbackWorker=null; playbackQueue.clear()
            logEvent("SPEAKERPHONE_GLOBAL_ROUTE skipped=true playback=false")
            return
        }
        if (player==null) {
            try {
                val speaker = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    val speakerIndex = outputs.indexOfFirst { it.id == speaker.id }
                    if (speakerIndex >= 0 && outputSpinner.selectedItemPosition != speakerIndex) outputSpinner.setSelection(speakerIndex)
                }
                logEvent("SPEAKERPHONE_GLOBAL_ROUTE skipped=true mode=${audioManager.mode} preferredSpeaker=${speaker?.let { typeName(it) } ?: "not-found"}")
                val min=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(min>0) player=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(if (communicationSpeakerTest) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA).setContentType(if (communicationSpeakerTest) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(max(min*2,rate/4)).setTransferMode(AudioTrack.MODE_STREAM).build().also { (outputs.firstOrNull { d -> d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: outputs.getOrNull(outputSpinner.selectedItemPosition))?.let { d -> selectedOutputId=d.id; val ok=it.setPreferredDevice(d); runOnUiThread { status.text="Żądane wyjście: ${typeName(d)} • preferred=${if(ok) "OK" else "odrzucone"}" } }; it.setVolume(1.0f); it.play(); logEvent("PLAYBACK_TRACK_STARTED session=$sessionId state=${it.state} playState=${it.playState} requested=${(outputs.firstOrNull { d -> d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: outputs.getOrNull(outputSpinner.selectedItemPosition))?.let { d -> typeName(d) } ?: "none"} preferred=${it.preferredDevice?.let { d -> typeName(d) } ?: "null"}"); if(running) startPlaybackWorker(it); handler.postDelayed({ val actual=it.routedDevice; logEvent("PLAYBACK_ROUTE_CHECK session=$sessionId actual=${actual?.let { d -> typeName(d) } ?: "null"}"); runOnUiThread { status.text="Wyjście odsłuchu: ${actual?.let{dev->typeName(dev)} ?: "brak raportowanego urządzenia"}" } },700) }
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
                modernCommunicationRoute=false
                if (Build.VERSION.SDK_INT >= 31) {
                    val commDevice = audioManager.availableCommunicationDevices.firstOrNull {
                        it.id == input.id && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    } ?: audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    }
                    if (commDevice != null) {
                        modernCommunicationRoute = audioManager.setCommunicationDevice(commDevice)
                        logEvent("COMMUNICATION_ROUTE_REQUEST session=" + session + " requested=" + typeName(commDevice) + " accepted=" + modernCommunicationRoute)
                    } else {
                        logEvent("COMMUNICATION_ROUTE_UNAVAILABLE session=" + session + " available=" + audioManager.availableCommunicationDevices.joinToString { typeName(it) })
                    }
                }
                if (!modernCommunicationRoute) {
                    @Suppress("DEPRECATION") audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION") audioManager.isBluetoothScoOn=true
                    logEvent("SCO_START_REQUEST session=" + session + " legacy=true mode=" + audioManager.mode + " scoOn=" + audioManager.isBluetoothScoOn)
                }
                sco=true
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
        val audioSource = if (input.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
        val sourceName = if (audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) "VOICE_COMMUNICATION" else "MIC"
        logEvent("RECORDER_CONFIG session=" + session + " requestedInput=" + typeName(input) + " source=" + sourceName + " sourceId=" + audioSource + " rate=" + r + " encoding=PCM16 minBuffer=" + min + " mode=" + audioManager.mode)
        if(min<=0) {
            logEvent("RECORDER_CREATE_FAILED session=$session minBufferSize=$min")
            status.text="Android nie obsługuje konfiguracji 16 kHz PCM16 (kod $min)."
            if(session==sessionId) stopCapture()
            return
        }
        val rec=try {
            AudioRecord.Builder().setAudioSource(audioSource)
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
            logEvent("CAPTURE_STARTED session=" + session + " rate=" + rate + " recordingState=" + rec.recordingState + " source=" + sourceName + " route=" + (rec.routedDevice?.let { typeName(it) } ?: "null") + " mode=" + audioManager.mode)
            if (Build.VERSION.SDK_INT >= 24) {
                try { audioManager.registerAudioRecordingCallback(recordingCallback, handler) }
                catch (e: Exception) { logEvent("RECORDING_CALLBACK_REGISTER_ERROR " + e.javaClass.simpleName + ": " + e.message) }
                try {
                    val active = audioManager.activeRecordingConfigurations
                    logEvent("RECORDING_CONFIG_INITIAL count=" + active.size + " " + active.joinToString(" || ") { cfg ->
                        val dev = cfg.audioDevice
                        val silenced = if (Build.VERSION.SDK_INT >= 29) cfg.isClientSilenced else false
                        "source=" + cfg.clientAudioSource + " device=" + (dev?.let { typeName(it) } ?: "null") + " silenced=" + silenced + " session=" + cfg.clientAudioSessionId
                    })
                } catch (e: Exception) { logEvent("RECORDING_CONFIG_QUERY_ERROR " + e.javaClass.simpleName + ": " + e.message) }
            }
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
                if (total == n.toLong() || total % 16384L < n) logEvent("CAPTURE_LEVEL session=$session samples=$total rms=$rms peak=$peak dbfs=" + "%.1f".format(java.util.Locale.US,db) + " input=${activeRecorder.routedDevice?.let { typeName(it) } ?: "null"}")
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
        if (Build.VERSION.SDK_INT >= 31 && communicationSpeakerTest) { try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}; communicationSpeakerTest=false }
        if (Build.VERSION.SDK_INT >= 24) {
            try { audioManager.unregisterAudioRecordingCallback(recordingCallback) } catch (_: Exception) {}
        }
        if(sco) {
            try {
                if (Build.VERSION.SDK_INT >= 31 && modernCommunicationRoute) {
                    audioManager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION") audioManager.isBluetoothScoOn=false
                    @Suppress("DEPRECATION") audioManager.stopBluetoothSco()
                }
                audioManager.mode=oldMode
            } catch(_:Exception) {}
            modernCommunicationRoute=false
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