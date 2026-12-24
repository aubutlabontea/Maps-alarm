package fr.proxi.wake

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.Color
import android.graphics.Typeface
import android.os.Looper
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupWindow
import android.widget.Filter
import android.text.Editable
import android.text.TextWatcher
import android.os.Handler
import android.graphics.drawable.GradientDrawable
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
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
    private lateinit var addressInput: AutoCompleteTextView
    private lateinit var searchAnchor: View
    private var suggestionsPopup: PopupWindow? = null
    private lateinit var radiusPicker: Spinner
    private lateinit var destinationLabel: TextView
    private lateinit var searchStatus: TextView
    private lateinit var trackingButton: Button
    private lateinit var audioModePicker: Spinner
    private var destination: GeoPoint? = null
    private var destinationMarker: Marker? = null
    private var previewMarker: Marker? = null
    private var destinationPopup: PopupWindow? = null
    private var userMarker: Marker? = null
    private val searchHandler = Handler(Looper.getMainLooper())
    private val searchResults = mutableListOf<SearchResult>()
    private val suggestionCache = object : LinkedHashMap<String, List<SearchResult>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SearchResult>>?): Boolean = size > 40
    }
    @Volatile private var latestSearchQuery: String = ""
    private var lastGeoapifyRequestAt: Long = 0L
    private lateinit var suggestionAdapter: ArrayAdapter<String>
    private val searchExecutor = Executors.newSingleThreadExecutor()
    private var searchRunnable: Runnable? = null
    private var locationListener: LocationListener? = null
    private var currentUserPoint: GeoPoint? = null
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
        restoreDestination()
        requestLocationAccess()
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
        searchExecutor.shutdown()
        searchHandler.removeCallbacksAndMessages(null)
        map.onDetach()
        super.onDestroy()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 14, 18, 10)
            setBackgroundColor(Color.rgb(10, 12, 15))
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
        val searchShell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(14, 0, 8, 0)
            background = GradientDrawable().apply {
                setColor(Color.rgb(27, 30, 35))
                cornerRadius = 24f
                setStroke(1, Color.rgb(55, 61, 68))
            }
        }
        addressInput = AutoCompleteTextView(this).apply {
            hint = "Rechercher un lieu ou une adresse"
            setSingleLine(true)
            textSize = 17f
            setTextColor(Color.rgb(245, 247, 250))
            setHintTextColor(Color.rgb(145, 153, 164))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            threshold = 1
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(4, 0, 4, 0)
            suggestionAdapter = object : ArrayAdapter<String>(
                this@MainActivity,
                android.R.layout.simple_dropdown_item_1line,
                mutableListOf()
            ) {
                private val showAllFilter = object : Filter() {
                    override fun performFiltering(constraint: CharSequence?): FilterResults {
                        val labels = searchResults.map { it.label }
                        return FilterResults().apply {
                            values = labels
                            count = labels.size
                        }
                    }

                    override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                        notifyDataSetChanged()
                    }
                }
                override fun getFilter(): Filter = showAllFilter
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard()
                    searchAddress()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    schedulePlaceSearch(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        searchShell.addView(addressInput, LinearLayout.LayoutParams(0, 62, 1f))
        searchShell.addView(object : View(this) {
            private val lens = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(95, 190, 150)
                style = Paint.Style.STROKE
                strokeWidth = 2.6f * resources.displayMetrics.density
                strokeCap = Paint.Cap.ROUND
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val cx = width / 2f - 2f * resources.displayMetrics.density
                val cy = height / 2f - 2f * resources.displayMetrics.density
                val radius = 7f * resources.displayMetrics.density
                canvas.drawCircle(cx, cy, radius, lens)
                canvas.drawLine(
                    cx + radius * 0.7f, cy + radius * 0.7f,
                    cx + radius * 1.55f, cy + radius * 1.55f, lens
                )
            }
        }.apply {
            isClickable = true
            contentDescription = "Rechercher"
            setOnClickListener { hideKeyboard(); searchAddress() }
        }, LinearLayout.LayoutParams((46 * resources.displayMetrics.density).toInt(), (58 * resources.displayMetrics.density).toInt()))
        searchAnchor = searchShell
        searchRow.addView(searchShell, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 66))
        root.addView(searchRow)
        // Reserved space for a future non-intrusive top AdMob banner.
        val topAdPlaceholder = TextView(this).apply {
            text = "PUBLICITÉ"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(105, 116, 126))
            background = GradientDrawable().apply {
                setColor(Color.rgb(17, 20, 24))
                cornerRadius = 10f
                setStroke(1, Color.rgb(38, 44, 50))
            }
        }
        val topAdHeight = (48 * resources.displayMetrics.density).toInt()
        root.addView(topAdPlaceholder,  LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, topAdHeight
        ).apply { bottomMargin = (6 * resources.displayMetrics.density).toInt() })

        val instruction = TextView(this).apply {
            text = "Choisissez votre destination"
            textSize = 14f
            setTextColor(Color.rgb(190, 198, 208))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(2, 12, 2, 10)
        }
        root.addView(instruction)
        searchStatus = TextView(this).apply {
            text = "Saisissez au moins 2 caractères pour rechercher"
            textSize = 11f
            setTextColor(Color.rgb(145, 153, 164))
            setPadding(2, 0, 2, 6)
        }
        root.addView(searchStatus)

        map = MapView(this).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            isTilesScaledToDpi = true
            setFlingEnabled(true)
            setBuiltInZoomControls(false)
            controller.setZoom(4.0)
            controller.setCenter(GeoPoint(56.0, -96.0))
            overlays.add(MapEventsOverlay(this@MainActivity, object : MapEventsReceiver {
                override fun singleTapConfirmedHelper(point: GeoPoint): Boolean {
                    showDestinationPreview(point)
                    return true
                }

                override fun longPressHelper(point: GeoPoint): Boolean {
                    showDestinationPreview(point)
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
            text = "Aucune destination sélectionnée"
            textSize = 14f
            setTextColor(Color.rgb(245, 247, 250))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(2, 12, 8, 12)
        }
        destinationRow.addView(destinationLabel, LinearLayout.LayoutParams(0, -2, 1f))
        radiusPicker = Spinner(this).apply {
            adapter = darkSpinnerAdapter(listOf("500 m", "1 km", "2 km", "5 km", "10 km"))
            background = roundedDarkControl()
            setSelection(2)
        }
        destinationRow.addView(radiusPicker)
        root.addView(destinationRow)

        val audioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        audioRow.addView(TextView(this).apply {
            text = "Son de l'alarme"
            textSize = 14f
            setTextColor(Color.rgb(190, 198, 208))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(2, 12, 8, 12)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        audioModePicker = Spinner(this).apply {
            adapter = darkSpinnerAdapter(listOf("Haut-parleur du téléphone", "Écouteurs connectés seulement"))
            setSelection(getSharedPreferences(PREFERENCES, MODE_PRIVATE).getInt(KEY_AUDIO_MODE, 0))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putInt(KEY_AUDIO_MODE, position).apply()
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        }
        audioModePicker.background = roundedDarkControl()
        audioRow.addView(audioModePicker)
        root.addView(audioRow)

        trackingButton = Button(this).apply {
            text = "Démarrer l'alerte"
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(49, 143, 112))
                cornerRadius = 18f
            }
            stateListAnimator = null
            setPadding(18, 8, 18, 8)
            isEnabled = false
            setOnClickListener { toggleTracking() }
        }
        root.addView(trackingButton)
        // Reserved space for a future non-intrusive AdMob banner.
        val adPlaceholder = TextView(this).apply {
            text = "Espace publicitaire"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(105, 116, 126))
            background = GradientDrawable().apply {
                setColor(Color.rgb(17, 20, 24))
                cornerRadius = 10f
                setStroke(1, Color.rgb(38, 44, 50))
            }
        }
        val adHeight = (48 * resources.displayMetrics.density).toInt()
        root.addView(adPlaceholder, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, adHeight
        ).apply { topMargin = (6 * resources.displayMetrics.density).toInt() })
        val attribution = TextView(this).apply {
            text = "Carte © OpenStreetMap contributors"
            textSize = 10f
            setTextColor(Color.rgb(125, 134, 145))
            gravity = Gravity.END
            setPadding(0, 8, 2, 2)
        }
        root.addView(attribution)
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun roundedDarkControl(): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.rgb(27, 30, 35))
            cornerRadius = 14f
            setStroke(1, Color.rgb(55, 61, 68))
        }

    private fun darkSpinnerAdapter(items: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            private fun style(view: View): View {
                (view as? TextView)?.apply {
                    setTextColor(Color.rgb(245, 247, 250))
                    textSize = 14f
                    setPadding(
                        (12 * resources.displayMetrics.density).toInt(),
                        (10 * resources.displayMetrics.density).toInt(),
                        (12 * resources.displayMetrics.density).toInt(),
                        (10 * resources.displayMetrics.density).toInt()
                    )
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(27, 30, 35))
                    }
                }
                return view
            }

            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return style(super.getView(position, convertView, parent))
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return style(super.getDropDownView(position, convertView, parent))
            }
        }.apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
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
        currentUserPoint = point
        if (userMarker == null) {
            userMarker = Marker(map).apply {
                title = "Votre position"
                icon = makeUserLocationIcon()
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            }
            map.overlays.add(userMarker)
        }
        userMarker?.position = point
        map.invalidate()
        if (map.zoomLevelDouble < 10.0) {
            map.controller.setZoom(15.0)
            map.controller.animateTo(point)
        }
    }

    private fun makeDestinationIcon(): BitmapDrawable {
        val size = (44 * resources.displayMetrics.density).toInt().coerceAtLeast(44)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val center = size / 2f
        paint.color = Color.argb(55, 40, 220, 120)
        canvas.drawCircle(center, center, center * 0.95f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(center, center, center * 0.68f, paint)
        paint.color = Color.rgb(39, 190, 105)
        canvas.drawCircle(center, center, center * 0.53f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(center, center, center * 0.19f, paint)
        return BitmapDrawable(resources, bitmap)
    }

    private fun makeUserLocationIcon(): BitmapDrawable {
        val size = (24 * resources.displayMetrics.density).toInt().coerceAtLeast(24)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val center = size / 2f
        paint.color = Color.WHITE
        canvas.drawCircle(center, center, center - 1f, paint)
        paint.color = Color.rgb(24, 170, 95)
        canvas.drawCircle(center, center, center * 0.68f, paint)
        return BitmapDrawable(resources, bitmap)
    }

    private data class SearchResult(val label: String, val point: GeoPoint)

    private fun schedulePlaceSearch(query: String) {
        searchRunnable?.let(searchHandler::removeCallbacks)
        val normalized = query.trim().lowercase(Locale.ROOT)
        latestSearchQuery = normalized
        if (normalized.length < 2) {
            searchResults.clear()
            searchStatus.text = "Saisissez au moins 2 caractères pour rechercher"
            suggestionsPopup?.dismiss()
            suggestionsPopup = null
            return
        }
        val cached = suggestionCache[normalized]
        if (cached != null) {
            searchResults.clear()
            searchResults.addAll(cached)
            suggestionAdapter.clear()
            suggestionAdapter.addAll(cached.map { it.label })
            suggestionAdapter.notifyDataSetChanged()
            searchStatus.text = cached.size.toString() + " suggestion(s) en cache"
            if (cached.isNotEmpty() && addressInput.hasFocus()) showSuggestions(cached)
            return
        }
        searchStatus.text = "Recherche des adresses…"
        searchRunnable = Runnable { fetchPlaceSuggestions(query.trim()) }
        searchHandler.postDelayed(searchRunnable!!, 1000L)
    }

    private fun showSuggestions(results: List<SearchResult>) {
        suggestionsPopup?.dismiss()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 4, 0, 4)
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 34, 39))
                cornerRadius = 14f
                setStroke(1, Color.rgb(65, 75, 82))
            }
        }
        results.take(7).forEach { result ->
            val item = TextView(this).apply {
                text = result.label
                textSize = 15f
                setTextColor(Color.rgb(245, 247, 250))
                setPadding(18, 14, 18, 14)
                setOnClickListener {
                    suggestionsPopup?.dismiss()
                    suggestionsPopup = null
                    hideKeyboard()
                    addressInput.setText(result.label)
                    addressInput.clearFocus()
                    setDestination(result.point)
                    map.controller.animateTo(result.point)
                    map.controller.setZoom(16.0)
                }
            }
            panel.addView(item, LinearLayout.LayoutParams(-1, -2))
            if (result != results.last()) {
                panel.addView(View(this).apply {
                    setBackgroundColor(Color.rgb(55, 61, 68))
                }, LinearLayout.LayoutParams(-1, 1))
            }
        }
        suggestionsPopup = PopupWindow(
            panel,
            searchAnchor.width.coerceAtLeast((280 * resources.displayMetrics.density).toInt()),
            -2,
            false
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            elevation = 12f * resources.displayMetrics.density
        }
        searchAnchor.post {
            if (addressInput.hasFocus() && !isFinishing) {
                suggestionsPopup?.showAsDropDown(searchAnchor, 0, 4)
            }
        }
    }

    private fun fetchPlaceSuggestions(query: String) {
        searchExecutor.execute {
            val normalized = query.trim().lowercase(Locale.ROOT)
            if (normalized != latestSearchQuery) return@execute
            val waitMs = 1100L - (System.currentTimeMillis() - lastGeoapifyRequestAt)
            if (waitMs > 0) Thread.sleep(waitMs)
            if (normalized != latestSearchQuery) return@execute
            lastGeoapifyRequestAt = System.currentTimeMillis()

            val apiKey = BuildConfig.GEOAPIFY_API_KEY
            var usedPhotonFallback = false
            var found: List<SearchResult> = emptyList()
            var failureReason: String? = null

            if (apiKey.isNotBlank()) {
                try {
                    val encoded = java.net.URLEncoder.encode(query, "UTF-8")
                    val encodedKey = java.net.URLEncoder.encode(apiKey, "UTF-8")
                    val language = Locale.getDefault().language.take(2)
                    // Prefer places within 50 km of the user, while keeping results in Canada.
                    val nearbyBias = currentUserPoint?.let {
                        "&bias=circle:${it.longitude},${it.latitude},50000"
                    }.orEmpty()
                    val url = URL(
                        "https://api.geoapify.com/v1/geocode/autocomplete?text=$encoded&limit=10&format=json&lang=$language$nearbyBias&filter=countrycode:ca&apiKey=$encodedKey"
                    )
                    val connection = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 12000
                        readTimeout = 12000
                        setRequestProperty("User-Agent", "ProxiWake/1.0")
                        setRequestProperty("Accept", "application/json")
                    }
                    try {
                        val responseCode = connection.responseCode
                        if (responseCode !in 200..299) {
                            val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                            throw IOException("Geoapify HTTP $responseCode ${detail?.take(120).orEmpty()}")
                        }
                        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        val results = json.optJSONArray("results") ?: throw IOException("Réponse Geoapify invalide")
                        val parsed = mutableListOf<SearchResult>()
                        for (i in 0 until results.length()) {
                            val item = results.optJSONObject(i) ?: continue
                            val lat = item.optDouble("lat", Double.NaN)
                            val lon = item.optDouble("lon", Double.NaN)
                            if (!lat.isFinite() || !lon.isFinite()) continue
                            val label = item.optString("formatted").takeIf { it.isNotBlank() } ?: continue
                            parsed.add(SearchResult(label, GeoPoint(lat, lon)))
                        }
                        found = parsed
                    } finally {
                        connection.disconnect()
                    }
                } catch (exception: Exception) {
                    failureReason = exception.message ?: exception.javaClass.simpleName
                }
            } else {
                failureReason = "Clé Geoapify manquante"
            }

            // Photon is a backup when Geoapify is unavailable, quota-limited, or returns no matches.
            if (found.isEmpty()) {
                try {
                    val encoded = java.net.URLEncoder.encode(query, "UTF-8")
                    val locationBias = currentUserPoint?.let {
                        "&lat=${it.latitude}&lon=${it.longitude}"
                    }.orEmpty()
                    val language = Locale.getDefault().language.take(2)
                    val url = URL("https://photon.komoot.io/api/?q=$encoded&limit=10&lang=$language$locationBias")
                    val connection = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 12000
                        readTimeout = 12000
                        setRequestProperty("User-Agent", "ProxiWake/1.0")
                        setRequestProperty("Accept", "application/json")
                    }
                    try {
                        val responseCode = connection.responseCode
                        if (responseCode !in 200..299) throw IOException("Photon HTTP $responseCode")
                        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        val features = json.optJSONArray("features") ?: throw IOException("Réponse Photon invalide")
                        val parsed = mutableListOf<SearchResult>()
                        for (i in 0 until features.length()) {
                            val feature = features.optJSONObject(i) ?: continue
                            val props = feature.optJSONObject("properties") ?: continue
                            val country = props.optString("country")
                            if (country.isNotBlank() && !country.equals("Canada", ignoreCase = true)) continue
                            val geometry = feature.optJSONObject("geometry") ?: continue
                            val coords = geometry.optJSONArray("coordinates") ?: continue
                            if (coords.length() < 2) continue
                            val name = props.optString("name").takeIf { it.isNotBlank() } ?: continue
                            val label = listOf(name, props.optString("street"), props.optString("housenumber"), props.optString("city"), props.optString("state"), country)
                                .filter { it.isNotBlank() }.distinct().joinToString(", ")
                            parsed.add(SearchResult(label, GeoPoint(coords.getDouble(1), coords.getDouble(0))))
                        }
                        found = parsed
                        usedPhotonFallback = true
                    } finally {
                        connection.disconnect()
                    }
                } catch (exception: Exception) {
                    if (failureReason == null) failureReason = exception.message ?: exception.javaClass.simpleName
                }
            }

            runOnUiThread {
                if (addressInput.text.toString().trim() != query) return@runOnUiThread
                suggestionCache[query.lowercase(Locale.ROOT)] = found.toList()
                searchResults.clear()
                searchResults.addAll(found)
                suggestionAdapter.clear()
                suggestionAdapter.addAll(found.map { it.label })
                suggestionAdapter.notifyDataSetChanged()
                searchStatus.text = when {
                    found.isEmpty() -> "Aucune suggestion trouvée. Essayez une recherche plus précise."
                    usedPhotonFallback -> "${found.size} suggestion(s) trouvée(s) (service de secours Photon)"
                    else -> "${found.size} suggestion(s) près de votre position"
                }
                if (found.isNotEmpty() && addressInput.hasFocus()) {
                    showSuggestions(found)
                } else {
                    suggestionsPopup?.dismiss()
                    suggestionsPopup = null
                }
            }
        }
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
                        hideKeyboard()
                        addressInput.clearFocus()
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

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(addressInput.windowToken, 0)
    }

    private fun showDestinationPreview(point: GeoPoint) {
        destinationPopup?.dismiss()
        previewMarker?.let(map.overlays::remove)
        previewMarker = Marker(map).apply {
            position = point
            title = "Nouvelle position"
            icon = makePreviewIcon()
            alpha = 0.48f
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        }
        map.overlays.add(previewMarker)
        map.invalidate()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(14, 10, 14, 10)
            background = GradientDrawable().apply {
                setColor(Color.rgb(27, 33, 30))
                cornerRadius = 16f
                setStroke(1, Color.rgb(65, 190, 125))
            }
        }
        content.addView(TextView(this).apply {
            text = "Définir cette position ?"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        content.addView(Button(this).apply {
            text = "Confirmer"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(49, 143, 112))
                cornerRadius = 12f
            }
            setOnClickListener {
                destinationPopup?.dismiss()
                destinationPopup = null
                previewMarker?.let(map.overlays::remove)
                previewMarker = null
                setDestination(point)
            }
        })
        destinationPopup = PopupWindow(content, (190 * resources.displayMetrics.density).toInt(), -2, true).apply {
            isOutsideTouchable = true
            setOnDismissListener {
                previewMarker?.let(map.overlays::remove)
                previewMarker = null
                map.invalidate()
            }
        }
        map.post {
            val screen = map.projection.toPixels(point, null)
            val popupWidth = (190 * resources.displayMetrics.density).toInt()
            val x = (screen.x - popupWidth / 2).coerceIn(0, (map.width - popupWidth).coerceAtLeast(0))
            val y = (screen.y - (100 * resources.displayMetrics.density).toInt()).coerceAtLeast(0)
            destinationPopup?.showAtLocation(map, Gravity.TOP or Gravity.START, map.left + x, map.top + y)
        }
    }

    private fun makePreviewIcon(): BitmapDrawable {
        val size = (48 * resources.displayMetrics.density).toInt().coerceAtLeast(48)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val center = size / 2f
        paint.color = Color.WHITE
        canvas.drawCircle(center, center, center * 0.48f, paint)
        paint.color = Color.rgb(49, 143, 112)
        canvas.drawCircle(center, center, center * 0.34f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(center, center, center * 0.12f, paint)
        return BitmapDrawable(resources, bitmap)
    }

    private fun setDestination(point: GeoPoint) {
        destination = point
        destinationMarker?.let(map.overlays::remove)
        destinationMarker = Marker(map).apply {
            position = point
            title = "Destination"
            icon = makeDestinationIcon()
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        }
        map.overlays.add(destinationMarker)
        map.invalidate()
        destinationLabel.text = "Destination sélectionnée"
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
            .putExtra(ProximityService.EXTRA_HEADPHONES_ONLY, audioModePicker.selectedItemPosition == 1)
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
        private const val KEY_AUDIO_MODE = "audio_mode"
        private const val REQUEST_PERMISSIONS = 100
        private const val REQUEST_LOCATION_PERMISSION = 101
    }
}
