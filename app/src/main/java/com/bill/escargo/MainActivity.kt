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
import kotlin.concurrent.thread
import kotlin.math.*

class MainActivity : Activity(), SensorEventListener {

    private lateinit var mapView: MapView
    private lateinit var statusView: TextView
    private lateinit var diagView: TextView
    private var mapLibreMap: MapLibreMap? = null
    private var locationSource: GeoJsonSource? = null
    private var firstFix = true
    private var headingUpMode = true
    private var glyphServer: ServerSocket? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }

    private var headingDeg = 0.0
    private var speedMps = 0.0
    private var anchorLat = 42.86
    private var anchorLon = -71.49
    private var northMeters = 0.0
    private var eastMeters = 0.0
    private var distanceMeters = 0.0
    private var lastSensorTimeNs = 0L
    private var gyroBiasZ = 0.0
    private var gyroCalibCount = 0
    private var gyroCalibSum = 0.0
    private var gyroCalibrated = false
    private var imuOnlyMode = false
    private var stableFixCount = 0

    private lateinit var locationCallback: LocationCallback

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

                updateUserArrow(point.latitude, point.longitude, headingDeg)

                val map = mapLibreMap
                if (map != null) {
                    val builder = CameraPosition.Builder().target(point)
                    if (firstFix) {
                        builder.zoom(14.0)
                        firstFix = false
                    }
                    if (headingUpMode && gpsSpeedKmh > 5f) {
                        builder.bearing(gpsBearing.toDouble())
                    } else if (gpsSpeedKmh <= 2f) {
                        builder.bearing(0.0)
                    }
                    map.cameraPosition = builder.build()
                }

                statusView.text = String.format(
                    Locale.US,
                    "GPS: %.6f, %.6f\nSPD: %.1f km/h HDG: %.1f° ACC: %.1f m\nDIST: %.0f m",
                    loc.latitude, loc.longitude, gpsSpeedKmh, gpsBearing, loc.accuracy, distanceMeters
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
            text = "MBTiles: checking..."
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
        val mbtilesFile = File("/storage/emulated/0/osmdroid/new-hampshire.mbtiles")
        diagView.text = "MBTiles exists: ${mbtilesFile.exists()} (${mbtilesFile.length()} B)\n${mbtilesFile.absolutePath}"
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
                "text-font": ["Noto Sans Regular"],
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
                "text-font": ["Noto Sans Regular"],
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
                "text-font": ["Noto Sans Regular"],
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
                                    // /fonts/Noto%20Sans%20Regular/0-255.pbf
                                    val rel = path.removePrefix("/fonts/").replace("%20", " ")
                                    val bytes = try {
                                        assets.open("fonts/$rel").use { it.readBytes() }
                                    } catch (e: Exception) {
                                        null
                                    }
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
                    northMeters += ds * cos(hRad)
                    eastMeters += ds * sin(hRad)
                    distanceMeters += ds
                    val lat = anchorLat + northMeters / 111320.0
                    val lon = anchorLon + eastMeters / (111320.0 * cos(Math.toRadians(anchorLat)))
                    updateUserArrow(lat, lon, headingDeg)

                    val map = mapLibreMap
                    if (map != null) {
                        val builder = CameraPosition.Builder().target(LatLng(lat, lon))
                        if (headingUpMode && speedMps * 3.6 > 5.0) {
                            builder.bearing(headingDeg)
                        }
                        map.cameraPosition = builder.build()
                    }

                    statusView.text = String.format(
                        Locale.US,
                        "IMU LAT: %.6f LON: %.6f\nSPD: %.1f km/h HDG: %.1f°\nDIST: %.0f m",
                        lat, lon, speedMps * 3.6, headingDeg, distanceMeters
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
        try { glyphServer?.close() } catch (_: Exception) {}
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}
