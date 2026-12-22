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
import android.widget.Button
import android.widget.LinearLayout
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
    private var started = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fine = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarse = grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fine || coarse) startGps() else {
            status.text = "Brak zgody na lokalizację. Włącz uprawnienie w ustawieniach aplikacji."
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            coordinates.text = String.format(Locale.US, "%.6f, %.6f", location.latitude, location.longitude)
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(location.time))
            details.text = "Dokładność: ±${location.accuracy.toInt()} m\nŹródło: ${location.provider ?: "nieznane"}\nAktualizacja: $time"
            status.text = "GPS działa — odebrano pozycję."
        }
        override fun onProviderEnabled(provider: String) { status.text = "GPS włączony: $provider" }
        override fun onProviderDisabled(provider: String) { status.text = "GPS wyłączony: $provider" }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 24)
            gravity = Gravity.TOP
        }
        fun makeText(value: String, size: Float = 18f) = TextView(this).apply {
            text = value
            textSize = size
            setPadding(0, 12, 0, 12)
        }
        root.addView(makeText("SP9MLI-7 · APRS HF Tracker", 23f))
        root.addView(makeText("Etap 1 — natywny GPS Android"))
        status = makeText("GPS nieuruchomiony.")
        coordinates = makeText("Brak współrzędnych", 26f)
        details = makeText("Dokładność, źródło i czas aktualizacji pojawią się po uzyskaniu pozycji.", 14f)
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
        root.addView(makeText("Konfiguracja APRS pozostaje: SP9MLI-7 → APEMLI", 14f))
        setContentView(root)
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
                status.text = "Brak włączonego dostawcy lokalizacji. Włącz lokalizację w Androidzie."
                return
            }
            val provider = when {
                providers.contains(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                providers.contains(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> providers.first()
            }
            locationManager.getLastKnownLocation(provider)?.let { listener.onLocationChanged(it) }
            locationManager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
            started = true
            status.text = "Oczekiwanie na pozycję z $provider…"
        } catch (e: SecurityException) {
            status.text = "Android odmówił dostępu do lokalizacji: ${e.message}"
        } catch (e: Exception) {
            status.text = "Błąd GPS: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun stopGps() {
        if (started) locationManager.removeUpdates(listener)
        started = false
    }

    override fun onPause() {
        super.onPause()
        stopGps()
    }
}
