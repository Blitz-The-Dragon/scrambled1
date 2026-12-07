package io.github.blitzthedragon.bustracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Geocoder
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import io.github.blitzthedragon.bustracker.data.FeedCatalog
import io.github.blitzthedragon.bustracker.data.Format
import io.github.blitzthedragon.bustracker.data.Geo
import io.github.blitzthedragon.bustracker.data.GtfsRealtime
import io.github.blitzthedragon.bustracker.data.Http
import io.github.blitzthedragon.bustracker.data.HttpStatusException
import io.github.blitzthedragon.bustracker.data.ProtoException
import io.github.blitzthedragon.bustracker.data.RealtimeFeed
import io.github.blitzthedragon.bustracker.data.VehicleRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.infowindow.MarkerInfoWindow
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.io.File
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var map: MapView
    private lateinit var searchInput: EditText
    private lateinit var progress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var infoCard: View
    private lateinit var infoTitle: TextView
    private lateinit var infoSubtitle: TextView
    private lateinit var infoDetails: TextView

    private lateinit var vehicleOverlay: VehicleOverlay
    private lateinit var myLocationOverlay: MyLocationNewOverlay
    private lateinit var copyrightOverlay: CopyrightOverlay
    private var areaMarker: Marker? = null

    private var selectedArea: GeoPoint? = null
    private var catalog: FeedCatalog? = null
    private val catalogLock = Mutex()
    private var feeds: List<RealtimeFeed> = emptyList()
    private val feedStates = HashMap<String, FeedState>()
    private val vehiclesByFeed = HashMap<String, List<Vehicle>>()
    private val lastSuccess = HashMap<String, Long>()
    private var lastUpdated = 0L

    private var discoveryJob: Job? = null
    private var refreshJob: Job? = null
    private var locateJob: Job? = null
    private var inForeground = false
    private val miles = Format.usesMiles()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            hideVehicleInfo()
        }
    }

    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.any { it }) {
            locateUser()
        } else if (selectedArea == null) {
            setStatus(getString(R.string.status_welcome_denied), busy = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        Http.userAgent = "BusTracker/1.0 (Android; $packageName)"

        val osmConfig = Configuration.getInstance()
        osmConfig.load(applicationContext, getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
        osmConfig.userAgentValue = packageName
        osmConfig.osmdroidBasePath = File(cacheDir, "osmdroid")
        osmConfig.osmdroidTileCache = File(cacheDir, "osmdroid/tiles")

        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        map = findViewById(R.id.map)
        searchInput = findViewById(R.id.searchInput)
        progress = findViewById(R.id.progress)
        statusText = findViewById(R.id.statusText)
        infoCard = findViewById(R.id.infoCard)
        infoTitle = findViewById(R.id.infoTitle)
        infoSubtitle = findViewById(R.id.infoSubtitle)
        infoDetails = findViewById(R.id.infoDetails)

        setUpMap()
        setUpControls()
        applyWindowInsets()
        onBackPressedDispatcher.addCallback(this, backCallback)

        val saved = savedArea()
        if (saved != null) {
            map.controller.setZoom(prefs.getFloat(KEY_ZOOM, AREA_ZOOM.toFloat()).toDouble())
            map.controller.setCenter(saved)
            selectArea(saved, moveMap = false)
        } else {
            val inUs = Locale.getDefault().country.equals("US", ignoreCase = true)
            map.controller.setZoom(if (inUs) 4.0 else 3.0)
            map.controller.setCenter(if (inUs) GeoPoint(39.5, -98.35) else GeoPoint(30.0, 10.0))
            setStatus(getString(R.string.status_welcome), busy = false)
            if (hasLocationPermission()) locateUser() else permissionRequest.launch(LOCATION_PERMISSIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        map.onResume()
        if (hasLocationPermission()) myLocationOverlay.enableMyLocation()
        if (feeds.isNotEmpty()) startRefreshLoop()
    }

    override fun onPause() {
        inForeground = false
        refreshJob?.cancel()
        locateJob?.cancel()
        myLocationOverlay.disableMyLocation()
        map.onPause()
        prefs.edit().putFloat(KEY_ZOOM, map.zoomLevelDouble.toFloat()).apply()
        super.onPause()
    }

    override fun onDestroy() {
        map.onDetach()
        super.onDestroy()
    }

    // region Map and controls

    private fun setUpMap() {
        map.setTileSource(TILE_SOURCE)
        map.setMultiTouchControls(true)
        map.setTilesScaledToDpi(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        map.setMinZoomLevel(3.0)
        map.setMaxZoomLevel(19.0)
        map.setVerticalMapRepetitionEnabled(false)
        map.setScrollableAreaLimitLatitude(
            MapView.getTileSystem().maxLatitude,
            MapView.getTileSystem().minLatitude,
            0,
        )

        copyrightOverlay = CopyrightOverlay(this)
        vehicleOverlay = VehicleOverlay(this) { showVehicleInfo(it) }
        myLocationOverlay = MyLocationNewOverlay(GpsMyLocationProvider(this), map)
        val events = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                hideVehicleInfo()
                return false
            }

            override fun longPressHelper(p: GeoPoint?): Boolean {
                if (p == null) return false
                selectArea(GeoPoint(p.latitude, p.longitude), moveMap = false)
                return true
            }
        })
        map.overlays.add(events)
        map.overlays.add(myLocationOverlay)
        map.overlays.add(vehicleOverlay)
        map.overlays.add(copyrightOverlay)
    }

    private fun setUpControls() {
        findViewById<FloatingActionButton>(R.id.locateButton).setOnClickListener { locateUser() }
        findViewById<FloatingActionButton>(R.id.refreshButton).setOnClickListener { refreshNow() }
        findViewById<FloatingActionButton>(R.id.feedsButton).setOnClickListener { showFeedsDialog() }
        findViewById<View>(R.id.infoClose).setOnClickListener { hideVehicleInfo() }
        searchInput.setOnEditorActionListener { view, actionId, event ->
            val enterPressed = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enterPressed) {
                search(view.text.toString())
                true
            } else {
                false
            }
        }
    }

    private fun applyWindowInsets() {
        val root = findViewById<View>(R.id.root)
        val topPanel = findViewById<View>(R.id.topPanel)
        val bottomPanel = findViewById<View>(R.id.bottomPanel)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topPanel.setPadding(bars.left, bars.top, bars.right, 0)
            bottomPanel.setPadding(bars.left, 0, bars.right, bars.bottom)
            copyrightOverlay.setOffset(bars.left + dp(6), bars.bottom + dp(4))
            map.invalidate()
            insets
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            // Older Android can't draw dark navigation buttons, so keep a light scrim behind them.
            window.navigationBarColor = 0x66000000
        }
        val controller = WindowCompat.getInsetsController(window, root)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true
    }

    // endregion

    // region Choosing an area

    private fun hasLocationPermission(): Boolean = LOCATION_PERMISSIONS.any {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun locateUser() {
        if (!hasLocationPermission()) {
            permissionRequest.launch(LOCATION_PERMISSIONS)
            return
        }
        myLocationOverlay.enableMyLocation()
        val known = myLocationOverlay.myLocation?.let { GeoPoint(it.latitude, it.longitude) } ?: recentLastKnownLocation()
        if (known != null) {
            selectArea(known, moveMap = true)
            return
        }
        setStatus(getString(R.string.status_locating), busy = true)
        locateJob?.cancel()
        locateJob = lifecycleScope.launch {
            val deadline = System.currentTimeMillis() + LOCATE_TIMEOUT_MS
            while (isActive && System.currentTimeMillis() < deadline) {
                val fix = myLocationOverlay.myLocation
                if (fix != null) {
                    selectArea(GeoPoint(fix.latitude, fix.longitude), moveMap = true)
                    return@launch
                }
                delay(500)
            }
            setStatus(getString(R.string.status_no_fix), busy = false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun recentLastKnownLocation(): GeoPoint? {
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val best = manager.getProviders(true).mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (e: SecurityException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
        }.maxByOrNull { it.time } ?: return null
        if (System.currentTimeMillis() - best.time > RECENT_FIX_MS) return null
        return GeoPoint(best.latitude, best.longitude)
    }

    private fun savedArea(): GeoPoint? {
        val lat = prefs.getString(KEY_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(KEY_LON, null)?.toDoubleOrNull() ?: return null
        return GeoPoint(lat, lon)
    }

    private fun selectArea(point: GeoPoint, moveMap: Boolean) {
        locateJob?.cancel()
        selectedArea = point
        prefs.edit()
            .putString(KEY_LAT, point.latitude.toString())
            .putString(KEY_LON, point.longitude.toString())
            .apply()
        placeAreaMarker(point)
        if (moveMap) {
            map.controller.animateTo(point, maxOf(map.zoomLevelDouble, AREA_ZOOM), 800L)
        }
        hideVehicleInfo()
        discoverFeeds(point)
    }

    private fun placeAreaMarker(point: GeoPoint) {
        val marker = areaMarker ?: Marker(map).also { created ->
            created.setAnchor(Marker.ANCHOR_CENTER, 0.92f)
            created.setInfoWindow(null as MarkerInfoWindow?)
            created.setOnMarkerClickListener { _, _ -> true }
            created.setTitle(getString(R.string.area_marker))
            ContextCompat.getDrawable(this, R.drawable.ic_area_pin)?.let { created.setIcon(it) }
            map.overlays.add(1, created)
            areaMarker = created
        }
        marker.setPosition(point)
        map.invalidate()
    }

    private fun search(query: String) {
        val text = query.trim()
        if (text.isEmpty()) return
        hideKeyboard()
        lifecycleScope.launch {
            setStatus(getString(R.string.status_searching, text), busy = true)
            val result = withContext(Dispatchers.IO) { geocode(text) }
            if (result == null) {
                setStatus(getString(R.string.status_not_found, text), busy = false)
            } else {
                selectArea(result, moveMap = true)
            }
        }
    }

    /** Android's geocoder first, then OpenStreetMap's Nominatim for phones without one. */
    private fun geocode(query: String): GeoPoint? {
        if (Geocoder.isPresent()) {
            try {
                @Suppress("DEPRECATION")
                val hit = Geocoder(this, Locale.getDefault()).getFromLocationName(query, 1)?.firstOrNull()
                if (hit != null) return GeoPoint(hit.latitude, hit.longitude)
            } catch (e: Exception) {
                // Fall through to Nominatim.
            }
        }
        return try {
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=" +
                URLEncoder.encode(query, "UTF-8")
            val results = JSONArray(String(Http.get(url), Charsets.UTF_8))
            if (results.length() == 0) {
                null
            } else {
                val first = results.getJSONObject(0)
                GeoPoint(first.getString("lat").toDouble(), first.getString("lon").toDouble())
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }

    // endregion

    // region Feeds and vehicles

    private fun discoverFeeds(point: GeoPoint) {
        discoveryJob?.cancel()
        refreshJob?.cancel()
        feeds = emptyList()
        feedStates.clear()
        vehiclesByFeed.clear()
        lastSuccess.clear()
        updateVehicles()
        discoveryJob = lifecycleScope.launch {
            setStatus(getString(R.string.status_finding_feeds), busy = true)
            val country = async(Dispatchers.IO) { countryCodeAt(point) }
            val loaded = loadCatalog()
            if (loaded == null) {
                setStatus(getString(R.string.status_catalog_failed), busy = false)
                return@launch
            }
            val countryHint = withTimeoutOrNull(COUNTRY_LOOKUP_TIMEOUT_MS) { country.await() }
            val found = withContext(Dispatchers.Default) {
                loaded.findNear(point.latitude, point.longitude, countryHint)
            }
            feeds = found
            for (feed in found) feedStates[feed.id] = initialState(feed)
            if (found.isEmpty()) {
                setStatus(getString(R.string.status_no_feeds), busy = false)
            } else {
                setStatus(resources.getQuantityString(R.plurals.status_found_feeds, found.size, found.size), busy = true)
                if (inForeground) startRefreshLoop()
            }
        }
    }

    /** Country of the chosen spot from the phone's geocoder, when it has one. Blocking. */
    private fun countryCodeAt(point: GeoPoint): String? {
        if (!Geocoder.isPresent()) return null
        return try {
            @Suppress("DEPRECATION")
            val address = Geocoder(this, Locale.US).getFromLocation(point.latitude, point.longitude, 1)?.firstOrNull()
            address?.countryCode
        } catch (e: Exception) {
            null
        }
    }

    private fun initialState(feed: RealtimeFeed): FeedState = when {
        feed.needsSpecialAccess -> FeedState.SpecialAccess
        feed.needsApiKey && apiKeyFor(feed) == null -> FeedState.NeedsKey
        else -> FeedState.Loading
    }

    /** The catalog is cached for a few days; a stale copy is still used if the download fails. */
    private suspend fun loadCatalog(): FeedCatalog? = catalogLock.withLock {
        catalog?.let { return@withLock it }
        val loaded = withContext(Dispatchers.IO) {
            val file = File(filesDir, CATALOG_FILE)
            val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < CATALOG_MAX_AGE_MS
            if (!fresh) {
                val downloaded = try {
                    val bytes = Http.get(FeedCatalog.CATALOG_URL, readTimeoutMs = 60_000)
                    val parsed = FeedCatalog.parse(bytes.inputStream().reader().buffered())
                    if (parsed.realtimeFeeds.isNotEmpty()) {
                        file.writeBytes(bytes)
                        parsed
                    } else {
                        null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (downloaded != null) return@withContext downloaded
            }
            if (!file.exists()) return@withContext null
            try {
                file.bufferedReader().use { FeedCatalog.parse(it) }.takeIf { it.realtimeFeeds.isNotEmpty() }
            } catch (e: Exception) {
                null
            }
        }
        catalog = loaded
        loaded
    }

    private fun refreshNow() {
        val area = selectedArea
        when {
            area == null -> locateUser()
            feeds.isEmpty() -> discoverFeeds(area)
            else -> startRefreshLoop()
        }
    }

    private fun startRefreshLoop() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            while (isActive) {
                refreshVehicles()
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    private suspend fun refreshVehicles() {
        val current = feeds
        val area = selectedArea ?: return
        if (current.isEmpty()) return
        // Feeds already found to run somewhere else aren't polled again.
        val toFetch = current.filter { feedStates[it.id] !is FeedState.FarAway }
        if (toFetch.isEmpty()) {
            updateVehicles()
            updateStatusSummary()
            return
        }
        progress.visibility = View.VISIBLE
        val results = coroutineScope {
            toFetch.map { feed -> async(Dispatchers.IO) { fetchFeed(feed, area) } }.awaitAll()
        }
        if (current !== feeds) return
        val now = System.currentTimeMillis()
        toFetch.forEachIndexed { index, feed ->
            val result = results[index]
            feedStates[feed.id] = result.state
            val fetched = result.vehicles
            if (fetched != null) {
                vehiclesByFeed[feed.id] = fetched
                lastSuccess[feed.id] = now
            } else if (now - (lastSuccess[feed.id] ?: 0L) > KEEP_AFTER_FAILURE_MS) {
                vehiclesByFeed.remove(feed.id)
            }
        }
        lastUpdated = now
        updateVehicles()
        updateStatusSummary()
    }

    private class FetchResult(val state: FeedState, val vehicles: List<Vehicle>?)

    /** Runs on a background thread. */
    private fun fetchFeed(feed: RealtimeFeed, area: GeoPoint): FetchResult {
        if (feed.needsSpecialAccess) return FetchResult(FeedState.SpecialAccess, null)
        val key = apiKeyFor(feed)
        if (feed.needsApiKey && key == null) return FetchResult(FeedState.NeedsKey, null)
        return try {
            val request = feed.request(key)
            val snapshot = GtfsRealtime.parse(Http.get(request.url, request.headers))
            val nowSeconds = System.currentTimeMillis() / 1000
            val reference = if (snapshot.headerTimestamp > 0) snapshot.headerTimestamp else nowSeconds
            val records = snapshot.vehicles
                .filter { it.timestamp <= 0 || reference - it.timestamp < STALE_AFTER_SECONDS }
                .distinctBy { it.key }
            val nearestKm = Geo.nearestKm(area.latitude, area.longitude, records)
            if (nearestKm != null && nearestKm > NEARBY_KM) {
                return FetchResult(FeedState.FarAway(nearestKm.roundToInt()), emptyList())
            }
            val vehicles = records.map { toVehicle(feed, it) }
            FetchResult(FeedState.Live(vehicles.size), vehicles)
        } catch (e: HttpStatusException) {
            val denied = e.code == 401 || e.code == 403
            val reason = when {
                denied && feed.needsApiKey -> getString(R.string.feed_bad_key)
                denied -> getString(R.string.feed_denied, e.code)
                else -> "HTTP ${e.code}"
            }
            FetchResult(FeedState.Failed(reason), null)
        } catch (e: ProtoException) {
            FetchResult(FeedState.Failed(getString(R.string.feed_unreadable)), null)
        } catch (e: Exception) {
            FetchResult(FeedState.Failed(e.message ?: e.javaClass.simpleName), null)
        }
    }

    private fun toVehicle(feed: RealtimeFeed, record: VehicleRecord) = Vehicle(
        key = feed.id + "/" + record.key,
        feed = feed,
        record = record,
        point = GeoPoint(record.lat, record.lon),
        badge = Format.routeBadge(record.routeId),
        color = routeColor(feed.id + "|" + record.routeId),
    )

    /** A stable colour per route, skipping yellows that white text can't sit on. */
    private fun routeColor(seed: String): Int {
        var hue = (seed.hashCode() and 0x7fffffff) % 330
        if (hue >= 45) hue += 30
        return Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.75f, 0.78f))
    }

    private fun updateVehicles() {
        val all = ArrayList<Vehicle>()
        for (list in vehiclesByFeed.values) all.addAll(list)
        vehicleOverlay.vehicles = all
        val selectedKey = vehicleOverlay.selectedKey
        if (selectedKey != null) {
            val selected = all.firstOrNull { it.key == selectedKey }
            if (selected != null) bindVehicleInfo(selected) else hideVehicleInfo()
        }
        map.invalidate()
    }

    private fun updateStatusSummary() {
        val count = vehicleOverlay.vehicles.size
        val states = feeds.mapNotNull { feedStates[it.id] }
        val live = states.count { it is FeedState.Live }
        val needKey = states.count { it is FeedState.NeedsKey }
        val farAway = states.count { it is FeedState.FarAway }
        val text = when {
            count == 0 && live == 0 && needKey > 0 -> getString(R.string.status_all_need_key)
            count == 0 && live == 0 && farAway == states.size -> getString(R.string.status_none_nearby)
            count == 0 && live == 0 -> getString(R.string.status_feeds_down)
            else -> {
                val parts = mutableListOf(
                    resources.getQuantityString(R.plurals.vehicles_count, count, count),
                    resources.getQuantityString(R.plurals.live_feeds_count, live, live),
                )
                if (needKey > 0) parts.add(resources.getQuantityString(R.plurals.feeds_need_key, needKey, needKey))
                val time = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(lastUpdated))
                parts.add(getString(R.string.updated_at, time))
                parts.joinToString(" · ")
            }
        }
        setStatus(text, busy = false)
    }

    private fun setStatus(text: String, busy: Boolean) {
        statusText.text = text
        statusText.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        progress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    // endregion

    // region Vehicle details

    private fun showVehicleInfo(vehicle: Vehicle) {
        vehicleOverlay.selectedKey = vehicle.key
        bindVehicleInfo(vehicle)
        infoCard.visibility = View.VISIBLE
        backCallback.isEnabled = true
        map.invalidate()
    }

    private fun bindVehicleInfo(vehicle: Vehicle) {
        val record = vehicle.record
        infoTitle.text = if (record.routeId.isNotBlank()) {
            getString(R.string.info_route, record.routeId)
        } else {
            getString(R.string.info_vehicle_only)
        }
        infoSubtitle.text = vehicle.feed.displayName

        val first = mutableListOf<String>()
        val name = record.label.ifBlank { record.vehicleId }
        if (name.isNotBlank()) first.add(getString(R.string.info_vehicle, name))
        if (!record.bearing.isNaN()) first.add(getString(R.string.info_heading, Format.compass(record.bearing)))
        if (!record.speed.isNaN()) first.add(Format.speed(record.speed, miles))

        val lines = mutableListOf<String>()
        if (first.isNotEmpty()) lines.add(first.joinToString(" · "))
        if (record.timestamp > 0) {
            val age = System.currentTimeMillis() / 1000 - record.timestamp
            lines.add(getString(R.string.info_updated, formatAge(age)))
        }
        infoDetails.text = lines.joinToString("\n")
        infoDetails.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun hideVehicleInfo() {
        if (vehicleOverlay.selectedKey == null && infoCard.visibility != View.VISIBLE) return
        vehicleOverlay.selectedKey = null
        infoCard.visibility = View.GONE
        backCallback.isEnabled = false
        map.invalidate()
    }

    private fun formatAge(seconds: Long): String = when {
        seconds < 5 -> getString(R.string.age_now)
        seconds < 60 -> getString(R.string.age_seconds, seconds)
        seconds < 3600 -> getString(R.string.age_minutes, seconds / 60)
        else -> getString(R.string.age_hours, seconds / 3600)
    }

    // endregion

    // region Feed list and API keys

    private fun showFeedsDialog() {
        val current = feeds
        if (current.isEmpty()) {
            val message = when {
                selectedArea == null -> getString(R.string.feeds_pick_area)
                catalog == null -> getString(R.string.status_catalog_failed)
                else -> getString(R.string.feeds_none_here)
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.feeds_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val ordered = current.sortedBy { listOrder(feedStates[it.id]) }
        val items = ordered.map { describeFeed(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.feeds_title)
            .setItems(items) { _, which -> onFeedTapped(ordered[which]) }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun listOrder(state: FeedState?): Int = when (state) {
        is FeedState.Live -> 0
        FeedState.NeedsKey -> 1
        FeedState.Loading, null -> 2
        is FeedState.Failed -> 3
        FeedState.SpecialAccess -> 4
        is FeedState.FarAway -> 5
    }

    private fun describeFeed(feed: RealtimeFeed): String {
        val status = when (val state = feedStates[feed.id]) {
            is FeedState.Live -> resources.getQuantityString(R.plurals.feed_live, state.vehicles, state.vehicles)
            is FeedState.Failed -> getString(R.string.feed_failed, state.reason)
            is FeedState.FarAway -> getString(R.string.feed_far_away, Format.distance(state.km, miles))
            FeedState.NeedsKey -> getString(R.string.feed_needs_key)
            FeedState.SpecialAccess -> getString(R.string.feed_special_access)
            FeedState.Loading, null -> getString(R.string.feed_loading)
        }
        return feed.displayName + "\n" + status
    }

    private fun onFeedTapped(feed: RealtimeFeed) {
        when {
            feed.needsApiKey -> showApiKeyDialog(feed)
            feed.needsSpecialAccess -> showFeedInfo(feed, getString(R.string.feed_special_access_detail))
            else -> showFeedInfo(feed, null)
        }
    }

    private fun showFeedInfo(feed: RealtimeFeed, note: String?) {
        val parts = mutableListOf<String>()
        if (note != null) parts.add(note)
        val state = feedStates[feed.id]
        if (state is FeedState.Live) {
            parts.add(resources.getQuantityString(R.plurals.feed_live, state.vehicles, state.vehicles))
        } else if (state is FeedState.Failed) {
            parts.add(getString(R.string.feed_failed, state.reason))
        } else if (state is FeedState.FarAway) {
            parts.add(getString(R.string.feed_far_away, Format.distance(state.km, miles)))
        }
        parts.add(getString(R.string.feed_source, feed.url))
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(feed.displayName)
            .setMessage(parts.joinToString("\n\n"))
            .setPositiveButton(android.R.string.ok, null)
        val website = feed.authInfoUrl.ifBlank { feed.licenseUrl }
        if (website.isNotBlank()) {
            builder.setNeutralButton(R.string.open_website) { _, _ -> openUrl(website) }
        }
        builder.show()
    }

    private fun showApiKeyDialog(feed: RealtimeFeed) {
        val input = EditText(this)
        input.setSingleLine()
        input.hint = getString(R.string.api_key_hint)
        input.setText(apiKeyFor(feed).orEmpty())
        val container = FrameLayout(this)
        container.setPadding(dp(24), dp(8), dp(24), 0)
        container.addView(input)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(feed.displayName)
            .setMessage(R.string.api_key_message)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs.edit().putString(KEY_API_PREFIX + feed.id, input.text.toString().trim()).apply()
                feedStates[feed.id] = initialState(feed)
                startRefreshLoop()
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (feed.authInfoUrl.isNotBlank()) {
            builder.setNeutralButton(R.string.get_key) { _, _ -> openUrl(feed.authInfoUrl) }
        }
        builder.show()
    }

    private fun apiKeyFor(feed: RealtimeFeed): String? =
        prefs.getString(KEY_API_PREFIX + feed.id, null)?.trim()?.takeIf { it.isNotEmpty() }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    // endregion

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val PREFS = "bus_tracker"
        private const val KEY_LAT = "area_lat"
        private const val KEY_LON = "area_lon"
        private const val KEY_ZOOM = "zoom"
        private const val KEY_API_PREFIX = "api_key_"
        private const val CATALOG_FILE = "feeds_v2.csv"
        private const val CATALOG_MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000
        private const val REFRESH_INTERVAL_MS = 20_000L
        private const val KEEP_AFTER_FAILURE_MS = 2 * 60_000L
        private const val STALE_AFTER_SECONDS = 30L * 60
        private const val NEARBY_KM = 60.0
        private const val COUNTRY_LOOKUP_TIMEOUT_MS = 4_000L
        private const val LOCATE_TIMEOUT_MS = 20_000L
        private const val RECENT_FIX_MS = 15 * 60_000L
        private const val AREA_ZOOM = 13.5

        private val LOCATION_PERMISSIONS = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )

        /** CARTO's Voyager style on OpenStreetMap data: free, no key, and buses stand out on it. */
        private val TILE_SOURCE = XYTileSource(
            "CartoVoyager",
            0,
            20,
            256,
            ".png",
            arrayOf(
                "https://a.basemaps.cartocdn.com/rastertiles/voyager/",
                "https://b.basemaps.cartocdn.com/rastertiles/voyager/",
                "https://c.basemaps.cartocdn.com/rastertiles/voyager/",
                "https://d.basemaps.cartocdn.com/rastertiles/voyager/",
            ),
            "© OpenStreetMap contributors © CARTO",
        )
    }
}
