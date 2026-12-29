package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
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
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.*

class MainActivity : Activity(), SensorEventListener {

    private lateinit var mapView: MapView
    private lateinit var statusView: TextView
    private lateinit var diagView: TextView
    private lateinit var crossStreetView: TextView
    private var mapLibreMap: MapLibreMap? = null
    private var locationSource: GeoJsonSource? = null
    private var firstFix = true
    private var headingUpMode = true
    private var glyphServer: ServerSocket? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dbExecutor = Executors.newSingleThreadExecutor()

    private var anchorLat = 42.86
    private var anchorLon = -71.49
    private var distanceMeters = 0.0

    // EKF state: [north_m, east_m, v_fwd, heading_rad, gyro_bias]
    private val x = DoubleArray(5)
    private val P = Array(5) { DoubleArray(5) }
    private var lastImuTimeNs = 0L
    private var lastGpsTimeMs = 0L
    private var stableFixCount = 0
    private var imuOnlyMode = false
    private var stillFrames = 0

    // Rotation matrix from rotation vector
    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false
    private var lastGyroZ = 0.0

    // Camera flow hooks (populated later when camera is re-added)
    private var visualSpeedMps = 0.0
    private var visualYawRate = 0.0
    private var visualValidFrames = 0

    private var roadsDb: SQLiteDatabase? = null
    private var tts: TextToSpeech? = null
    private var lastSpokenCross: String? = null
    private var lastSpokenTimeMs = 0L
    private var lastQueryTimeMs = 0L

