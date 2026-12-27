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
    private var fftWorker: Thread? = null
    @Volatile private var running = false
    @Volatile private var playback = false
    @Volatile private var recoveryPending = false
    private var recoveryAttempts = 0
    private val playbackQueue = ArrayBlockingQueue<ShortArray>(12)
    private val fftQueue = ArrayBlockingQueue<ShortArray>(12)
    private var sco = false
    private var oldMode = AudioManager.MODE_NORMAL
    private var rate = 48000
    private var maxHz = 4000
    private var playbackGain = 20
    private var selectedOutputId: Int = -1
    private val prefs by lazy { getSharedPreferences("audio_lab", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var routeWatchActive = false
    private val logFile by lazy { File(filesDir, "fx4cr_audio_lab.log") }
    private val logLock = Any()
    private var lastSampleLogAt = 0L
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(22, 18, 22, 24) }
        fun label(s: String, size: Float = 15f) = TextView(this).apply { text=s; textSize=size; setPadding(0,8,0,6) }
        fun button(s: String, action: () -> Unit) { root.addView(Button(this).apply { text=s; setOnClickListener { action() } }) }
        root.addView(label("SP9MLI  •  FX-4CR AUDIO LAB", 23f))
        root.addView(label("Audio capture  |  FFT waterfall  |  CAT: w przygotowaniu", 13f))
        root.addView(label("WEJŚCIE AUDIO", 14f))
        inputSpinner = Spinner(this); root.addView(inputSpinner)
        root.addView(label("WYJŚCIE AUDIO — ODSŁUCH", 14f))
        outputSpinner = Spinner(this); root.addView(outputSpinner)
        button("ODŚWIEŻ URZĄDZENIA") { refreshDevices() }
        button("ZAPISZ USTAWIENIA") { saveSettings(); Toast.makeText(this, "Ustawienia zapisane", Toast.LENGTH_SHORT).show() }
        root.addView(label("WZMOCNIENIE ODSŁUCHU", 14f))
        playbackGain=prefs.getInt("gain",20).coerceIn(1,40)
        val gainLabel = label("Wzmocnienie: ${playbackGain}×", 13f)
        root.addView(gainLabel)
        val gainBar = SeekBar(this).apply { max=40; progress=prefs.getInt("gain",20).coerceIn(1,40)-1; setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(seekBar:SeekBar?, progress:Int, fromUser:Boolean) { playbackGain=progress+1; gainLabel.text="Wzmocnienie: ${playbackGain}×" }; override fun onStartTrackingTouch(seekBar:SeekBar?) {}; override fun onStopTrackingTouch(seekBar:SeekBar?) {} }) }
        root.addView(gainBar)
        monitor = CheckBox(this).apply {
            text = "Odsłuchuj przechwycone audio"
            isChecked = prefs.getBoolean("playback", false)
            playback = isChecked
            setOnCheckedChangeListener { _, checked -> playback = checked; updatePlaybackRoute() }
        }
        root.addView(monitor)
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
            outputs.indexOfFirst{it.id==outId}.takeIf{it>=0}?.let{outputSpinner.setSelection(it)}
            status.text="Wykryto ${inputs.size} wejść i ${outputs.size} wyjść audio."
        }
    }
    private fun saveSettings() { prefs.edit().putInt("inputId", inputs.getOrNull(inputSpinner.selectedItemPosition)?.id ?: -1).putInt("outputId", outputs.getOrNull(outputSpinner.selectedItemPosition)?.id ?: -1).putInt("maxHz", maxHz).putBoolean("playback", monitor.isChecked).putInt("gain", playbackGain).apply() }
    private fun updatePlaybackRoute() {
        if (!running) return
        if (!playback) { try { player?.pause(); player?.flush(); player?.release() } catch (_:Exception) {}; player=null; return }
        if (player==null) {
            try {
                val min=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(min>0) player=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(max(min*2,rate/4)).setTransferMode(AudioTrack.MODE_STREAM).build().also { outputs.getOrNull(outputSpinner.selectedItemPosition)?.let { d -> selectedOutputId=d.id; val ok=it.setPreferredDevice(d); runOnUiThread { status.text="Żądane wyjście: ${typeName(d)} • preferred=${if(ok) "OK" else "odrzucone"}" } }; it.setVolume(1.0f); it.play(); if(running) startPlaybackWorker(it); handler.postDelayed({ val actual=it.routedDevice; runOnUiThread { status.text="AudioTrack faktycznie: ${actual?.let{dev->typeName(dev)} ?: "brak raportowanego urządzenia"}" } },500) }
            } catch(e:Exception) { runOnUiThread { status.text="Błąd odsłuchu: ${e.message}" } }
        }
    }
    private fun startCapture() {
        stopCapture()
        saveSettings()
        val input=inputs.getOrNull(inputSpinner.selectedItemPosition) ?: run { status.text="Nie znaleziono wejścia audio."; return }
        val output=outputs.getOrNull(outputSpinner.selectedItemPosition)
        recoveryAttempts=0
        recoveryPending=false
        logEvent("START requested input=" + typeName(input) + " output=" + (output?.let { typeName(it) } ?: "none") + " playback=" + playback)
        try {
            if(input.type==AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                oldMode=audioManager.mode; audioManager.mode=AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION") audioManager.startBluetoothSco()
                @Suppress("DEPRECATION") audioManager.isBluetoothScoOn=true
                sco=true
                status.text="Uruchamianie Bluetooth SCO/HFP – tylko wejście audio…"
                handler.postDelayed({ if (running || recorder==null) { try { @Suppress("DEPRECATION") audioManager.isSpeakerphoneOn=true } catch(_:Exception) {} } }, 1400)
                handler.postDelayed({ createRecorder(input,output) },1200)
            } else createRecorder(input,output)
        } catch(e:Exception) { status.text="Błąd audio: ${e.message}"; stopCapture() }
    }
    private fun createRecorder(input:AudioDeviceInfo, output:AudioDeviceInfo?, fromRecovery:Boolean = false) {
        if(isFinishing) return
        var rec:AudioRecord?=null
        for(r in intArrayOf(48000,44100,16000,8000)) {
            try {
                val min=AudioRecord.getMinBufferSize(r,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
                if(min<=0) continue
                val candidate=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(r).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(max(min*2,r/2)).build()
                if(candidate.state==AudioRecord.STATE_INITIALIZED) { candidate.setPreferredDevice(input); rec=candidate; rate=r; break } else candidate.release()
            } catch(_:Exception) {}
        }
        if(rec==null) {
            logEvent("RECOVERY_CREATE_FAILED rateCandidates=48000,44100,16000,8000")
            if(fromRecovery && running) {
                recoveryPending=false
                runOnUiThread { status.text="Odzyskiwanie audio: ponowna próba za 1 s…" }
                handler.postDelayed({ if(running && !recoveryPending) recoverRecorder("retry after create failure") },1000)
            } else { status.text="Nie udało się utworzyć AudioRecord."; stopCapture() }
            return
        }
        try {
            recorder=rec
            logEvent("RECORDER created rate=$rate state=${rec.state}")
            rec.startRecording()
            if(rec.recordingState!=AudioRecord.RECORDSTATE_RECORDING) error("AudioRecord nie rozpoczął nagrywania")
            running=true
            recoveryPending=false
            if(playback) updatePlaybackRoute()
            waterfall.sampleRate=rate
            routeWatchActive=true; handler.removeCallbacks(routeWatch); handler.post(routeWatch)
            logEvent("CAPTURE_STARTED rate=$rate recordingState=${rec.recordingState} route=${rec.routedDevice?.let { typeName(it) } ?: "null"}")
            status.text="RECORDING • ${typeName(input)} • $rate Hz • nadzór routingu aktywny"
            playbackQueue.clear(); fftQueue.clear()
        fftWorker=Thread { fftLoop() }.apply { name="FX4CR-FFT"; start() }
        worker=Thread { captureLoop() }.apply { name="FX4CR-Capture"; start() }
        if(playback && player != null) startPlaybackWorker(player!!)
        } catch(e:Exception) { status.text="Błąd startu: ${e.message}"; stopCapture() }
    }
    private fun offerLatest(queue: ArrayBlockingQueue<ShortArray>, data: ShortArray) {
        val copy = data.copyOf()
        if (!queue.offer(copy)) { queue.poll(); queue.offer(copy) }
    }

    private fun captureLoop() {
        val chunk=ShortArray(1024)
        var total=0L
        var lastDataAt=android.os.SystemClock.elapsedRealtime()
        val activeRecorder=recorder ?: return
        while(running) {
            val n=try { activeRecorder.read(chunk,0,chunk.size,AudioRecord.READ_NON_BLOCKING) }
                catch(e:Exception) { if(running) logEvent("EXCEPTION AudioRecord.read " + e.javaClass.simpleName + ": " + e.message); -1 }
            if(n>0) {
                lastDataAt=android.os.SystemClock.elapsedRealtime(); total+=n
                var sum=0.0; var peak=0
                for(i in 0 until n) { val v=chunk[i].toInt(); sum+=v.toDouble()*v; peak=max(peak,abs(v)) }
                val rms=sqrt(sum/n).toInt()
                val db=if(rms==0)-120.0 else 20*log10(rms/32768.0)
                offerLatest(fftQueue, chunk.copyOf(n))
                if(playback) offerLatest(playbackQueue, chunk.copyOf(n))
                if(total == n.toLong() || total % 16384L < n) logEvent("CAPTURE samples=" + total + " read=" + n + " rate=" + rate + " recorder=" + activeRecorder.state + "/" + activeRecorder.recordingState + " input=" + (activeRecorder.routedDevice?.let { typeName(it) } ?: "null"))
                runOnUiThread { levels.text="Próbki: $total  RMS: $rms  PEAK: $peak  ${"%.1f".format(java.util.Locale.US,db)} dBFS" }
            } else if(n<0) {
                if(running) {
                    logEvent("ERROR AudioRecord.read=" + n + " state=" + activeRecorder.state + " recordingState=" + activeRecorder.recordingState)
                    requestRecorderRecovery("read error $n")
                }
                break
            } else {
                val stalledFor=android.os.SystemClock.elapsedRealtime()-lastDataAt
                if(stalledFor>=100) {
                    logEvent("WATCHDOG no samples for " + stalledFor + "ms (threshold=100ms) recorder=" + activeRecorder.state + "/" + activeRecorder.recordingState + " SCO=" + sco)
                    requestRecorderRecovery("no samples for ${stalledFor}ms")
                    break
                }
                try { Thread.sleep(5) } catch(_:InterruptedException) { break }
            }
        }
        logEvent("CAPTURE_THREAD_EXIT running=" + running)
        if(running) runOnUiThread { status.text="Wątek przechwytywania zakończył pracę." }
    }

    private fun requestRecorderRecovery(reason:String) {
        if(!running || recoveryPending) return
        recoveryPending=true
        handler.post { recoverRecorder(reason) }
    }

    private fun recoverRecorder(reason:String) {
        if(!running) { recoveryPending=false; return }
        if(worker?.isAlive == true) {
            handler.postDelayed({ recoverRecorder(reason) },50)
            return
        }
        val input=inputs.getOrNull(inputSpinner.selectedItemPosition)
        val output=outputs.getOrNull(outputSpinner.selectedItemPosition)
        if(input==null) {
            logEvent("RECOVERY_ABORT no selected input")
            recoveryPending=false
            return
        }
        recoveryAttempts++
        logEvent("RECOVERY attempt=$recoveryAttempts reason=$reason SCO=$sco")
        runOnUiThread { status.text="Odzyskiwanie audio • próba $recoveryAttempts…" }
        try { recorder?.stop() } catch(_:Exception) {}
        try { recorder?.release() } catch(_:Exception) {}
        recorder=null
        playbackQueue.clear()
        fftQueue.clear()
        worker=null
        createRecorder(input,output,fromRecovery=true)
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
                } catch(_:InterruptedException) { break }
                catch(e:Exception) { if(running) logEvent("PLAYBACK_ERROR " + e.javaClass.simpleName + ": " + e.message) }
            }
            logEvent("PLAYBACK_THREAD_EXIT")
        }.apply { name="FX4CR-Playback"; start() }
    }
    private fun stopCapture() {
        logEvent("STOP requested running=$running SCO=$sco")
        running=false
        recoveryPending=false
        routeWatchActive=false; handler.removeCallbacks(routeWatch)
        try{recorder?.stop()}catch(_:Exception){}
        try{recorder?.release()}catch(_:Exception){}
        recorder=null
        try{player?.pause();player?.flush();player?.stop();player?.release()}catch(_:Exception){}
        player=null; worker?.interrupt(); worker=null; playbackWorker?.interrupt(); playbackWorker=null; fftWorker?.interrupt(); fftWorker=null; playbackQueue.clear(); fftQueue.clear()
        if(sco) {
            try{@Suppress("DEPRECATION") audioManager.isSpeakerphoneOn=false; @Suppress("DEPRECATION") audioManager.isBluetoothScoOn=false; @Suppress("DEPRECATION") audioManager.stopBluetoothSco(); audioManager.mode=oldMode}catch(_:Exception){}
            sco=false
        }
        logEvent("STOP completed")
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