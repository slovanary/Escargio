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
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.ArchiveFileFactory
import org.osmdroid.tileprovider.modules.IArchiveFile
import org.osmdroid.tileprovider.modules.MapTileFileArchiveProvider
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.util.Locale
import kotlin.math.*

class MainActivity : Activity(), SensorEventListener {

    private lateinit var map: MapView
    private lateinit var statusView: TextView
    private lateinit var modeView: TextView
    private var marker: Marker? = null
    private var firstFix = true
    private var distanceMeters = 0.0
    private var lastPoint: GeoPoint? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }

    // Mode state
    private var imuOnlyMode = false
    private var stableFixCount = 0

    // IMU state
    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false

    private var headingDeg = 0.0        // Current heading in degrees
    private var speedMps = 0.0          // Forward speed
    private var anchorLat = 42.86
    private var anchorLon = -71.49
    private var northMeters = 0.0
    private var eastMeters = 0.0
    private var lastSensorTimeNs = 0L

    // Gyro bias calibration
    private var gyroBiasZ = 0.0
    private var gyroCalibCount = 0
    private var gyroCalibSum = 0.0
    private var gyroCalibrated = false

    // ZUPT counter
    private var stillFrames = 0

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            if (imuOnlyMode) return
            val loc = result.lastLocation ?: return
            val point = GeoPoint(loc.latitude, loc.longitude)

            if (marker == null) {
                marker = Marker(map).apply {
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                }
                map.overlays.add(marker)
            }
            marker?.position = point

            lastPoint?.let { prev ->
                val dist = prev.distanceToAsDouble(point)
                if (dist > 1.0 && dist < 50.0) distanceMeters += dist
            }
            lastPoint = point

            val gpsSpeedKmh = loc.speed * 3.6f
            val gpsBearing = if (loc.hasBearing()) loc.bearing else headingDeg.toFloat()

            // Update anchor for IMU
            anchorLat = loc.latitude
            anchorLon = loc.longitude
            headingDeg = gpsBearing.toDouble()
            speedMps = loc.speed.toDouble()
            northMeters = 0.0
            eastMeters = 0.0

            if (gpsSpeedKmh > 5f && loc.hasBearing()) {
                map.setMapOrientation(-gpsBearing)
            } else if (gpsSpeedKmh <= 2f) {
                map.setMapOrientation(0f)
            }

            if (firstFix) {
                map.controller.setZoom(14.0)
                map.controller.setCenter(point)
                firstFix = false
            } else {
                map.controller.setCenter(point)
            }
            map.invalidate()

            statusView.text = String.format(
                Locale.US,
                "GPS: %.6f, %.6f\nSPD: %.1f km/h  HDG: %.1f°  ACC: %.1f m\nDIST: %.0f m",
                loc.latitude, loc.longitude, gpsSpeedKmh, gpsBearing, loc.accuracy, distanceMeters
            )

            // Once we have 3 good fixes, turn GPS off and switch to IMU
            if (loc.accuracy < 15f) {
                stableFixCount++
            } else {
                stableFixCount = 0
            }
            if (stableFixCount >= 3 && !imuOnlyMode) {
                switchToImuOnly()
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

        val osmConfig = Configuration.getInstance()
        osmConfig.load(this, getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
        osmConfig.userAgentValue = "escargo/1.0 (com.bill.escargo)"

        val base = File("/storage/emulated/0")
        val osmRoot = listOf("osmdroid", "Osmdroid")
            .map { File(base, it) }
            .firstOrNull { it.exists() } ?: File(base, "osmdroid")

        val zipFiles = osmRoot.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
            ?: emptyList()

        val archives: Array<IArchiveFile> = zipFiles
            .mapNotNull { ArchiveFileFactory.getArchiveFile(it) }
            .toTypedArray()

        val offlineSource = XYTileSource("Mapnik", 7, 14, 256, ".png", arrayOf())

        val receiver = SimpleRegisterReceiver(this)
        val archiveProvider = MapTileFileArchiveProvider(receiver, offlineSource, archives)
        val providerArray = MapTileProviderArray(offlineSource, receiver, arrayOf(archiveProvider))

        val root = FrameLayout(this)

        map = MapView(this, providerArray).apply {
            setTileSource(offlineSource)
            setUseDataConnection(false)
            setMultiTouchControls(true)
            minZoomLevel = 7.0
            maxZoomLevel = 14.0
            controller.setZoom(14.0)
            controller.setCenter(GeoPoint(42.86, -71.49))
            isTilesScaledToDpi = true
        }

        root.addView(map, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(210, 0, 0, 0))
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

        setContentView(root)

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                1001
            )
        } else {
            startAll()
        }
    }

    private fun startAll() {
        startLocationUpdates()
        startImu()
    }

    // ---------------- IMU ----------------
    private fun startImu() {
        val rot = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rot != null) sensorManager.registerListener(this, rot, SensorManager.SENSOR_DELAY_GAME)
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (gyro != null) sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (accel != null) sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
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
                    headingDeg = (headingDeg + Math.toDegrees((gz - gyroBiasZ) * dt) + 360.0) % 360.0
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (imuOnlyMode) {
                    val dt = 0.02
                    // Forward axis of phone is -Z or +Y depending on mount; use phone Y as forward
                    // After rotation into world, project onto heading vector
                    if (hasRotation) {
                        val ax = event.values[0].toDouble()
                        val ay = event.values[1].toDouble()
                        val az = event.values[2].toDouble()
                        // World frame forward vector from heading
                        val hRad = Math.toRadians(headingDeg)
                        val fwdX = sin(hRad)
                        val fwdY = cos(hRad)
                        // Rotate phone accel into world (approx using rotation matrix rows)
                        val wx = rotationMatrix[0] * ax + rotationMatrix[1] * ay + rotationMatrix[2] * az
                        val wy = rotationMatrix[3] * ax + rotationMatrix[4] * ay + rotationMatrix[5] * az
                        val aFwd = wx * fwdX + wy * fwdY
                        speedMps += aFwd * dt
                        if (speedMps < 0) speedMps = 0.0
                        // ZUPT
                        if (abs(aFwd) < 0.15 && abs(speedMps) < 0.3) {
                            stillFrames++
                            if (stillFrames > 25) speedMps = 0.0
                        } else {
                            stillFrames = 0
                        }
                        val ds = speedMps * dt
                        val dNorth = ds * cos(hRad)
                        val dEast = ds * sin(hRad)
                        northMeters += dNorth
                        eastMeters += dEast
                        distanceMeters += ds
                        // Convert back to lat/lon for map marker
                        val lat = anchorLat + northMeters / 111320.0
                        val lon = anchorLon + eastMeters / (111320.0 * cos(Math.toRadians(anchorLat)))
                        val point = GeoPoint(lat, lon)
                        marker?.position = point
                        if (speedMps * 3.6 > 5.0) map.setMapOrientation(-headingDeg.toFloat())
                        map.controller.setCenter(point)
                        map.invalidate()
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

    override fun onResume() { super.onResume(); map.onResume() }
    override fun onPause() { super.onPause(); map.onPause() }
    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
        sensorManager.unregisterListener(this)
    }
}
