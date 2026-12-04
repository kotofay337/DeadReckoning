package com.example.deadreckoning

object TrackingState {

    data class Snapshot(
        val isRunning: Boolean,
        val hasAnchor: Boolean,
        val hasGpsFix: Boolean,
        val lastGpsFixMs: Long,
        val lat: Double,
        val lon: Double,
        val vEast: Double,
        val vNorth: Double,
        val aEast: Double,
        val aNorth: Double,
        val dEast: Double,
        val dNorth: Double,
        val rateHz: Double,
        val trackSize: Int,
        val gpxPointCount: Int,
        val gpxFileName: String,
        val gpxDisplayPath: String,
        val compassAzimuth: Double
    )

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile var hasAnchor: Boolean = false
        private set
    @Volatile var hasGpsFix: Boolean = false
        private set
    @Volatile var lastGpsFixMs: Long = 0L
        private set

    var deadReckoning: DeadReckoning? = null
        private set
    var gpxWriter: GpxTrackWriter? = null
        private set

    private val history = ArrayDeque<Pair<Double, Double>>()
    private val historyLock = Any()

    fun onServiceStarted(dr: DeadReckoning, writer: GpxTrackWriter) {
        deadReckoning = dr
        gpxWriter = writer
        hasGpsFix = false
        lastGpsFixMs = 0L
        hasAnchor = false
        synchronized(historyLock) { history.clear() }
        isRunning = true
    }

    fun onServiceStopped() {
        isRunning = false
        deadReckoning = null
        gpxWriter = null
        hasAnchor = false
        hasGpsFix = false
        lastGpsFixMs = 0L
        synchronized(historyLock) { history.clear() }
    }

    fun onGpsFix() {
        hasGpsFix = true
        lastGpsFixMs = System.currentTimeMillis()
    }

    fun onAnchor(lat: Double, lon: Double) {
        hasAnchor = true
        synchronized(historyLock) {
            history.clear()
            history.add(lat to lon)
        }
    }

    fun addHistoryPoint(lat: Double, lon: Double) {
        synchronized(historyLock) {
            history.add(lat to lon)
            while (history.size > 2000) history.removeFirst()
        }
    }

    fun historySnapshot(): List<Pair<Double, Double>> =
        synchronized(historyLock) { history.toList() }

    fun snapshot(): Snapshot {
        val dr = deadReckoning
        val writer = gpxWriter
        val (lat, lon) = dr?.getPosition() ?: (0.0 to 0.0)
        val (vE, vN) = dr?.getVelocity() ?: (0.0 to 0.0)
        val (aE, aN) = dr?.getAcceleration() ?: (0.0 to 0.0)
        val (dE, dN) = dr?.getOffset() ?: (0.0 to 0.0)
        val rate = dr?.getSampleRateHz() ?: 0.0
        val az = dr?.getCompassAzimuth() ?: 0.0
        val trackSize = synchronized(historyLock) { history.size }
        return Snapshot(
            isRunning = isRunning,
            hasAnchor = hasAnchor,
            hasGpsFix = hasGpsFix,
            lastGpsFixMs = lastGpsFixMs,
            lat = lat, lon = lon,
            vEast = vE, vNorth = vN,
            aEast = aE, aNorth = aN,
            dEast = dE, dNorth = dN,
            rateHz = rate,
            trackSize = trackSize,
            gpxPointCount = writer?.pointCount ?: 0,
            gpxFileName = writer?.fileName ?: "",
            gpxDisplayPath = writer?.displayPath ?: "",
            compassAzimuth = az
        )
    }
}
