package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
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
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.*

class MainActivity : Activity(), SensorEventListener {

    private lateinit var map: MapView
    private lateinit var statusView: TextView
    private lateinit var sunView: TextView
    private var marker: Marker? = null
    private var firstFix = true
    private var distanceMeters = 0.0
    private var lastPoint: GeoPoint? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }

    private val rotationMatrix = FloatArray(9)
    @Volatile private var hasRotation = false

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var focalPxX = 1000f
    private var camW = 640
    private var camH = 480

    @Volatile private var sunPixel: Pair<Float, Float>? = null
    @Volatile private var lastCelestialLat = Double.NaN

    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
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

            val speedKmh = loc.speed * 3.6f
            val bearing = if (loc.hasBearing()) loc.bearing else -1f

            if (speedKmh > 5f && loc.hasBearing()) {
                map.setMapOrientation(-bearing)
            } else if (speedKmh <= 2f) {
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
                loc.latitude, loc.longitude, speedKmh, bearing, loc.accuracy, distanceMeters
            )
        }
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

        statusView = TextView(this).apply {
            text = "Waiting for GPS..."
            textSize = 11f
            setTextColor(Color.YELLOW)
            setPadding(16, 12, 16, 6)
        }
        overlay.addView(statusView)

        sunView = TextView(this).apply {
            text = "Sun: initializing..."
            textSize = 11f
            setTextColor(Color.CYAN)
            setPadding(16, 0, 16, 12)
        }
        overlay.addView(sunView)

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
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 1001)
        } else {
            startAll()
        }
    }

    private fun startAll() {
        startLocationUpdates()
        startImu()
        startCamera()
        startSunLoop()
    }

    private fun startImu() {
        val rot = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rot != null) {
            sensorManager.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
            hasRotation = true
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun startCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val camId = manager.cameraIdList.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return

            val chars = manager.getCameraCharacteristics(camId)
            val focalLenMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.0f
            val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val sensorW = sensorSize?.width ?: 6.0f
            camW = 640
            camH = 480
            focalPxX = (focalLenMm / sensorW) * camW

            imageReader = ImageReader.newInstance(camW, camH, ImageFormat.YUV_420_888, 2)

            cameraThread = HandlerThread("CamThread").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)

            imageReader?.setOnImageAvailableListener(
                ImageReader.OnImageAvailableListener { reader ->
                    val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
                    try {
                        detectSunFromImage(image)
                    } finally {
                        image.close()
                    }
                },
                cameraHandler
            )

            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    val previewSurface = imageReader?.surface ?: return
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                    }.build()
                    camera.createCaptureSession(
                        listOf(previewSurface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                session.setRepeatingRequest(request, null, cameraHandler)
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                        },
                        cameraHandler
                    )
                }

                override fun onDisconnected(camera: CameraDevice) { camera.close() }
                override fun onError(camera: CameraDevice, error: Int) { camera.close() }
            }, cameraHandler)

        } catch (e: Exception) {
        }
    }

    private fun detectSunFromImage(image: Image) {
        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride

        var maxY = 0
        for (y in 0 until height step 2) {
            for (x in 0 until width step 2) {
                val idx = y * rowStride + x
                if (idx < buffer.limit()) {
                    val v = buffer.get(idx).toInt() and 0xFF
                    if (v > maxY) maxY = v
                }
            }
        }

        if (maxY < 240) {
            sunPixel = null
            return
        }

        var sumX = 0.0
        var sumY = 0.0
        var count = 0
        val threshold = maxY - 20
        for (y in 0 until height step 2) {
            for (x in 0 until width step 2) {
                val idx = y * rowStride + x
                if (idx < buffer.limit()) {
                    val v = buffer.get(idx).toInt() and 0xFF
                    if (v >= threshold) {
                        sumX += x
                        sumY += y
                        count++
                    }
                }
            }
        }

        sunPixel = if (count > 0) (sumX / count).toFloat() to (sumY / count).toFloat() else null
    }

    private fun startSunLoop() {
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable {
            override fun run() {
                updateSunFix()
                handler.postDelayed(this, 1000)
            }
        })
    }

    private fun updateSunFix() {
        val pixel = sunPixel
        val nowUtc = System.currentTimeMillis() / 1000.0

        if (pixel == null || !hasRotation) {
            sunView.text = if (pixel == null) "SUN: NO SUN IN FRAME" else "SUN: IMU warming up"
            return
        }

        val u = pixel.first
        val v = pixel.second
        val cx = camW / 2f
        val cy = camH / 2f
        val dirCamX = (u - cx) / focalPxX
        val dirCamY = (v - cy) / focalPxX
        val dirCamZ = 1f

        val len = sqrt(dirCamX * dirCamX + dirCamY * dirCamY + dirCamZ * dirCamZ)
        val nx = dirCamX / len
        val ny = dirCamY / len
        val nz = dirCamZ / len

        val worldX = rotationMatrix[0] * nx + rotationMatrix[1] * ny + rotationMatrix[2] * nz
        val worldY = rotationMatrix[3] * nx + rotationMatrix[4] * ny + rotationMatrix[5] * nz
        val worldZ = rotationMatrix[6] * nx + rotationMatrix[7] * ny + rotationMatrix[8] * nz

        val sunElevDeg = Math.toDegrees(asin(worldZ.coerceIn(-1f, 1f).toDouble()))
        val sunAzimDeg = (Math.toDegrees(atan2(worldX.toDouble(), worldY.toDouble())) + 360.0) % 360.0

        val lat = solveLatitude(sunElevDeg, nowUtc)
        if (!lat.isNaN()) lastCelestialLat = lat

        sunView.text = String.format(
            Locale.US,
            "SUN: YES  ELEV: %.1f°  AZ: %.1f°\nCEL LAT: %.4f",
            sunElevDeg, sunAzimDeg, lastCelestialLat
        )
    }

    private fun solveLatitude(measElevDeg: Double, utcSec: Double): Double {
        if (measElevDeg.isNaN() || measElevDeg < 5.0) return Double.NaN

        val jd = utcSec / 86400.0 + 2440587.5
        val n = jd - 2451545.0
        val L = (280.460 + 0.9856474 * n) % 360.0
        val g = Math.toRadians((357.528 + 0.9856003 * n) % 360.0)
        val lambda = Math.toRadians(L + 1.915 * sin(g) + 0.020 * sin(2 * g))
        val eps = Math.toRadians(23.439 - 0.0000004 * n)
        val dec = asin(sin(eps) * sin(lambda))
        val ra = atan2(cos(eps) * sin(lambda), cos(lambda))
        val gmstDeg = (280.46061837 + 360.98564736629 * n) % 360.0
        val hourAngle = Math.toRadians(gmstDeg) - ra

        val sinElev = sin(Math.toRadians(measElevDeg))
        val A = sin(dec)
        val B = cos(dec) * cos(hourAngle)
        val R = hypot(A, B)
        if (R < 1e-6) return Double.NaN
        val phi = atan2(B, A)
        val arg = sinElev / R
        if (abs(arg) > 1.0) return Double.NaN
        val lat1 = Math.toDegrees(asin(arg) - phi + PI / 2)
        val lat2 = Math.toDegrees(PI - asin(arg) - phi + PI / 2)
        return if (lat1 in -90.0..90.0) lat1 else lat2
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

    override fun onResume() { super.onResume(); map.onResume() }
    override fun onPause() { super.onPause(); map.onPause() }
    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
        sensorManager.unregisterListener(this)
        captureSession?.close()
        cameraDevice?.close()
        imageReader?.close()
        cameraThread?.quitSafely()
    }
}
