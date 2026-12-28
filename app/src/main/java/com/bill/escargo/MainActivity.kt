package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

class MainActivity : Activity(), SensorEventListener {

    private lateinit var mapView: MapView
    private lateinit var statusView: TextView
    private lateinit var diagView: TextView
    private var mapLibreMap: MapLibreMap? = null
    private var firstFix = true

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }

    private var headingDeg = 0.0
    private var speedMps = 0.0
    private var anchorLat = 42.86
    private var anchorLon = -71.49
    private var northMeters = 0.0
    private var eastMeters = 0.0
    private var lastSensorTimeNs = 0L
    private var gyroBiasZ = 0.0
    private var gyroCalibCount = 0
    private var gyroCalibSum = 0.0
    private var gyroCalibrated = false
    private var imuOnlyMode = false
    private var stableFixCount = 0

    private lateinit var locationCallback: LocationCallback
    private var serverSocket: ServerSocket? = null
    private var pmtiles: PMTilesReader? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                if (imuOnlyMode) return
                val loc = result.lastLocation ?: return
                val point = LatLng(loc.latitude, loc.longitude)
                val gpsSpeedKmh = loc.speed * 3.6f
                val gpsBearing = if (loc.hasBearing()) loc.bearing else headingDeg.toFloat()

                anchorLat = loc.latitude
                anchorLon = loc.longitude
                headingDeg = gpsBearing.toDouble()
                speedMps = loc.speed.toDouble()
                northMeters = 0.0
                eastMeters = 0.0

                val map = mapLibreMap
                if (map != null) {
                    val builder = CameraPosition.Builder().target(point)
                    if (firstFix) {
                        builder.zoom(14.0)
                        firstFix = false
                    }
                    map.cameraPosition = builder.build()
                }

                statusView.text = String.format(
                    Locale.US,
                    "GPS: %.6f, %.6f\nSPD: %.1f km/h HDG: %.1f° ACC: %.1f m",
                    loc.latitude, loc.longitude, gpsSpeedKmh, gpsBearing, loc.accuracy
                )

                if (loc.accuracy < 15f) stableFixCount++ else stableFixCount = 0
                if (stableFixCount >= 3 && !imuOnlyMode) {
                    imuOnlyMode = true
                    fusedClient.removeLocationUpdates(locationCallback)
                }
            }
        }

        val root = FrameLayout(this)
        mapView = MapView(this)
        root.addView(mapView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(190, 0, 0, 0))
        }
        statusView = TextView(this).apply {
            text = "Waiting for GPS..."
            textSize = 12f
            setTextColor(Color.YELLOW)
            setPadding(16, 12, 16, 4)
        }
        overlay.addView(statusView)

        diagView = TextView(this).apply {
            text = "PMTiles: starting..."
            textSize = 10f
            setTextColor(Color.CYAN)
            setPadding(16, 0, 16, 12)
        }
        overlay.addView(diagView)

        root.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))

        setContentView(root)

        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1001) else startAll()
    }

    private fun startAll() {
        startLocationUpdates()
        startImu()
        setupMap()
    }

    private fun setupMap() {
        val srcFile = File("/storage/emulated/0/osmdroid/new-hampshire-base.pmtiles")
        val destFile = File(filesDir, "new-hampshire-base.pmtiles")

        if (!destFile.exists() && srcFile.exists()) {
            try {
                srcFile.inputStream().use { input: java.io.InputStream ->
                    destFile.outputStream().use { output: java.io.OutputStream ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        try {
            pmtiles = PMTilesReader(destFile)
        } catch (e: Exception) {
            diagView.text = "PMTiles parse error: ${e.message}"
            return
        }

        val port = startTileServer()
        diagView.text = "PMTiles OK (z${pmtiles?.minZoom}..${pmtiles?.maxZoom}, ${pmtiles?.entries?.size} entries)\nHTTP: 127.0.0.1:$port"

        val styleJson = """
        {
          "version": 8,
          "sources": {
            "openmaptiles": {
              "type": "vector",
              "url": "http://127.0.0.1:$port/tilejson.json"
            }
          },
          "layers": [
            { "id": "background", "type": "background", "paint": { "background-color": "#f8f4f0" } },
            { "id": "water", "type": "fill", "source": "openmaptiles", "source-layer": "water", "paint": { "fill-color": "#a0c8f0" } },
            { "id": "building", "type": "fill", "source": "openmaptiles", "source-layer": "building", "paint": { "fill-color": "#e6e2dd" } },
            { "id": "transportation", "type": "line", "source": "openmaptiles", "source-layer": "transportation", "paint": { "line-color": "#ffffff", "line-width": 3 } }
          ]
        }
        """.trimIndent()

        mapView.getMapAsync { map: MapLibreMap ->
            mapLibreMap = map
            val styleBuilder: Style.Builder = Style.Builder().fromJson(styleJson)
            map.setStyle(styleBuilder, object : Style.OnStyleLoaded {
                override fun onStyleLoaded(style: Style) {
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(42.86, -71.49))
                        .zoom(14.0)
                        .build()
                }
            })
        }
    }

    private fun startTileServer(): Int {
        val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        val port = socket.localPort

        thread(start = true) {
            try {
                while (!socket.isClosed) {
                    val client = socket.accept()
                    thread(start = true) {
                        try {
                            client.use { sock ->
                                val reader = sock.getInputStream().bufferedReader()
                                val requestLine = reader.readLine() ?: return@use
                                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }

                                val out = sock.getOutputStream()
                                when {
                                    path.startsWith("/tilejson.json") -> {
                                        val minZ = pmtiles?.minZoom ?: 0
                                        val maxZ = pmtiles?.maxZoom ?: 14
                                        val body = """
                                        {
                                          "tilejson": "2.2.0",
                                          "tiles": ["http://127.0.0.1:$port/{z}/{x}/{y}.pbf"],
                                          "minzoom": $minZ,
                                          "maxzoom": $maxZ,
                                          "scheme": "xyz"
                                        }
                                        """.trimIndent().toByteArray()
                                        val header = "HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: application/json\r\n" +
                                            "Access-Control-Allow-Origin: *\r\n" +
                                            "Content-Length: ${body.size}\r\n" +
                                            "Connection: close\r\n\r\n"
                                        out.write(header.toByteArray())
                                        out.write(body)
                                    }
                                    path.endsWith(".pbf") -> {
                                        val parts = path.trim('/').split("/")
                                        val z = parts.getOrNull(parts.size - 3)?.toIntOrNull()
                                        val x = parts.getOrNull(parts.size - 2)?.toIntOrNull()
                                        val y = parts.getOrNull(parts.size - 1)?.removeSuffix(".pbf")?.toIntOrNull()
                                        if (z != null && x != null && y != null) {
                                            val tile = pmtiles?.getTile(z, x, y)
                                            if (tile != null) {
                                                val isGzip = tile.size >= 2 && (tile[0].toInt() and 0xFF) == 0x1F && (tile[1].toInt() and 0xFF) == 0x8B
                                                val header = "HTTP/1.1 200 OK\r\n" +
                                                    "Content-Type: application/x-protobuf\r\n" +
                                                    (if (isGzip) "Content-Encoding: gzip\r\n" else "") +
                                                    "Access-Control-Allow-Origin: *\r\n" +
                                                    "Content-Length: ${tile.size}\r\n" +
                                                    "Connection: close\r\n\r\n"
                                                out.write(header.toByteArray())
                                                out.write(tile)
                                            } else {
                                                val header = "HTTP/1.1 204 No Content\r\n" +
                                                    "Access-Control-Allow-Origin: *\r\n" +
                                                    "Connection: close\r\n\r\n"
                                                out.write(header.toByteArray())
                                            }
                                        }
                                    }
                                    else -> {
                                        val header = "HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n"
                                        out.write(header.toByteArray())
                                    }
                                }
                                out.flush()
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
        return port
    }

    class PMTilesReader(file: File) {
        val minZoom: Int
        val maxZoom: Int
        val entries: List<DirEntry>

        private val raf = RandomAccessFile(file, "r")
        private val tileDataOffset: Long
        private val internalCompression: Int

        data class DirEntry(val tileId: Long, val offset: Long, val length: Int)

        init {
            val header = ByteArray(127)
            raf.seek(0)
            raf.readFully(header)
            require(String(header, 0, 7) == "PMTiles") { "Invalid PMTiles magic" }
            require(header[7].toInt() == 3) { "Unsupported version ${header[7]}" }

            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(8)
            val rootDirOffset = bb.long
            val rootDirLength = bb.int
            bb.long   // metadata offset
            bb.int    // metadata length
            bb.long   // leaf dir offset
            bb.int    // leaf dir length
            tileDataOffset = bb.long
            bb.long   // tile data length
            bb.long   // addressed tiles
            bb.long   // tile entries
            bb.long   // tile contents
            bb.get()  // clustered
            internalCompression = bb.get().toInt() and 0xFF
            bb.get()  // tile compression
            bb.get()  // tile type
            minZoom = bb.get().toInt() and 0xFF
            maxZoom = bb.get().toInt() and 0xFF

            entries = readDirectory(rootDirOffset, rootDirLength.toLong())
        }

        private fun readDirectory(offset: Long, length: Long): List<DirEntry> {
            val raw = ByteArray(length.toInt())
            raf.seek(offset)
            raf.readFully(raw)
            val buf = if (internalCompression == 2 || (raw.size >= 2 && (raw[0].toInt() and 0xFF) == 0x1F && (raw[1].toInt() and 0xFF) == 0x8B)) {
                GZIPInputStream(raw.inputStream()).readBytes()
            } else raw

            var pos = 0
            val count = readVarint(buf, pos).also { pos = it.second }.first.toInt()
            val out = ArrayList<DirEntry>(count)
            var lastId = 0L
            for (i in 0 until count) {
                val (idDelta, p1) = readVarint(buf, pos); pos = p1
                val (runLen, p2) = readVarint(buf, pos); pos = p2
                val (len, p3) = readVarint(buf, pos); pos = p3
                val (off, p4) = readVarint(buf, pos); pos = p4
                val tileId = lastId + idDelta
                var curOff = off
                for (r in 0 until runLen.toInt()) {
                    out.add(DirEntry(tileId + r, curOff, len.toInt()))
                    curOff += len
                }
                lastId = tileId + runLen - 1
            }
            return out
        }

        private fun readVarint(buf: ByteArray, start: Int): Pair<Long, Int> {
            var result = 0L
            var shift = 0
            var pos = start
            while (true) {
                val b = buf[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return result to pos
        }

        fun getTile(z: Int, x: Int, y: Int): ByteArray? {
            val n = 1L shl z
            if (x < 0 || y < 0 || x >= n || y >= n) return null
            val tileId = zxyToTileId(z, x, y)
            val entry = entries.firstOrNull { it.tileId == tileId } ?: return null
            val buf = ByteArray(entry.length)
            raf.seek(tileDataOffset + entry.offset)
            raf.readFully(buf)
            return buf
        }

        private fun zxyToTileId(z: Int, x: Int, y: Int): Long {
            if (z == 0) return 0L
            val base = ((1L shl (2 * z)) - 1) / 3
            val n = 1 shl z
            var d = 0L
            var tx = x
            var ty = y
            var s = n shr 1
            while (s > 0) {
                val rx = if ((tx and s) != 0) 1 else 0
                val ry = if ((ty and s) != 0) 1 else 0
                d += s.toLong() * s.toLong() * ((3 * rx) xor ry)
                if (ry == 0) {
                    if (rx == 1) {
                        tx = n - 1 - tx
                        ty = n - 1 - ty
                    }
                    val tmp = tx
                    tx = ty
                    ty = tmp
                }
                s = s shr 1
            }
            return base + d
        }

        fun close() {
            raf.close()
        }
    }

    private fun startImu() {
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val gz = event.values[2].toDouble()
                if (!gyroCalibrated) {
                    gyroCalibSum += gz
                    gyroCalibCount++
                    if (gyroCalibCount > 100) {
                        gyroBiasZ = gyroCalibSum / gyroCalibCount
                        gyroCalibrated = true
                    }
                } else if (imuOnlyMode) {
                    val dt = if (lastSensorTimeNs == 0L) 0.02 else (event.timestamp - lastSensorTimeNs) / 1e9
                    lastSensorTimeNs = event.timestamp
                    headingDeg = (headingDeg + Math.toDegrees((gz - gyroBiasZ) * dt) + 360.0) % 360.0
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (imuOnlyMode) {
                    val dt = 0.02
                    val hRad = Math.toRadians(headingDeg)
                    val aFwd = event.values[0].toDouble()
                    speedMps += aFwd * dt
                    if (speedMps < 0) speedMps = 0.0
                    val ds = speedMps * dt
                    northMeters += ds * kotlin.math.cos(hRad)
                    eastMeters += ds * kotlin.math.sin(hRad)
                    val lat = anchorLat + northMeters / 111320.0
                    val lon = anchorLon + eastMeters / (111320.0 * kotlin.math.cos(Math.toRadians(anchorLat)))
                    val point = LatLng(lat, lon)
                    mapLibreMap?.cameraPosition = CameraPosition.Builder().target(point).build()
                    statusView.text = String.format(
                        Locale.US,
                        "IMU LAT: %.6f LON: %.6f\nSPD: %.1f km/h HDG: %.1f°",
                        lat, lon, speedMps * 3.6, headingDeg
                    )
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun startLocationUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            fusedClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) startAll()
    }

    override fun onStart() { super.onStart(); mapView.onStart() }
    override fun onResume() { super.onResume(); mapView.onResume() }
    override fun onPause() { super.onPause(); mapView.onPause() }
    override fun onStop() { super.onStop(); mapView.onStop() }
    override fun onLowMemory() { super.onLowMemory(); mapView.onLowMemory() }
    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
        sensorManager.unregisterListener(this)
        mapView.onDestroy()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { pmtiles?.close() } catch (_: Exception) {}
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}
