package com.example.deadreckoning

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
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
    private lateinit var actionBtn: Button
    private lateinit var compassView: CompassView

    private var mapLibreMap: MapLibreMap? = null
    private var anchorSource: GeoJsonSource? = null
    private var currentSource: GeoJsonSource? = null
    private var trackSource: GeoJsonSource? = null
    private var velocitySource: GeoJsonSource? = null
    private var headingLayer: SymbolLayer? = null
    private var styleReady = false
    private var firstAnchorFit = true

    private var lastHeading = 0.0
    private var lastRenderedHistorySize = -1
    private var lastRenderedAnchor = false

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("deadreckoning", MODE_PRIVATE) }

    private val styleUrl: String
        get() = "https://api.maptiler.com/maps/streets-v2/style.json?key=${BuildConfig.MAPTILER_KEY}"

    private val updateRunnable = object : Runnable {
        override fun run() {
            val snap = TrackingState.snapshot()

            actionBtn.text = if (snap.isRunning) "Стоп" else "Старт"
            compassView.setHeading(snap.compassAzimuth.toFloat())

            if (!snap.isRunning) {
                hudView.text = "—"
                statusView.text = buildString {
                    append("Сервис остановлен.\n")
                    append("Нажмите «Старт», чтобы начать новую сессию.\n")
                    if (snap.gpxFileName.isNotEmpty())
                        append("Последний файл: ").append(snap.gpxDisplayPath)
                }
                clearMap()
                handler.postDelayed(this, 500)
                return
            }

            if (!snap.hasAnchor) {
                hudView.text = "—"
                statusView.text = "Сервис работает • ожидание GPS…\n" +
                        "Файл: ${snap.gpxFileName}"
                handler.postDelayed(this, 300)
                return
            }

            val speed  = hypot(snap.vEast, snap.vNorth)
            val accMag = hypot(snap.aEast, snap.aNorth)

            val heading = if (speed > 0.05)
                (Math.toDegrees(atan2(snap.vEast, snap.vNorth)) + 360.0) % 360.0
            else lastHeading
            if (speed > 0.05) lastHeading = heading

            if (!lastRenderedAnchor) {
                lastRenderedAnchor = true
                anchorSource?.setGeoJson(
                    Feature.fromGeometry(Point.fromLngLat(snap.lon, snap.lat))
                )
                if (firstAnchorFit) {
                    firstAnchorFit = false
                    mapLibreMap?.animateCamera(
                        CameraUpdateFactory.newLatLngZoom(LatLng(snap.lat, snap.lon), 18.0)
                    )
                }
            }

            currentSource?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(snap.lon, snap.lat)))
            headingLayer?.setProperties(
                PropertyFactory.iconRotate(heading.toFloat()),
                PropertyFactory.iconOpacity(if (speed > 0.15) 1.0f else 0.35f)
            )

            if (speed > 0.1) {
                val scale = 3.0
                val dLat = snap.vNorth * scale / 111_320.0
                val dLon = snap.vEast * scale / (111_320.0 * cos(Math.toRadians(snap.lat)))
                velocitySource?.setGeoJson(
                    LineString.fromLngLats(listOf(
                        Point.fromLngLat(snap.lon, snap.lat),
                        Point.fromLngLat(snap.lon + dLon, snap.lat + dLat)
                    ))
                )
            } else {
                velocitySource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
            }

            if (snap.trackSize != lastRenderedHistorySize) {
                lastRenderedHistorySize = snap.trackSize
                val pts = TrackingState.historySnapshot()
                if (pts.size >= 2) {
                    val coords = pts.map { (hLat, hLon) -> Point.fromLngLat(hLon, hLat) }
                    trackSource?.setGeoJson(LineString.fromLngLats(coords))
                }
            }

            hudView.text = buildString {
                append("v = %.2f м/с\n".format(speed))
                append("θ = %3.0f° %s\n".format(heading, cardinal(heading)))
                append("a = %.2f м/с²\n".format(accMag))
                append("f = %.0f Гц\n".format(snap.rateHz))
                append("ΔE = %+.1f м\n".format(snap.dEast))
                append("ΔN = %+.1f м".format(snap.dNorth))
            }

            val now = System.currentTimeMillis()
            val ageSec = if (snap.hasGpsFix) (now - snap.lastGpsFixMs) / 1000L else -1L
            val gpsText = when {
                !snap.hasGpsFix  -> "GPS: нет данных"
                ageSec <  5 -> "GPS: активен (${ageSec} с)"
                ageSec < 30 -> "GPS: устарел (${ageSec} с) → ИНЕРЦИАЛЬНО"
                else        -> "GPS: потерян → ИНЕРЦИАЛЬНО"
            }
            statusView.text = buildString {
                append(gpsText)
                append(" • GPX ").append(snap.gpxPointCount).append(" т.\n")
                append(String.format(Locale.US, "%.6f, %.6f", snap.lat, snap.lon)).append('\n')
                append(snap.gpxFileName)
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
        actionBtn = findViewById(R.id.actionBtn)
        compassView = findViewById(R.id.compass)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        mapView.onCreate(savedInstanceState)

        if (BuildConfig.MAPTILER_KEY.isBlank() ||
            BuildConfig.MAPTILER_KEY == "YOUR_MAPTILER_KEY_HERE") {
            statusView.text = "❌ Не задан MAPTILER_KEY.\n" +
                    "Откройте gradle.properties и подставьте ключ."
            return
        }

        actionBtn.setOnClickListener {
            if (TrackingState.isRunning) {
                userStop()
            } else {
                userStart()
            }
        }

        setupMap()
        ensurePermissionsThenAutostart()
    }

    private fun ensurePermissionsThenAutostart() {
        val perms = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), RC_LOC)
            return
        }
        requestNotificationPermissionIfNeeded()
        requestStoragePermissionIfNeeded()
        if (!TrackingState.isRunning && !prefs.getBoolean(KEY_USER_STOPPED, false)) {
            TrackingService.start(this)
        }
    }

    private fun userStart() {
        prefs.edit().putBoolean(KEY_USER_STOPPED, false).apply()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION), RC_LOC)
            return
        }
        requestNotificationPermissionIfNeeded()
        requestStoragePermissionIfNeeded()
        TrackingService.start(this)
    }

    private fun userStop() {
        prefs.edit().putBoolean(KEY_USER_STOPPED, true).apply()
        TrackingService.stop(this)
        Toast.makeText(this, "Трек остановлен, файл сохранён", Toast.LENGTH_SHORT).show()
    }

    private fun setupMap() {
        mapView.getMapAsync { map ->
            mapLibreMap = map

            map.addOnMapLongClickListener { latLng ->
                if (TrackingState.isRunning) {
                    val dr = TrackingState.deadReckoning
                    if (dr != null) {
                        dr.setAnchor(latLng.latitude, latLng.longitude)
                        TrackingState.onAnchor(latLng.latitude, latLng.longitude)
                        lastRenderedAnchor = false
                        lastRenderedHistorySize = -1
                        Toast.makeText(this@MainActivity,
                            "Якорь: " + String.format(Locale.US, "%.6f, %.6f",
                                latLng.latitude, latLng.longitude),
                            Toast.LENGTH_SHORT).show()
                    }
                }
                true
            }

            map.setStyle(Style.Builder().fromUri(styleUrl)) { style ->
                setupLayers(style)
                styleReady = true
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

    private fun clearMap() {
        anchorSource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        currentSource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        trackSource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        velocitySource?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        headingLayer?.setProperties(PropertyFactory.iconOpacity(0.0f))
        lastRenderedAnchor = false
        lastRenderedHistorySize = -1
        firstAnchorFit = true
    }

    private fun createArrowBitmap(): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF5722"); style = Paint.Style.FILL
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f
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

    private fun requestNotificationPermissionIfNeeded() {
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
        when (requestCode) {
            RC_LOC -> {
                val granted = permissions.indices.all {
                    grantResults[it] == PackageManager.PERMISSION_GRANTED
                }
                if (granted) {
                    requestNotificationPermissionIfNeeded()
                    requestStoragePermissionIfNeeded()
                    if (!TrackingState.isRunning && !prefs.getBoolean(KEY_USER_STOPPED, false)) {
                        TrackingService.start(this)
                    }
                } else {
                    Toast.makeText(this,
                        "Без GPS инерциальная навигация не сможет стартовать",
                        Toast.LENGTH_LONG).show()
                }
            }
            RC_STORAGE -> {
                if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this,
                        "Без разрешения на запись GPX не сохранится (API<29)",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun cardinal(deg: Double): String {
        val dirs = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
        return dirs[(((deg + 22.5) % 360.0) / 45.0).toInt()]
    }

    override fun onStart()   { super.onStart();   mapView.onStart() }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        handler.post(updateRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(updateRunnable)
        mapView.onPause()
        super.onPause()
    }

    override fun onStop()     { mapView.onStop(); super.onStop() }
    override fun onLowMemory(){ super.onLowMemory(); mapView.onLowMemory() }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        handler.removeCallbacks(updateRunnable)
        mapView.onDestroy()
        super.onDestroy()
    }

    companion object {
        private const val RC_LOC = 100
        private const val RC_NOTIF = 101
        private const val RC_STORAGE = 102
        private const val KEY_USER_STOPPED = "user_stopped"
    }
}
