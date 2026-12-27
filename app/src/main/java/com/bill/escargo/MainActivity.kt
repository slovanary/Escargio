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
import android.view.Gravity
import android.widget.Button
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
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.VectorSource
import java.io.File
import java.util.Locale
import kotlin.math.*

class MainActivity : Activity(), SensorEventListener {

    private lateinit var mapView: MapView
    private lateinit var statusView: TextView
    private lateinit var modeView: TextView
    private var firstFix = true
    private var distanceMeters = 0.0
    private var lastPoint: LatLng? = null
    private var trailPoints = mutableListOf<LatLng>()
    private var trailLayer: LineLayer? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }

    private var imuOnlyMode = false
    private var stableFixCount = 0

    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false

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
    private var stillFrames = 0
    private var headingUpMode = true

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            if (imuOnlyMode) return
            val loc = result.lastLocation ?: return
            val point = LatLng(loc.latitude, loc.longitude)

            lastPoint?.let { prev ->
                val dist = distanceBetween(prev, point)
                if (dist > 1.0 && dist < 50.0) distanceMeters += dist
            }
            lastPoint = point
            addTrailPoint(point)

            val gpsSpeedKmh = loc.speed * 3.6f
            val gpsBearing = if (loc.hasBearing()) loc.bearing else headingDeg.toFloat()

            anchorLat = loc.latitude
            anchorLon = loc.longitude
            headingDeg = gpsBearing.toDouble()
            speedMps = loc.speed.toDouble()
            northMeters = 0.0
            eastMeters = 0.0

            applyOrientation(gpsSpeedKmh, gpsBearing)

            if (firstFix) {
                mapView.getMapAsync { map ->
                    map.cameraPosition = CameraPosition.Builder().target(point).zoom(14.0).build()
                }
                firstFix = false
            } else {
                mapView.getMapAsync { map ->
                    map.cameraPosition = CameraPosition.Builder().target(point).build()
                }
            }

            statusView.text = String.format(
                Locale.US,
                "GPS: %.6f, %.6f\nSPD: %.1f km/h  HDG: %.1f°  ACC: %.1f m\nDIST: %.0f m",
                loc.latitude, loc.longitude, gpsSpeedKmh, gpsBearing, loc.accuracy, distanceMeters
            )

            if (loc.accuracy < 15f) stableFixCount++ else stableFixCount = 0
            if (stableFixCount >= 3 && !imuOnlyMode) switchToImuOnly()
        }
    }

    private fun distanceBetween(a: LatLng, b: LatLng): Double {
        val latDiff = Math.toRadians(b.latitude - a.latitude)
        val lonDiff = Math.toRadians(b.longitude - a.longitude)
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val h = sin(latDiff / 2).pow(2) + cos(lat1) * cos(lat2) * sin(lonDiff / 2).pow(2)
        return 6371000.0 * 2 * asin(sqrt(h))
    }

    private fun addTrailPoint(point: LatLng) {
        trailPoints.add(point)
        if (trailPoints.size > 500) trailPoints.removeAt(0)
        trailLayer?.setProperties(PropertyFactory.lineColor(Color.argb(180, 30, 120, 255)))
    }

    private fun applyOrientation(speedKmh: Float, bearing: Float) {
        if (!headingUpMode) return
        if (speedKmh > 5f) {
            mapView.getMapAsync { map ->
                map.cameraPosition = CameraPosition.Builder()
                    .bearing(bearing.toDouble())
                    .build()
            }
        } else if (speedKmh <= 2f) {
            mapView.getMapAsync { map ->
                map.cameraPosition = CameraPosition.Builder().bearing(0.0).build()
            }
        }
    }

    private fun switchToImuOnly() {
        imuOnlyMode = true
        fusedClient.removeLocationUpdates(locationCallback)
        modeView.text = "MODE: IMU ONLY (GPS OFF)"
        modeView.setTextColor(Color.RED)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)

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

        modeView = TextView(this).apply {
            text = "MODE: GPS"
            textSize = 12f
            setTextColor(Color.GREEN)
            setPadding(16, 12, 16, 4)
        }
        overlay.addView(modeView)

        statusView = TextView(this).apply {
            text = "Waiting for GPS..."
            textSize = 11f
            setTextColor(Color.YELLOW)
            setPadding(16, 0, 16, 12)
        }
        overlay.addView(statusView)

        root.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))

        val headingButton = Button(this).apply {
            text = "HDG UP"
            textSize = 12f
            setOnClickListener {
                headingUpMode = !headingUpMode
                text = if (headingUpMode) "HDG UP" else "N UP"
                if (!headingUpMode) {
                    mapView.getMapAsync { map ->
                        map.cameraPosition = CameraPosition.Builder().bearing(0.0).build()
                    }
                }
            }
        }
        root.addView(headingButton, FrameLayout.LayoutParams(200, 120, Gravity.TOP or Gravity.END).apply {
            topMargin = 200; marginEnd = 20
        })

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
        val pmtilesPath = "/storage/emulated/0/osmdroid/new-hampshire-base.pmtiles"
        val styleJson = """
        {
          "version": 8,
          "sources": {
            "openmaptiles": {
              "type": "vector",
              "url": "pmtiles://file://$pmtilesPath"
            }
          },
          "layers": [
            {
              "id": "background",
              "type": "background",
              "paint": { "background-color": "#f8f4f0" }
            },
            {
              "id": "water",
              "type": "fill",
              "source": "openmaptiles",
              "source-layer": "water",
              "paint": { "fill-color": "#a0c8f0" }
            },
            {
              "id": "waterway",
              "type": "line",
              "source": "openmaptiles",
              "source-layer": "waterway",
              "paint": { "line-color": "#a0c8f0", "line-width": 1 }
            },
            {
              "id": "building",
              "type": "fill",
              "source": "openmaptiles",
              "source-layer": "building",
              "paint": { "fill-color": "#e6e2dd", "fill-outline-color": "#d0ccc5" }
            },
            {
              "id": "transportation",
              "type": "line",
              "source": "openmaptiles",
              "source-layer": "transportation",
              "paint": {
                "line-color": "#ffffff",
                "line-width": { "stops": [[7, 0.5], [14, 4]] }
              }
            },
            {
              "id": "transportation_name",
              "type": "symbol",
              "source": "openmaptiles",
              "source-layer": "transportation_name",
              "layout": {
                "text-field": "{name}",
                "text-size": 12
              },
              "paint": { "text-color": "#333333" }
            },
            {
              "id": "place",
              "type": "symbol",
              "source": "openmaptiles",
              "source-layer": "place",
              "layout": {
                "text-field": "{name}",
                "text-size": 14
              },
              "paint": { "text-color": "#222222" }
            },
            {
              "id": "poi",
              "type": "symbol",
              "source": "openmaptiles",
              "source-layer": "poi",
              "layout": {
                "text-field": "{name}",
                "text-size": 11
              },
              "paint": { "text-color": "#666666" }
            }
          ]
        }
        """.trimIndent()

        mapView.getMapAsync { map ->
            map.setStyle(Style.Builder().fromJson(styleJson)) { style ->
                val source = VectorSource("openmaptiles", "pmtiles://file://$pmtilesPath")
                style.addSource(source)
                trailLayer = LineLayer("trail", "openmaptiles").withProperties(
                    PropertyFactory.lineColor(Color.argb(180, 30, 120, 255)),
                    PropertyFactory.lineWidth(4f)
                )
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(42.86, -71.49))
                    .zoom(14.0)
                    .build()
            }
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
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                hasRotation = true
            }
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
                    val gyroDelta = Math.toDegrees((gz - gyroBiasZ) * dt)
                    headingDeg = (headingDeg + gyroDelta + 360.0) % 360.0
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (imuOnlyMode) {
                    val dt = 0.02
                    if (hasRotation) {
                        val ax = event.values[0].toDouble()
                        val ay = event.values[1].toDouble()
                        val az = event.values[2].toDouble()
                        val hRad = Math.toRadians(headingDeg)
                        val fwdX = sin(hRad)
                        val fwdY = cos(hRad)
                        val wx = rotationMatrix[0] * ax + rotationMatrix[1] * ay + rotationMatrix[2] * az
                        val wy = rotationMatrix[3] * ax + rotationMatrix[4] * ay + rotationMatrix[5] * az
                        val aFwd = wx * fwdX + wy * fwdY
                        speedMps += aFwd * dt
                        if (speedMps < 0) speedMps = 0.0

                        if (abs(aFwd) < 0.15 && abs(speedMps) < 0.3) {
                            stillFrames++
                            if (stillFrames > 25) speedMps = 0.0
                        } else {
                            stillFrames = 0
                        }

                        val ds = speedMps * dt
                        northMeters += ds * cos(hRad)
                        eastMeters += ds * sin(hRad)
                        distanceMeters += ds

                        val lat = anchorLat + northMeters / 111320.0
                        val lon = anchorLon + eastMeters / (111320.0 * cos(Math.toRadians(anchorLat)))
                        val point = LatLng(lat, lon)
                        addTrailPoint(point)

                        mapView.getMapAsync { map ->
                            map.cameraPosition = CameraPosition.Builder().target(point).build()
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
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}
