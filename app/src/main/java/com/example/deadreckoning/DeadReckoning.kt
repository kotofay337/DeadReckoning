package com.example.deadreckoning

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.cos
import kotlin.math.hypot

class DeadReckoning(context: Context) : SensorEventListener {

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val rotationVec = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false
    private var lastTsNs = 0L
    private var isRunning = false

    @Volatile private var anchorLat = 0.0
    @Volatile private var anchorLon = 0.0
    @Volatile private var east = 0.0
    @Volatile private var north = 0.0
    @Volatile private var vEast = 0.0
    @Volatile private var vNorth = 0.0
    @Volatile private var lastAE = 0.0
    @Volatile private var lastAN = 0.0

    private var sampleCount = 0
    private var rateWindowStartNs = 0L
    @Volatile private var measuredRateHz = 0.0

    fun start() {
        if (isRunning) return
        isRunning = true
        linearAccel?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        rotationVec?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
    }

    fun setAnchor(lat: Double, lon: Double) {
        synchronized(this) {
            anchorLat = lat; anchorLon = lon
            east = 0.0; north = 0.0
            vEast = 0.0; vNorth = 0.0
            lastAE = 0.0; lastAN = 0.0
            lastTsNs = 0L
        }
    }

    fun correct(gpsLat: Double, gpsLon: Double, blend: Double = 0.7) {
        synchronized(this) {
            val curLat = anchorLat + north / M_PER_DEG_LAT
            val curLon = anchorLon + east / (M_PER_DEG_LAT * cos(Math.toRadians(anchorLat)))
            anchorLat += blend * (gpsLat - curLat)
            anchorLon += blend * (gpsLon - curLon)
            vEast *= 0.5; vNorth *= 0.5
        }
    }

    fun getPosition(): Pair<Double, Double> = synchronized(this) {
        val lat = anchorLat + north / M_PER_DEG_LAT
        val lon = anchorLon + east / (M_PER_DEG_LAT * cos(Math.toRadians(anchorLat)))
        lat to lon
    }

    fun getVelocity(): Pair<Double, Double> = synchronized(this) { vEast to vNorth }
    fun getAcceleration(): Pair<Double, Double> = synchronized(this) { lastAE to lastAN }
    fun getOffset(): Pair<Double, Double> = synchronized(this) { east to north }
    fun getSampleRateHz(): Double = measuredRateHz

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                hasRotation = true
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (!hasRotation) return

                // Детектор частоты (только для HUD, на логику не влияет)
                sampleCount++
                if (rateWindowStartNs == 0L) {
                    rateWindowStartNs = event.timestamp
                } else {
                    val elapsedSec = (event.timestamp - rateWindowStartNs) * 1e-9
                    if (elapsedSec >= 1.0) {
                        measuredRateHz = sampleCount / elapsedSec
                        sampleCount = 0
                        rateWindowStartNs = event.timestamp
                    }
                }

                synchronized(this) {
                    val ts = event.timestamp
                    if (lastTsNs == 0L) { lastTsNs = ts; return }
                    val dt = (ts - lastTsNs) * 1e-9
                    lastTsNs = ts
                    if (dt <= 0.0 || dt > 0.3) return

                    val a = event.values
                    val R = rotationMatrix
                    val aE = (R[0] * a[0] + R[1] * a[1] + R[2] * a[2]).toDouble()
                    val aN = (R[3] * a[0] + R[4] * a[1] + R[5] * a[2]).toDouble()
                    lastAE = aE; lastAN = aN

                    // Логика из первой версии — интегрируем СЫРОЕ ускорение
                    val mag = hypot(aE, aN)
                    val k = if (mag < 0.25) 0.0 else 1.0

                    vEast  += aE * k * dt
                    vNorth += aN * k * dt

                    vEast *= 0.98; vNorth *= 0.98

                    if (mag < 0.08) {
                        vEast *= 0.5; vNorth *= 0.5
                        if (Math.abs(vEast)  < 0.02) vEast  = 0.0
                        if (Math.abs(vNorth) < 0.02) vNorth = 0.0
                    }

                    east  += vEast  * dt
                    north += vNorth * dt
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    companion object {
        private const val M_PER_DEG_LAT = 111_320.0
    }
}
