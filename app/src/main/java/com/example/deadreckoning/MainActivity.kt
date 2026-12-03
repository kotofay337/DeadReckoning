package com.example.deadreckoning

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var statusView: TextView
    private lateinit var hudView: TextView
    private lateinit var deadReckoning: DeadReckoning
    private lateinit var locationManager: LocationManager
    private lateinit var gpxWriter: GpxTrackWriter

    private var mapLibreMap: MapLibreMap? = null
    private var anchorSource: GeoJsonSource? = null
    private var currentSource: GeoJsonSource? = null
    private var trackSource: GeoJsonSource? = null
    private var velocitySource: GeoJsonSource? = null
    private var headingLayer: SymbolLayer? = null
    private var styleReady = false

    private var hasAnchor = false
    private var hasGpsFix = false
    private var lastGpsFixMs = 0L
    private var isUiVisible = false

    private val history = mutableListOf<Pair<Double, Double>>()
    private var lastTrackAddMs = 0L
    private var lastHeading = 0.0

    private val handler = Handler(Looper.getMainLooper())

    private val styleUrl: String
        get() = "https://api.maptiler.com/maps/streets-v2/style.json?key=${BuildConfig.MAPTILER_KEY}"

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = handleGps(location)
    }

    private val updateRunnable = object : Runnable {
        override fun run() {
            if (hasAnchor) {
                val (lat, lon) = deadReckoning.getPosition()
                val (vE, vN) = deadReckoning.getVelocity()
                val (aE, aN) = deadReckoning.getAcceleration()
                val (dE, dN) = deadReckoning.getOffset()

                // --- GPX-запись: всегда (в фоне тоже), только при сдвиге ≥5 м ---
                gpxWriter.appendIfMoved(lat, lon)

                val speed   = hypot(vE, vN)
                val accMag  = hypot(aE, aN)
                val rate    = deadReckoning.getSampleRateHz()

                val heading = if (speed > 0.05)
                    (Math.toDegrees(atan2(vE, vN)) + 360.0) % 360.0
                else lastHeading
                if (speed > 0.05) lastHeading = heading

                val now = System.currentTimeMillis()

                // --- Трек на карте (только для UI) ---
                if (now - lastTrackAddMs > 500) {
                    history.add(lat to lon)
                    if (history.size > 2000) history.removeAt(0)
                    lastTrackAddMs = now
                }

                if (isUiVisible) {
                    currentSource?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(lon, lat)))

                    headingLayer?.setProperties(
                        PropertyFactory.iconRotate(heading.toFloat()),
                        PropertyFactory.iconOpacity(if (speed > 0.15) 1.0f else 0.35f)
                    )

                    if (speed > 0.1) {
                        val scale = 3.0
                        val dLat = vN * scale / 111_320.0
                        val dLon = vE * scale / (111_320.0 * cos(Math.toRadians(lat)))
                        velocitySource?.setGeoJson(
                            LineString.fromLngLats(listOf(
                                Point.fromLngLat(lon, lat),
                                Point.fromLngLat(lon + dLon, lat + dLat)
                            ))
                        )
                    } else {
                        velocitySource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
                    }

                    if (history.size >= 2) {
                        val coords = history.map { (hLat, hLon) -> Point.fromLngLat(hLon, hLat) }
                        trackSource?.setGeoJson(LineString.fromLngLats(coords))
                    }

                    hudView.text = buildString {
                        append("v = %.2f м/с\n".format(speed))
                        append("θ = %3.0f° %s\n".format(heading, cardinal(heading)))
                        append("a = %.2f м/с²\n".format(accMag))
                        append("f = %.0f Гц\n".format(rate))
                        append("ΔE = %+.1f м\n".format(dE))
                        append("ΔN = %+.1f м".format(dN))
                    }

                    val ageSec = if (hasGpsFix) (now - lastGpsFixMs) / 1000L else -1L
                    val gpsText = when {
                        !hasGpsFix  -> "GPS: нет данных"
                        ageSec <  5 -> "GPS: активен (${ageSec} с)"
                        ageSec < 30 -> "GPS: устарел (${ageSec} с) → ИНЕРЦИАЛЬНО"
                        else        -> "GPS: потерян → ИНЕРЦИАЛЬНО"
                    }
                    statusView.text = buildString {
                        append(gpsText)
                        append(" • GPX ").append(gpxWriter.pointCount).append(" т.\n")
                        append(String.format(Locale.US, "%.6f, %.6f", lat, lon)).append('\n')
                        append(gpxWriter.fileName)
                    }
                }
            } else if (isUiVisible && styleReady) {
                statusView.text = "GPS: ожидание\nДолгое нажатие на карту — установить старт\n" +
                        "Файл: ${gpxWriter.fileName}"
                hudView.text = "—"
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        MapLibre.getInstance(this)

        setContentView(R.layout.activity_main)
        mapView = findViewById(R.id.map)
        statusView = findViewById(R.id.status)
        hudView = findViewById(R.id.hud)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        deadReckoning = DeadReckoning(this)
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager

        // Новый GPX-файл на каждый запуск
        gpxWriter = GpxTrackWriter(this).also { it.initSession() }

        mapView.onCreate(savedInstanceState)

        if (BuildConfig.MAPTILER_KEY.isBlank() ||
            BuildConfig.MAPTILER_KEY == "YOUR_MAPTILER_KEY_HERE") {
            statusView.text = "❌ Не задан MAPTILER_KEY.\n" +
                    "Откройте gradle.properties и подставьте ключ."
            return
        }

        setupMap()
        requestLocationPermissions()
        requestNotificationPermission()
        requestStoragePermissionIfNeeded()
        handler.post(updateRunnable)
    }

    private fun setupMap() {
        mapView.getMapAsync { map ->
            mapLibreMap = map

            map.addOnMapLongClickListener { latLng ->
                setAnchorManually(latLng.latitude, latLng.longitude)
                Toast.makeText(
                    this@MainActivity,
                    "Старт: " + String.format(Locale.US, "%.6f, %.6f",
                        latLng.latitude, latLng.longitude),
                    Toast.LENGTH_SHORT
                ).show()
                true
            }

            map.setStyle(Style.Builder().fromUri(styleUrl)) { style ->
                setupLayers(style)
                styleReady = true
                map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(0.0, 0.0), 2.0))
            }
        }
    }

    private fun setupLayers(style: Style) {
        trackSource = GeoJsonSource("track-source").also { style.addSource(it) }
        style.addLayer(
            LineLayer("track-layer", "track-source").withProperties(
                PropertyFactory.lineColor("#F44336"),
                PropertyFactory.lineWidth(3f),
                PropertyFactory.lineOpacity(0.65f)
            )
        )

        velocitySource = GeoJsonSource("velocity-source").also { style.addSource(it) }
        style.addLayer(
            LineLayer("velocity-layer", "velocity-source").withProperties(
                PropertyFactory.lineColor("#00BCD4"),
                PropertyFactory.lineWidth(2.5f),
                PropertyFactory.lineOpacity(0.85f)
            )
        )

        currentSource = GeoJsonSource("current-source").also { style.addSource(it) }
        style.addImage("arrow-heading", createArrowBitmap(), false)
        headingLayer = SymbolLayer("heading-arrow-layer", "current-source").withProperties(
            PropertyFactory.iconImage("arrow-heading"),
            PropertyFactory.iconSize(0.55f),
            PropertyFactory.iconRotate(0f),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
            PropertyFactory.iconOpacity(0.0f)
        ).also { style.addLayer(it) }

        anchorSource = GeoJsonSource("anchor-source").also { style.addSource(it) }
        style.addLayer(
            CircleLayer("anchor-layer", "anchor-source").withProperties(
                PropertyFactory.circleRadius(8f),
                PropertyFactory.circleColor("#2196F3"),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circleStrokeColor("#FFFFFF")
            )
        )

        style.addLayer(
            CircleLayer("current-layer", "current-source").withProperties(
                PropertyFactory.circleRadius(6f),
                PropertyFactory.circleColor("#F44336"),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circleStrokeColor("#FFFFFF")
            )
        )
    }

    private fun createArrowBitmap(): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF5722")
            style = Paint.Style.FILL
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        val path = Path().apply {
            moveTo(size / 2f, 6f)
            lineTo(size - 10f, size - 10f)
            lineTo(size / 2f, size - 24f)
            lineTo(10f, size - 10f)
            close()
        }
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
        return bmp
    }

    private fun setAnchorManually(lat: Double, lon: Double) {
        deadReckoning.setAnchor(lat, lon)
        hasAnchor = true
        lastHeading = 0.0
        history.clear()
        history.add(lat to lon)
        lastTrackAddMs = System.currentTimeMillis()

        // Force-append: якорь пишем всегда (как «известную реальную точку»)
        gpxWriter.appendIfMoved(lat, lon, minMeters = 0.0)

        val point = Feature.fromGeometry(Point.fromLngLat(lon, lat))
        anchorSource?.setGeoJson(point)
        currentSource?.setGeoJson(point)
        trackSource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        velocitySource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        headingLayer?.setProperties(PropertyFactory.iconOpacity(0.0f))
    }

    private fun handleGps(loc: Location) {
        hasGpsFix = true
        lastGpsFixMs = System.currentTimeMillis()

        if (!hasAnchor) {
            setAnchorManually(loc.latitude, loc.longitude)
            mapLibreMap?.animateCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(loc.latitude, loc.longitude), 18.0)
            )
        } else {
            deadReckoning.correct(loc.latitude, loc.longitude, 0.7)
        }
    }

    private fun requestLocationPermissions() {
        val perms = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startLocationTracking()
            TrackingService.start(this)
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), RC_LOC)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), RC_NOTIF
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), RC_STORAGE
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_LOC) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                startLocationTracking()
                TrackingService.start(this)
            } else {
                Toast.makeText(this,
                    "GPS недоступен — работает только инерциальная навигация",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startLocationTracking() {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) return

        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 2000L, 1f,
                locationListener, Looper.getMainLooper())
        } catch (_: SecurityException) {}
        try {
            locationManager.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER, 5000L, 5f,
                locationListener, Looper.getMainLooper())
        } catch (_: SecurityException) {}

        val last = try {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (_: SecurityException) { null }
        last?.let { handleGps(it) }
    }

    private fun cardinal(deg: Double): String {
        val dirs = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
        return dirs[(((deg + 22.5) % 360.0) / 45.0).toInt()]
    }

    override fun onStart()    { super.onStart();    mapView.onStart() }

    override fun onResume() {
        super.onResume()
        isUiVisible = true
        mapView.onResume()
        deadReckoning.start()
    }

    override fun onPause() {
        isUiVisible = false
        mapView.onPause()
        // deadReckoning.stop() не вызываем — датчики работают в фоне
        super.onPause()
    }

    override fun onStop()     { mapView.onStop(); super.onStop() }
    override fun onLowMemory(){ super.onLowMemory(); mapView.onLowMemory() }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        mapView.onDestroy()
        handler.removeCallbacks(updateRunnable)
        deadReckoning.stop()
        try { locationManager.removeUpdates(locationListener) } catch (_: Exception) {}
        TrackingService.stop(this)
        super.onDestroy()
    }

    companion object {
        private const val RC_LOC = 100
        private const val RC_NOTIF = 101
        private const val RC_STORAGE = 102
    }
}
