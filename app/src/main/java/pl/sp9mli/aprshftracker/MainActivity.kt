package pl.sp9mli.aprshftracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var locationManager: LocationManager
    private lateinit var status: TextView
    private lateinit var coordinates: TextView
    private lateinit var details: TextView
    private lateinit var framePreview: TextView
    private lateinit var sourceField: EditText
    private lateinit var destinationField: EditText
    private lateinit var pathField: EditText
    private lateinit var symbolField: EditText
    private lateinit var commentField: EditText
    private var started = false
    private var latestLocation: Location? = null

    private val prefs by lazy { getSharedPreferences("aprs_settings", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fine = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarse = grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fine || coarse) startGps() else status.text = "Brak zgody na lokalizację."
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        fun text(value: String, size: Float = 16f) = TextView(this).apply {
            this.text = value
            textSize = size
            setPadding(0, 10, 0, 8)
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

        root.addView(text("SP9MLI-7 · APRS HF Tracker", 23f))
        root.addView(text("Etap 2 — konfiguracja APRS i podgląd ramki"))
        status = text("GPS nieuruchomiony.")
        coordinates = text("Brak współrzędnych GPS", 22f)
        details = text("Uruchom GPS, aby pobrać pozycję.", 13f)
        root.addView(status)
        root.addView(coordinates)
        root.addView(details)
        root.addView(Button(this).apply {
            text = "URUCHOM / ODŚWIEŻ GPS"
            setOnClickListener { requestGpsPermissionOrStart() }
        })
        root.addView(Button(this).apply {
            text = "ZATRZYMAJ GPS"
            setOnClickListener { stopGps(); status.text = "GPS zatrzymany." }
        })

        root.addView(text("USTAWIENIA APRS", 20f))
        sourceField = field("Znak wywoławczy / SSID", "source", "SP9MLI-7")
        destinationField = field("Destination / TOCALL", "destination", "APEMLI")
        pathField = field("Ścieżka (testowa)", "path", "WIDE1-1")
        symbolField = field("Symbol APRS (tabela + kod)", "symbol", "/[")
        commentField = field("Komentarz", "comment", "FX4CR + Android HF tracker test")

        val save = Button(this).apply {
            text = "ZAPISZ USTAWIENIA APRS"
            setOnClickListener {
                prefs.edit()
                    .putString("source", sourceField.text.toString().trim())
                    .putString("destination", destinationField.text.toString().trim())
                    .putString("path", pathField.text.toString().trim())
                    .putString("symbol", symbolField.text.toString().trim())
                    .putString("comment", commentField.text.toString().trim())
                    .apply()
                status.text = "Ustawienia APRS zapisane w telefonie."
                refreshFrame()
            }
        }
        root.addView(save)
        root.addView(text("PODGLĄD RAMKI APRS", 20f))
        framePreview = text("Brak pozycji GPS — nie można jeszcze zbudować ramki.", 15f)
        framePreview.setTextIsSelectable(true)
        root.addView(framePreview)
        root.addView(Button(this).apply {
            text = "ODŚWIEŻ PODGLĄD RAMKI"
            setOnClickListener { refreshFrame() }
        })
        root.addView(text("To tylko podgląd tekstowej ramki. Aplikacja nie nadaje jeszcze przez radio ani Internet.", 13f))
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        latestLocation = savedInstanceState?.let {
            val lat = it.getDouble("lat", Double.NaN)
            val lon = it.getDouble("lon", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) null else Location("saved").apply { latitude = lat; longitude = lon }
        }
        latestLocation?.let { updateLocationDisplay(it) }
        refreshFrame()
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
        else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    @Suppress("MissingPermission")
    private fun startGps() {
        if (!hasLocationPermission()) return
        try {
            val providers = locationManager.getProviders(true)
            if (providers.isEmpty()) {
                status.text = "Brak włączonego dostawcy lokalizacji."
                return
            }
            val provider = if (providers.contains(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER
                else if (providers.contains(LocationManager.NETWORK_PROVIDER)) LocationManager.NETWORK_PROVIDER else providers.first()
            locationManager.getLastKnownLocation(provider)?.let { listener.onLocationChanged(it) }
            locationManager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
            started = true
            status.text = "Oczekiwanie na pozycję z $provider…"
        } catch (e: Exception) {
            status.text = "Błąd GPS: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun stopGps() {
        if (started) locationManager.removeUpdates(listener)
        started = false
    }

    private fun refreshFrame() {
        val loc = latestLocation
        if (loc == null) {
            framePreview.text = "Brak pozycji GPS — uruchom GPS, aby zbudować ramkę."
            return
        }
        val source = sourceField.text.toString().trim().ifBlank { "SP9MLI-7" }
        val destination = destinationField.text.toString().trim().ifBlank { "APEMLI" }
        val path = pathField.text.toString().trim()
        val symbol = symbolField.text.toString().trim().ifBlank { "/[" }
        val comment = commentField.text.toString().trim()
        if (symbol.length != 2) {
            framePreview.text = "Symbol musi mieć dokładnie 2 znaki, np. /["
            return
        }
        val lat = formatCoordinate(loc.latitude, true)
        val lon = formatCoordinate(loc.longitude, false)
        val route = if (path.isBlank()) "" else ",$path"
        framePreview.text = "$source>$destination$route:!$lat$symbol$lon$comment"
    }

    private fun formatCoordinate(value: Double, latitude: Boolean): String {
        val absolute = kotlin.math.abs(value)
        var degrees = absolute.toInt()
        var minutes = (absolute - degrees) * 60.0
        minutes = kotlin.math.round(minutes * 100.0) / 100.0
        if (minutes >= 60.0) { degrees += 1; minutes = 0.0 }
        val hemisphere = if (latitude) { if (value >= 0) "N" else "S" } else { if (value >= 0) "E" else "W" }
        return if (latitude) String.format(Locale.US, "%02d%05.2f%s", degrees, minutes, hemisphere)
            else String.format(Locale.US, "%03d%05.2f%s", degrees, minutes, hemisphere)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        latestLocation?.let { outState.putDouble("lat", it.latitude); outState.putDouble("lon", it.longitude) }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        super.onPause()
        stopGps()
    }
}
