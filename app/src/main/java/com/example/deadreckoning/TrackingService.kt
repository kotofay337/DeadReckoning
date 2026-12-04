package com.example.deadreckoning

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class TrackingService : Service() {

    companion object {
        private const val TAG = "TrackingService"
        private const val CHANNEL_ID = "dead_reckoning_tracking"
        private const val NOTIF_ID = 1001
        const val ACTION_START = "com.example.deadreckoning.START"
        const val ACTION_STOP  = "com.example.deadreckoning.STOP"

        fun start(context: Context) {
            val i = Intent(context, TrackingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            val i = Intent(context, TrackingService::class.java).setAction(ACTION_STOP)
            context.startService(i)
        }
    }

    private lateinit var deadReckoning: DeadReckoning
    private lateinit var gpxWriter: GpxTrackWriter
    private lateinit var locationManager: LocationManager
    private val handler = Handler(Looper.getMainLooper())

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastHistoryMs = 0L

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = handleGps(location)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (TrackingState.isRunning && TrackingState.hasAnchor) {
                val (lat, lon) = deadReckoning.getPosition()
                gpxWriter.appendIfMoved(lat, lon)

                val now = System.currentTimeMillis()
                if (now - lastHistoryMs >= 500) {
                    TrackingState.addHistoryPoint(lat, lon)
                    lastHistoryMs = now
                }
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DeadReckoning::Tracking")
            .apply {
                setReferenceCounted(false)
                acquire(10 * 60 * 60 * 1000L)
            }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            try { startForeground(NOTIF_ID, notif) } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        }

        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!TrackingState.isRunning) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "No location permission — stop")
                stopSelf()
                return START_NOT_STICKY
            }
            startSession()
        }

        return START_STICKY
    }

    private fun startSession() {
        deadReckoning = DeadReckoning(this).also { it.start() }
        gpxWriter = GpxTrackWriter(this).also { it.initSession() }
        TrackingState.onServiceStarted(deadReckoning, gpxWriter)

        startLocationTracking()
        lastHistoryMs = 0L
        handler.post(tickRunnable)
        Log.i(TAG, "Session started, file=${gpxWriter.fileName}")
    }

    private fun startLocationTracking() {
        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 2000L, 1f,
                locationListener, Looper.getMainLooper()
            )
        } catch (_: SecurityException) {}
        try {
            locationManager.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER, 5000L, 5f,
                locationListener, Looper.getMainLooper()
            )
        } catch (_: SecurityException) {}

        try {
            val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            last?.let { handleGps(it) }
        } catch (_: SecurityException) {}
    }

    private fun handleGps(loc: Location) {
        TrackingState.onGpsFix()
        if (!TrackingState.hasAnchor) {
            deadReckoning.setAnchor(loc.latitude, loc.longitude, loc.altitude.toDouble())
            TrackingState.onAnchor(loc.latitude, loc.longitude)
            gpxWriter.appendIfMoved(loc.latitude, loc.longitude, minMeters = 0.0)
        } else {
            // Передаем точность GPS в фильтр Калмана для правильного взвешивания
            deadReckoning.correct(loc.latitude, loc.longitude, loc.accuracy)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved — keep running")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        try { locationManager.removeUpdates(locationListener) } catch (_: Exception) {}
        if (TrackingState.isRunning) {
            try { deadReckoning.stop() } catch (_: Exception) {}
        }
        TrackingState.onServiceStopped()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        Log.i(TAG, "Service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "Отслеживание",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Инерциальное отслеживание позиции" }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Dead Reckoning")
            .setContentText("Инерциальное отслеживание активно")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
