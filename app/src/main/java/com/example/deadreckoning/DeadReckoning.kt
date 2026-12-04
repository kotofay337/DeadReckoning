package com.example.deadreckoning

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

class DeadReckoning(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val rotationVec = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val kf = KalmanFilter2D()

    private val R = FloatArray(9)
    private var hasRotation = false
    private var lastTsNs = 0L
    private var isRunning = false

    private var declination = 0.0
    private var anchorLat = 0.0
    private var anchorLon = 0.0
    private var anchorAlt = 0.0

    private val accelHist = ArrayDeque<Double>()
    private val gyroHist = ArrayDeque<Double>()
    private var lastZuptMs = 0L

    @Volatile private var lastAE = 0.0
    @Volatile private var lastAN = 0.0
    @Volatile private var measuredRateHz = 0.0
    @Volatile private var compassAzimuth = 0.0
    private var sampleCount = 0
    private var rateWindowStartNs = 0L

    fun start() {
        if (isRunning) return
        isRunning = true
        registerSafe(linearAccel)
        registerSafe(rotationVec)
        registerSafe(gyro)
    }

    private fun registerSafe(sensor: Sensor?) {
        sensor ?: return
        try {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        } catch (_: SecurityException) {
            try {
                sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
            } catch (_: SecurityException) {
                // Совсем не дают — без датчика
            }
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
    }

    fun setAnchor(lat: Double, lon: Double, alt: Double = 0.0) {
        synchronized(this) {
            anchorLat = lat
            anchorLon = lon
            anchorAlt = alt
            updateDeclination(lat, lon, alt)
            kf.reset()
            lastTsNs = 0L
            lastAE = 0.0
            lastAN = 0.0
            compassAzimuth = 0.0
            accelHist.clear()
            gyroHist.clear()
        }
    }

    fun correct(gpsLat: Double, gpsLon: Double, gpsAcc: Float) {
        synchronized(this) {
            updateDeclination(gpsLat, gpsLon, anchorAlt)
            
            val dLat = gpsLat - anchorLat
            val dLon = gpsLon - anchorLon
            val gpsN = dLat * 111_320.0
            val gpsE = dLon * 111_320.0 * cos(Math.toRadians(anchorLat))
            
            // Дисперсия на основе точности GPS
            val varGps = Math.max(25.0, gpsAcc.toDouble() * gpsAcc.toDouble())
            kf.updateGps(gpsE, gpsN, varGps)
        }
    }

    fun getPosition(): Pair<Double, Double> = synchronized(this) {
        val lat = anchorLat + kf.x[1] / 111_320.0
        val lon = anchorLon + kf.x[0] / (111_320.0 * cos(Math.toRadians(anchorLat)))
        lat to lon
    }

    fun getVelocity(): Pair<Double, Double> = synchronized(this) { kf.x[2] to kf.x[3] }
    fun getAcceleration(): Pair<Double, Double> = synchronized(this) { lastAE to lastAN }
    fun getOffset(): Pair<Double, Double> = synchronized(this) { kf.x[0] to kf.x[1] }
    fun getSampleRateHz(): Double = measuredRateHz
    fun getCompassAzimuth(): Double = compassAzimuth

    private fun updateDeclination(lat: Double, lon: Double, alt: Double) {
        // Локальная упрощённая модель магнитного склонения (без Android SDK).
        // Погрешность ~3-5° в средних широтах.
        // Для пешеходной навигации приемлемо: основная ошибка курса всё равно
        // идёт от магнитных помех (метро, машина, ЛЭП), а не от склонения.
        //
        // Если понадобится точнее — сюда можно подставить полный WMM/IGRF
        // (коэффициенты .COF + сферические гармоники), но это ~200 строк.
        val latR = Math.toRadians(lat)
        val lonR = Math.toRadians(lon)
        val declDeg =
            -6.0 * Math.sin(lonR) * Math.cos(latR) +
                    4.0 * Math.cos(lonR) * Math.sin(latR) -
                    3.0 * Math.sin(latR)
        declination = Math.toRadians(declDeg)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(R, event.values)
                
                // Применяем магнитное склонение для перехода от магнитного к истинному северу
                val cosD = cos(declination).toFloat()
                val sinD = sin(declination).toFloat()
                val r0 = R[0]; val r1 = R[1]; val r2 = R[2]
                val r3 = R[3]; val r4 = R[4]; val r5 = R[5]
                R[0] = r0 * cosD - r3 * sinD
                R[1] = r1 * cosD - r4 * sinD
                R[2] = r2 * cosD - r5 * sinD
                R[3] = r0 * sinD + r3 * cosD
                R[4] = r1 * sinD + r4 * cosD
                R[5] = r2 * sinD + r5 * cosD
                
                hasRotation = true
                
                val orientation = FloatArray(3)
                SensorManager.getOrientation(R, orientation)
                var az = Math.toDegrees(orientation[0].toDouble())
                az = (az + 360.0) % 360.0
                compassAzimuth = az
            }
            Sensor.TYPE_GYROSCOPE -> {
                val mag = sqrt(
                    event.values[0].toDouble() * event.values[0] +
                    event.values[1].toDouble() * event.values[1] +
                    event.values[2].toDouble() * event.values[2]
                )
                gyroHist.addLast(mag)
                if (gyroHist.size > 50) gyroHist.removeFirst()
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (!hasRotation) return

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
                    if (dt <= 0.0 || dt > 0.5) return

                    val a = event.values
                    val aE = (R[0] * a[0] + R[1] * a[1] + R[2] * a[2]).toDouble()
                    val aN = (R[3] * a[0] + R[4] * a[1] + R[5] * a[2]).toDouble()
                    
                    lastAE = aE
                    lastAN = aN

                    val mag = hypot(aE, aN)
                    accelHist.addLast(mag)
                    if (accelHist.size > 50) accelHist.removeFirst()

                    kf.predict(aE, aN, dt)

                    // Детектор покоя (ZUPT)
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastZuptMs > 500) {
                        lastZuptMs = nowMs
                        if (accelHist.size >= 20 && gyroHist.size >= 20) {
                            val aMean = accelHist.average()
                            val aVar = accelHist.map { (it - aMean) * (it - aMean) }.average()
                            val gMean = gyroHist.average()
                            
                            if (aVar < 0.02 && gMean < 0.05) {
                                kf.updateZupt()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
