package fr.proxi.wake

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.events.MapEventsReceiver
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var map: MapView
    private lateinit var locationManager: LocationManager
    private lateinit var addressInput: EditText
    private lateinit var radiusPicker: Spinner
    private lateinit var destinationLabel: TextView
    private lateinit var trackingButton: Button
    private var destination: GeoPoint? = null
    private var destinationMarker: Marker? = null
    private val geocoderExecutor = Executors.newSingleThreadExecutor()
    private var pendingStart = false

    private val trackingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateTrackingButton(intent?.getBooleanExtra(ProximityService.EXTRA_TRACKING, false) == true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().userAgentValue = packageName
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        buildScreen()
        requestLocationAccess()
        restoreDestination()
        updateTrackingButton(
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).getBoolean(KEY_TRACKING, false)
        )
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ProximityService.ACTION_TRACKING_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(trackingReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(trackingReceiver, filter)
        }
    }

    override fun onStop() {
        unregisterReceiver(trackingReceiver)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        map.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        geocoderExecutor.shutdown()
        map.onDetach()
        super.onDestroy()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 8)
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(
                    16 + insets.systemWindowInsetLeft,
                    12 + insets.systemWindowInsetTop,
                    16 + insets.systemWindowInsetRight,
                    8 + insets.systemWindowInsetBottom
                )
                insets
            }
        }

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addressInput = EditText(this).apply {
            hint = "Rechercher une adresse ou un lieu"
            setSingleLine(true)
        }
        searchRow.addView(addressInput, LinearLayout.LayoutParams(0, 52, 1f))
        searchRow.addView(Button(this).apply {
            text = "Chercher"
            setOnClickListener { searchAddress() }
        })
        root.addView(searchRow)

        val instruction = TextView(this).apply {
            text = "Choisissez la destination en touchant la carte, ou recherchez une adresse."
            setPadding(0, 6, 0, 8)
        }
        root.addView(instruction)

        map = MapView(this).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            controller.setZoom(4.0)
            controller.setCenter(GeoPoint(56.0, -96.0))
            overlays.add(MapEventsOverlay(this@MainActivity, object : MapEventsReceiver {
                override fun singleTapConfirmedHelper(point: GeoPoint): Boolean {
                    setDestination(point)
                    return true
                }

                override fun longPressHelper(point: GeoPoint): Boolean {
                    setDestination(point)
                    return true
                }
            }))
        }
        root.addView(map, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val destinationRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        destinationLabel = TextView(this).apply {
            text = "Aucune destination"
            setPadding(0, 8, 8, 8)
        }
        destinationRow.addView(destinationLabel, LinearLayout.LayoutParams(0, -2, 1f))
        radiusPicker = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("500 m", "1 km", "2 km", "5 km", "10 km")
            )
            setSelection(2)
        }
        destinationRow.addView(radiusPicker)
        root.addView(destinationRow)

        trackingButton = Button(this).apply {
            text = "Démarrer l'alerte"
            isEnabled = false
            setOnClickListener { toggleTracking() }
        }
        root.addView(trackingButton)
        val attribution = TextView(this).apply {
            text = "Carte © OpenStreetMap contributors"
            textSize = 11f
            gravity = Gravity.END
        }
        root.addView(attribution)
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun requestLocationAccess() {
        if (hasLocationPermission()) {
            centerOnUserLocation()
        } else {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQUEST_LOCATION_PERMISSION
            )
        }
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    private fun centerOnUserLocation() {
        if (!hasLocationPermission()) return
        try {
            val lastKnown = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { locationManager.isProviderEnabled(it) }
                .mapNotNull { provider -> locationManager.getLastKnownLocation(provider) }
                .maxByOrNull { it.time }

            if (lastKnown != null) {
                showUserLocation(lastKnown)
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        locationManager.removeUpdates(this)
                        showUserLocation(location)
                    }
                }
                val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                    .firstOrNull { locationManager.isProviderEnabled(it) }
                if (provider != null) {
                    locationManager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                } else {
                    Toast.makeText(this, "Activez la localisation de votre téléphone pour centrer la carte.", Toast.LENGTH_LONG).show()
                }
            }
        } catch (exception: SecurityException) {
            Toast.makeText(this, "Autorisation de localisation refusée.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showUserLocation(location: Location) {
        val point = GeoPoint(location.latitude, location.longitude)
        map.controller.setZoom(15.0)
        map.controller.animateTo(point)
    }

    private fun searchAddress() {
        val query = addressInput.text.toString().trim()
        if (query.isEmpty()) {
            addressInput.error = "Saisissez une adresse ou un lieu"
            return
        }
        if (!Geocoder.isPresent()) {
            Toast.makeText(this, "La recherche d'adresse n'est pas disponible sur cet appareil.", Toast.LENGTH_LONG).show()
            return
        }
        geocoderExecutor.execute {
            try {
                @Suppress("DEPRECATION")
                val results = Geocoder(this, Locale.getDefault()).getFromLocationName(query, 1)
                runOnUiThread {
                    val result = results?.firstOrNull()
                    if (result == null) {
                        Toast.makeText(this, "Adresse introuvable.", Toast.LENGTH_SHORT).show()
                    } else {
                        val point = GeoPoint(result.latitude, result.longitude)
                        setDestination(point)
                        map.controller.animateTo(point)
                        map.controller.setZoom(15.0)
                    }
                }
            } catch (exception: IOException) {
                runOnUiThread {
                    Toast.makeText(this, "Impossible de rechercher cette adresse.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setDestination(point: GeoPoint) {
        destination = point
        destinationMarker?.let(map.overlays::remove)
        destinationMarker = Marker(map).apply {
            position = point
            title = "Destination"
        }
        map.overlays.add(destinationMarker)
        map.invalidate()
        destinationLabel.text = String.format(Locale.getDefault(), "%.5f, %.5f", point.latitude, point.longitude)
        trackingButton.isEnabled = true
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
            .putString(KEY_LATITUDE, point.latitude.toString())
            .putString(KEY_LONGITUDE, point.longitude.toString())
            .apply()
    }

    private fun restoreDestination() {
        val prefs = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        val lat = prefs.getString(KEY_LATITUDE, null)?.toDoubleOrNull() ?: return
        val lon = prefs.getString(KEY_LONGITUDE, null)?.toDoubleOrNull() ?: return
        val point = GeoPoint(lat, lon)
        setDestination(point)
        map.controller.setCenter(point)
        map.controller.setZoom(13.0)
    }

    private fun toggleTracking() {
        if (getSharedPreferences(PREFERENCES, MODE_PRIVATE).getBoolean(KEY_TRACKING, false)) {
            startService(Intent(this, ProximityService::class.java).setAction(ProximityService.ACTION_STOP))
            return
        }
        if (!hasRequiredPermissions()) {
            pendingStart = true
            requestPermissions(requiredPermissions(), REQUEST_PERMISSIONS)
            return
        }
        startTracking()
    }

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        return permissions.toTypedArray()
    }

    private fun hasRequiredPermissions(): Boolean {
        val hasLocationPermission =
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasNotificationPermission = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return hasLocationPermission && hasNotificationPermission
    }

    private fun startTracking() {
        val point = destination ?: return
        val radiusMeters = when (radiusPicker.selectedItemPosition) {
            0 -> 500
            1 -> 1_000
            2 -> 2_000
            3 -> 5_000
            else -> 10_000
        }
        val intent = Intent(this, ProximityService::class.java)
            .setAction(ProximityService.ACTION_START)
            .putExtra(ProximityService.EXTRA_LATITUDE, point.latitude)
            .putExtra(ProximityService.EXTRA_LONGITUDE, point.longitude)
            .putExtra(ProximityService.EXTRA_RADIUS, radiusMeters)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION_PERMISSION) {
            if (hasLocationPermission()) {
                centerOnUserLocation()
            } else {
                Toast.makeText(this, "Autorisez la localisation pour afficher la carte autour de vous.", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode != REQUEST_PERMISSIONS) return
        if (pendingStart && hasRequiredPermissions()) {
            pendingStart = false
            startTracking()
        } else if (pendingStart) {
            pendingStart = false
            Toast.makeText(this, "La localisation et les notifications sont nécessaires pour l'alerte.", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateTrackingButton(isTracking: Boolean) {
        trackingButton.text = if (isTracking) "Arrêter l'alerte" else "Démarrer l'alerte"
        trackingButton.isEnabled = isTracking || destination != null
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putBoolean(KEY_TRACKING, isTracking).apply()
    }

    companion object {
        private const val PREFERENCES = "proxi_wake"
        private const val KEY_LATITUDE = "destination_latitude"
        private const val KEY_LONGITUDE = "destination_longitude"
        private const val KEY_TRACKING = "tracking"
        private const val REQUEST_PERMISSIONS = 100
        private const val REQUEST_LOCATION_PERMISSION = 101
    }
}