    private lateinit var locationCallback: LocationCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)

        // Initialize EKF covariance
        for (i in 0 until 5) P[i][i] = 1.0
        P[2][2] = 1.0     // speed uncertainty
        P[3][3] = 0.05    // heading uncertainty
        P[4][4] = 0.001   // gyro bias uncertainty

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.language = Locale.US
        }

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                if (imuOnlyMode) return
                val loc = result.lastLocation ?: return
                val point = LatLng(loc.latitude, loc.longitude)
                val gpsSpeed = loc.speed.toDouble()
                val gpsBearingRad = if (loc.hasBearing()) Math.toRadians(loc.bearing.toDouble()) else x[3]

                if (firstFix) {
                    anchorLat = loc.latitude
                    anchorLon = loc.longitude
                    x[0] = 0.0; x[1] = 0.0
                    x[2] = gpsSpeed
                    x[3] = gpsBearingRad
                    firstFix = false
                }

                val cosAnchorLat = cos(Math.toRadians(anchorLat))
                val measNorth = (loc.latitude - anchorLat) * 111320.0
                val measEast = (loc.longitude - anchorLon) * 111320.0 * cosAnchorLat

                val posVar = max(loc.accuracy * loc.accuracy, 25.0)
                gpsUpdate(measNorth, measEast, posVar)
                if (loc.hasSpeed()) gpsSpeedUpdate(gpsSpeed, 0.5 * 0.5)
                if (loc.hasBearing() && gpsSpeed * 3.6 > 5.0) gpsHeadingUpdate(gpsBearingRad, Math.toRadians(8.0).pow(2))

                lastGpsTimeMs = System.currentTimeMillis()

                // Render from filter state
                val lat = anchorLat + x[0] / 111320.0
                val lon = anchorLon + x[1] / (111320.0 * max(cosAnchorLat, 0.2))
                updateUserArrow(lat, lon, Math.toDegrees(x[3]))
                scheduleCrossStreetCheck(lat, lon, Math.toDegrees(x[3]))

                val map = mapLibreMap
                if (map != null) {
                    val builder = CameraPosition.Builder().target(LatLng(lat, lon))
                    if (headingUpMode && x[2] * 3.6 > 5.0) {
                        builder.bearing(Math.toDegrees(x[3]))
                    }
                    map.cameraPosition = builder.build()
                }

                statusView.text = String.format(
                    Locale.US,
                    "GPS: %.6f, %.6f\nEKF LAT: %.6f LON: %.6f\nSPD: %.1f km/h HDG: %.1f°\nDIST: %.0f m",
                    loc.latitude, loc.longitude,
                    lat, lon, x[2] * 3.6, (Math.toDegrees(x[3]) + 360.0) % 360.0, distanceMeters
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

        crossStreetView = TextView(this).apply {
            text = "CROSS STREET: --"
            textSize = 13f
            setTextColor(Color.GREEN)
            setPadding(16, 4, 16, 4)
        }
        overlay.addView(crossStreetView)

        diagView = TextView(this).apply {
            text = "EKF ready"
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

    // ---------------- EKF Core ----------------
    private fun predict(dt: Double, aFwd: Double, gyroZ: Double) {
        val v = x[2]
        val h = x[3]
        val bias = x[4]

        // State transition
        x[0] += v * cos(h) * dt
        x[1] += v * sin(h) * dt
        x[2] = max(0.0, v + aFwd * dt)
        x[3] = (h + (gyroZ - bias) * dt + 2 * PI) % (2 * PI)
        // x[4] unchanged

        // Linearize F
        val F = Array(5) { DoubleArray(5) }
        for (i in 0 until 5) F[i][i] = 1.0
        F[0][2] = cos(h) * dt
        F[0][3] = -v * sin(h) * dt
        F[1][2] = sin(h) * dt
        F[1][3] = v * cos(h) * dt
        F[3][4] = -dt

        // Process noise Q
        val Q = Array(5) { DoubleArray(5) }
        Q[0][0] = 0.05 * dt
        Q[1][1] = 0.05 * dt
        Q[2][2] = 0.5 * dt
        Q[3][3] = 0.01 * dt
        Q[4][4] = 0.0001 * dt

        // P = F P F^T + Q
        val FP = Array(5) { DoubleArray(5) }
        for (i in 0 until 5) for (j in 0 until 5) {
            var s = 0.0
            for (k in 0 until 5) s += F[i][k] * P[k][j]
            FP[i][j] = s
        }
        val FPFt = Array(5) { DoubleArray(5) }
        for (i in 0 until 5) for (j in 0 until 5) {
            var s = 0.0
            for (k in 0 until 5) s += FP[i][k] * F[j][k]
            FPFt[i][j] = s
        }
        for (i in 0 until 5) for (j in 0 until 5) P[i][j] = FPFt[i][j] + Q[i][j]
    }

    private fun gpsUpdate(measN: Double, measE: Double, posVar: Double) {
        updateScalar(0, measN, posVar)
        updateScalar(1, measE, posVar)
    }

    private fun gpsSpeedUpdate(v: Double, r: Double) {
        updateScalar(2, v, r)
    }

    private fun gpsHeadingUpdate(h: Double, r: Double) {
        // Angle wrap around measurement
        var diff = h - x[3]
        while (diff > PI) diff -= 2 * PI
        while (diff < -PI) diff += 2 * PI
        updateScalar(3, x[3] + diff, r)
    }

    private fun zuptUpdate() {
        updateScalar(2, 0.0, 0.05 * 0.05)
    }

    private fun visualUpdate() {
        if (visualValidFrames > 3) {
            updateScalar(2, visualSpeedMps, 1.5 * 1.5)
        }
    }

    private fun updateScalar(idx: Int, z: Double, r: Double) {
        val y = z - x[idx]
        val s = P[idx][idx] + r
        if (s <= 1e-9) return
        val K = DoubleArray(5) { P[it][idx] / s }
        for (i in 0 until 5) x[i] += K[i] * y
        // Joseph-form-ish covariance update for stability
        val IminusKH = Array(5) { DoubleArray(5) }
        for (i in 0 until 5) for (j in 0 until 5) IminusKH[i][j] = (if (i == j) 1.0 else 0.0) - K[i] * (if (j == idx) 1.0 else 0.0)
        val newP = Array(5) { DoubleArray(5) }
        for (i in 0 until 5) for (j in 0 until 5) {
            var s2 = 0.0
            for (k in 0 until 5) s2 += IminusKH[i][k] * P[k][j]
            newP[i][j] = s2
        }
        for (i in 0 until 5) for (j in 0 until 5) P[i][j] = newP[i][j]
    }

    // ---------------- Sensors ----------------
    private fun startAll() {
        startLocationUpdates()
        startImu()
        openRoadsDb()
        setupMap()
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
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                hasRotation = true
            }
            Sensor.TYPE_GYROSCOPE -> {
                lastGyroZ = event.values[2].toDouble()
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val nowNs = event.timestamp
                val dt = if (lastImuTimeNs == 0L) 0.02 else (nowNs - lastImuTimeNs) / 1e9
                lastImuTimeNs = nowNs
                if (dt <= 0.0 || dt > 0.2) return

                val ax = event.values[0].toDouble()
                val ay = event.values[1].toDouble()
                val az = event.values[2].toDouble()

                // Project phone accel onto forward axis
                val hRad = x[3]
                val wx = rotationMatrix[0] * ax + rotationMatrix[1] * ay + rotationMatrix[2] * az
                val wy = rotationMatrix[3] * ax + rotationMatrix[4] * ay + rotationMatrix[5] * az
                val aFwd = wx * sin(hRad) + wy * cos(hRad)

                predict(dt, aFwd, lastGyroZ)

                // ZUPT detection
                if (abs(aFwd) < 0.15 && abs(x[2]) < 0.3) {
                    stillFrames++
                    if (stillFrames > 25) zuptUpdate()
                } else {
                    stillFrames = 0
                }

                if (imuOnlyMode) {
                    visualUpdate() // no-op until camera hooked

                    val cosAnchor = cos(Math.toRadians(anchorLat))
                    val lat = anchorLat + x[0] / 111320.0
                    val lon = anchorLon + x[1] / (111320.0 * max(cosAnchor, 0.2))
                    distanceMeters += x[2] * dt

                    updateUserArrow(lat, lon, Math.toDegrees(x[3]))
                    scheduleCrossStreetCheck(lat, lon, Math.toDegrees(x[3]))

                    val map = mapLibreMap
                    if (map != null) {
                        val builder = CameraPosition.Builder().target(LatLng(lat, lon))
                        if (headingUpMode && x[2] * 3.6 > 5.0) {
                            builder.bearing((Math.toDegrees(x[3]) + 360.0) % 360.0)
                        }
                        map.cameraPosition = builder.build()
                    }

                    statusView.text = String.format(
                        Locale.US,
                        "EKF LAT: %.6f LON: %.6f\nSPD: %.1f km/h HDG: %.1f°\nBIAS: %.3f  DIST: %.0f m",
                        lat, lon, x[2] * 3.6, (Math.toDegrees(x[3]) + 360.0) % 360.0,
                        x[4], distanceMeters
                    )
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------------- Map / overlays ----------------
    private fun setupMap() {
        val mbtilesFile = File("/storage/emulated/0/osmdroid/new-hampshire.mbtiles")
        if (!mbtilesFile.exists()) return

        val port = startGlyphServer()
        val styleJson = """
        {
          "version": 8,
          "glyphs": "http://127.0.0.1:$port/fonts/{fontstack}/{range}.pbf",
          "sources": {
            "openmaptiles": {
              "type": "vector",
              "url": "mbtiles://${mbtilesFile.absolutePath}"
            }
          },
          "layers": [
            { "id": "background", "type": "background", "paint": { "background-color": "#f8f4f0" } },
            { "id": "water", "type": "fill", "source": "openmaptiles", "source-layer": "water", "paint": { "fill-color": "#a0c8f0" } },
            { "id": "building", "type": "fill", "source": "openmaptiles", "source-layer": "building", "paint": { "fill-color": "#e6e2dd" } },
            { "id": "transportation", "type": "line", "source": "openmaptiles", "source-layer": "transportation", "paint": { "line-color": "#ffffff", "line-width": 3 } },
            {
              "id": "transportation_name",
              "type": "symbol",
              "source": "openmaptiles",
              "source-layer": "transportation_name",
              "layout": {
                "text-field": "{name}",
                "text-font": ["NotoSansRegular"],
                "text-size": 12,
                "symbol-placement": "line"
              },
              "paint": { "text-color": "#333333", "text-halo-color": "#ffffff", "text-halo-width": 1 }
            },
            {
              "id": "place",
              "type": "symbol",
              "source": "openmaptiles",
              "source-layer": "place",
              "layout": {
                "text-field": "{name}",
                "text-font": ["NotoSansRegular"],
                "text-size": 14
              },
              "paint": { "text-color": "#222222", "text-halo-color": "#ffffff", "text-halo-width": 1 }
            },
            {
              "id": "poi",
              "type": "symbol",
              "source": "openmaptiles",
              "source-layer": "poi",
              "layout": {
                "text-field": "{name}",
                "text-font": ["NotoSansRegular"],
                "text-size": 11
              },
              "paint": { "text-color": "#666666" }
            }
          ]
        }
        """.trimIndent()

        mapView.getMapAsync { map: MapLibreMap ->
            mapLibreMap = map
            val styleBuilder: Style.Builder = Style.Builder().fromJson(styleJson)
            map.setStyle(styleBuilder, object : Style.OnStyleLoaded {
                override fun onStyleLoaded(style: Style) {
                    addUserArrow(style)
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(42.86, -71.49))
                        .zoom(14.0)
                        .build()
                }
            })
        }
    }

    private fun startGlyphServer(): Int {
        val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        glyphServer = socket
        val port = socket.localPort
        thread(start = true) {
            try {
                while (!socket.isClosed) {
                    val client = socket.accept()
                    thread(start = true) {
                        try {
                            client.use { sock ->
                                val reader = sock.getInputStream().bufferedReader()
                                val reqLine = reader.readLine() ?: return@use
                                val path = reqLine.split(" ").getOrNull(1) ?: "/"
                                while (true) {
                                    val l = reader.readLine() ?: break
                                    if (l.isEmpty()) break
                                }
                                val out = sock.getOutputStream()
                                if (path.startsWith("/fonts/")) {
                                    val rel = path.removePrefix("/fonts/")
                                    val bytes = try {
                                        assets.open("fonts/$rel").use { it.readBytes() }
                                    } catch (e: Exception) { null }
                                    if (bytes != null) {
                                        val header = "HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: application/x-protobuf\r\n" +
                                            "Access-Control-Allow-Origin: *\r\n" +
                                            "Content-Length: ${bytes.size}\r\n" +
                                            "Connection: close\r\n\r\n"
                                        out.write(header.toByteArray())
                                        out.write(bytes)
                                    } else {
                                        out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                                    }
                                } else {
                                    out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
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

    private fun addUserArrow(style: Style) {
        try {
            val source = GeoJsonSource("user-location", FeatureCollection.fromFeatures(emptyArray()))
            style.addSource(source)
            locationSource = source
            style.addLayer(
                CircleLayer("user-dot-halo", "user-location").withProperties(
                    PropertyFactory.circleRadius(11f),
                    PropertyFactory.circleColor(Color.argb(90, 30, 120, 255))
                )
            )
            style.addLayer(
                CircleLayer("user-dot", "user-location").withProperties(
                    PropertyFactory.circleRadius(7f),
                    PropertyFactory.circleColor(Color.parseColor("#1E78FF")),
                    PropertyFactory.circleStrokeWidth(2f),
                    PropertyFactory.circleStrokeColor(Color.WHITE)
                )
            )
        } catch (_: Exception) {}
    }

    private fun updateUserArrow(lat: Double, lon: Double, bearingDeg: Double) {
        try {
            val dist = 0.00035
            val rad = Math.toRadians(bearingDeg)
            val tipLat = lat + cos(rad) * dist
            val tipLon = lon + sin(rad) * dist
            val leftBearing = Math.toRadians(bearingDeg + 150.0)
            val rightBearing = Math.toRadians(bearingDeg - 150.0)
            val baseDist = dist * 0.6
            val leftLat = lat + cos(leftBearing) * baseDist
            val leftLon = lon + sin(leftBearing) * baseDist
            val rightLat = lat + cos(rightBearing) * baseDist
            val rightLon = lon + sin(rightBearing) * baseDist

            val arrow = org.maplibre.geojson.Polygon.fromLngLats(
                listOf(
                    listOf(
                        Point.fromLngLat(lon, lat),
                        Point.fromLngLat(leftLon, leftLat),
                        Point.fromLngLat(tipLon, tipLat),
                        Point.fromLngLat(rightLon, rightLat),
                        Point.fromLngLat(lon, lat)
                    )
                )
            )
            locationSource?.setGeoJson(Feature.fromGeometry(arrow))
        } catch (_: Exception) {}
    }

    private fun openRoadsDb() {
        dbExecutor.execute {
            try {
                val dbFile = File("/storage/emulated/0/osmdroid/roads.db")
                if (dbFile.exists()) {
                    roadsDb = SQLiteDatabase.openDatabase(
                        dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
                    )
                    mainHandler.post { diagView.text = "ROADS DB: ${dbFile.length()} B" }
                } else {
                    mainHandler.post { diagView.text = "roads.db missing" }
                }
            } catch (e: Exception) {
                mainHandler.post { diagView.text = "roads.db open error: ${e.message}" }
            }
        }
    }

    private fun scheduleCrossStreetCheck(lat: Double, lon: Double, bearing: Double) {
        val now = System.currentTimeMillis()
        if (now - lastQueryTimeMs < 1500) return
        lastQueryTimeMs = now

        dbExecutor.execute {
            val db = roadsDb ?: return@execute
            try {
                val cosLat = cos(Math.toRadians(lat))
                val searchLat = 0.0012
                val searchLon = 0.0012 / max(cosLat, 0.2)
                val cursor = db.rawQuery(
                    "SELECT name, lat1, lon1, lat2, lon2 FROM roads " +
                        "WHERE maxlat >= ? AND minlat <= ? AND maxlon >= ? AND minlon <= ? AND name IS NOT NULL",
                    arrayOf(
                        (lat - searchLat).toString(),
                        (lat + searchLat).toString(),
                        (lon - searchLon).toString(),
                        (lon + searchLon).toString()
                    )
                )

                var bestName: String? = null
                var bestDist = Double.MAX_VALUE
                val hRad = Math.toRadians(bearing)

                cursor.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0)
                        val lat1 = c.getDouble(1)
                        val lon1 = c.getDouble(2)
                        val lat2 = c.getDouble(3)
                        val lon2 = c.getDouble(4)

                        val midLat = (lat1 + lat2) / 2.0
                        val midLon = (lon1 + lon2) / 2.0
                        val dN = (midLat - lat) * 111320.0
                        val dE = (midLon - lon) * 111320.0 * cosLat
                        val dist = hypot(dN, dE)
                        if (dist > 150.0) continue

                        val angle = atan2(dE, dN)
                        val diff = abs(((angle - hRad + PI) % (2 * PI)) - PI)
                        if (diff < 1.0 && dist < bestDist) {
                            bestDist = dist
                            bestName = name
                        }
                    }
                }

                if (bestName != null) {
                    val speakNow = bestName != lastSpokenCross && System.currentTimeMillis() - lastSpokenTimeMs > 4000
                    mainHandler.post {
                        crossStreetView.text = "CROSS STREET: $bestName (${bestDist.toInt()} m)"
                        if (speakNow) {
                            lastSpokenCross = bestName
                            lastSpokenTimeMs = System.currentTimeMillis()
                            tts?.speak("Approaching $bestName", TextToSpeech.QUEUE_FLUSH, null, "cross")
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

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
        try { roadsDb?.close() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        try { glyphServer?.close() } catch (_: Exception) {}
        dbExecutor.shutdownNow()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}
