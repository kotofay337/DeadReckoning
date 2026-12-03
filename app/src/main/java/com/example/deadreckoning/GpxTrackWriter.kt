package com.example.deadreckoning

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Инкрементальная запись GPX-трека.
 * Файл не держится открытым: на каждое добавление точки открывается,
 * пишется фрагмент, закрывается. Старые файлы никогда не удаляются.
 *
 * Внутри файла держим "endOffset" — позицию, где начинаются закрывающие
 * теги </trkseg></trk></gpx>. При добавлении точки файл усекается до этой
 * позиции, дописывается <trkpt> и закрывающие теги заново.
 */
class GpxTrackWriter(private val context: Context) {

    companion object {
        private const val TAG = "GpxTrackWriter"
        private const val SUBDIR = "GpsTracks"
        private const val CLOSING = "    </trkseg>\n  </trk>\n</gpx>\n"
        const val DEFAULT_MIN_METERS = 5.0
    }

    private var mediaUri: Uri? = null
    private var legacyFile: File? = null
    private var endOffset: Long = 0L
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN
    private var sessionTimestamp: String = ""
    private var isInitialized = false

    var pointCount: Int = 0
        private set

    var fileName: String = ""
        private set

    var displayPath: String = ""
        private set

    /** Один раз при запуске Activity: фиксирует имя сессии (используется как имя файла). */
    fun initSession() {
        val sdf = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        sessionTimestamp = sdf.format(Date())
        mediaUri = null
        legacyFile = null
        endOffset = 0L
        lastLat = Double.NaN
        lastLon = Double.NaN
        isInitialized = false
        pointCount = 0
        fileName = "$sessionTimestamp.gpx"
        displayPath = ""
    }

    /** Обновляет опорную точку для проверки "сдвинулись ли на 5 м" — без записи в файл. */
    fun updateReference(lat: Double, lon: Double) {
        lastLat = lat
        lastLon = lon
    }

    /**
     * Добавляет точку, только если она удалена от последней записанной
     * на >= minMeters. При первом вызове создаёт файл с точкой.
     */
    fun appendIfMoved(lat: Double, lon: Double, minMeters: Double = DEFAULT_MIN_METERS) {
        if (isInitialized && !lastLat.isNaN() && !lastLon.isNaN()) {
            if (distanceMeters(lastLat, lastLon, lat, lon) < minMeters) return
        }
        try {
            if (!isInitialized) createWithFirstPoint(lat, lon) else appendPoint(lat, lon)
            lastLat = lat
            lastLon = lon
        } catch (e: Exception) {
            Log.e(TAG, "GPX write failed", e)
        }
    }

    private fun createWithFirstPoint(lat: Double, lon: Double) {
        val nowUtc = utcNow()
        val header = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<gpx version=\"1.1\" creator=\"DeadReckoning\"\n")
            append("     xmlns=\"http://www.topografix.com/GPX/1/1\"\n")
            append("     xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n")
            append("     xsi:schemaLocation=\"http://www.topografix.com/GPX/1/1 ")
            append("http://www.topografix.com/GPX/1/1/gpx.xsd\">\n")
            append("  <metadata>\n")
            append("    <name>DeadReckoning $sessionTimestamp</name>\n")
            append("    <time>$nowUtc</time>\n")
            append("  </metadata>\n")
            append("  <trk>\n")
            append("    <name>$sessionTimestamp</name>\n")
            append("    <trkseg>\n")
        }
        val firstPoint = pointXml(lat, lon)
        val headerPointBytes = (header + firstPoint).toByteArray(Charsets.UTF_8)
        val closingBytes = CLOSING.toByteArray(Charsets.UTF_8)
        val fullBytes = headerPointBytes + closingBytes

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+ — MediaStore, без разрешений
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "$sessionTimestamp.gpx")
                put(MediaStore.Downloads.MIME_TYPE, "application/gpx+xml")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(fullBytes)
                    out.flush()
                } ?: throw IllegalStateException("openOutputStream null")
            } finally {
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            mediaUri = uri
            displayPath = "Downloads/$SUBDIR/$sessionTimestamp.gpx"
        } else {
            // Android 8–9 — прямой путь + WRITE_EXTERNAL_STORAGE
            @Suppress("DEPRECATION")
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dir = File(pub, SUBDIR)
            if (!dir.exists() && !dir.mkdirs()) {
                throw IllegalStateException("mkdirs failed: $dir")
            }
            val file = File(dir, "$sessionTimestamp.gpx")
            file.writeBytes(fullBytes)
            legacyFile = file
            displayPath = file.absolutePath
        }
        endOffset = headerPointBytes.size.toLong()
        pointCount = 1
        isInitialized = true
    }

    private fun appendPoint(lat: Double, lon: Double) {
        val pt = pointXml(lat, lon).toByteArray(Charsets.UTF_8)
        val closing = CLOSING.toByteArray(Charsets.UTF_8)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaUri != null) {
            // MediaStore-путь: ParcelFileDescriptor + FileChannel
            // (RandomAccessFile не принимает FileDescriptor, только File или String)
            context.contentResolver.openFileDescriptor(mediaUri!!, "rw")?.use { pfd ->
                val channel = java.io.FileOutputStream(pfd.fileDescriptor).channel
                channel.truncate(endOffset)
                channel.position(endOffset)
                channel.write(java.nio.ByteBuffer.wrap(pt))
                channel.write(java.nio.ByteBuffer.wrap(closing))
                channel.force(true)
                // сам канал не закрываем — pfd.close() закроет FD
            } ?: throw IllegalStateException("openFileDescriptor null")
        } else if (legacyFile != null) {
            // Прямой File-путь (Android 8-9): RandomAccessFile работает
            RandomAccessFile(legacyFile!!, "rw").use { raf ->
                raf.setLength(endOffset)
                raf.seek(endOffset)
                raf.write(pt)
                raf.write(closing)
                raf.fd.sync()
            }
        } else {
            throw IllegalStateException("no file handle")
        }
        endOffset += pt.size.toLong()
        pointCount++
    }

    private fun pointXml(lat: Double, lon: Double): String {
        val time = utcNow()
        return String.format(
            Locale.US,
            "      <trkpt lat=\"%.7f\" lon=\"%.7f\">\n        <time>%s</time>\n      </trkpt>\n",
            lat, lon, time
        )
    }

    private fun utcNow(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLam = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dPhi / 2) * Math.sin(dPhi / 2) +
                Math.cos(phi1) * Math.cos(phi2) *
                Math.sin(dLam / 2) * Math.sin(dLam / 2)
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }
}
