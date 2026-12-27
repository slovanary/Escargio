package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.drawable.ColorDrawable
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
import android.view.Gravity
import android.view.View
import android.widget.Button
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
import org.osmdroid.views.overlay.Polyline
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.*

class MainActivity : Activity(), SensorEventListener {

    private lateinit var map: MapView
    private lateinit var statusView: TextView
    private lateinit var modeView: TextView
    private lateinit var headingButton: Button
    private var marker: Marker? = null
    private var trail: Polyline? = null
    private var trailPoints = mutableListOf<GeoPoint>()
    private var firstFix = true
    private var distanceMeters = 0.0
    private var lastPoint: GeoPoint? = null

    private var headingUpMode = true

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }

    private var imuOnlyMode = false
    private var stableFixCount = 0

    private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false

    private var headingDeg = 0.0
    private var speedMps = 0.0
    private var visualSpeedMps = 0.0
    private var visualYawRate = 0.0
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

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var camW = 160
    private var camH = 120
    private var focalPx = 160f
    private var camHeightM = 1.2

    private var prevFrame: IntArray? = null
    private var lastFrameTimeMs = 0L
    private var visualValidFrames = 0
    private var meanLuma = 0.0

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            if (imuOnlyMode) return
            val loc = result.lastLocation ?: return
            val point = GeoPoint(loc.latitude, loc.longitude)

            updateMarker(point, if (loc.hasBearing()) loc.bearing else headingDeg.toFloat())
            addTrailPoint(point)

            lastPoint?.let { prev ->
                val dist = prev.distanceToAsDouble(point)
                if (dist > 1.0 && dist < 50.0) distanceMeters += dist
            }
            lastPoint = point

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

            if (loc.accuracy < 15f) stableFixCount++ else stableFixCount = 0
            if (stableFixCount >= 3 && !imuOnlyMode) switchToImuOnly()
        }
    }

    private fun updateMarker(point: GeoPoint, bearing: Float) {
        if (marker == null) {
            marker = Marker(map).apply {
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                title = "Current location"
            }
            map.overlays.add(marker)
        }
        marker?.position = point
        marker?.rotation = -bearing
    }

    private fun addTrailPoint(point: GeoPoint) {
        trailPoints.add(point)
        if (trailPoints.size > 500) trailPoints.removeAt(0)
        if (trail == null) {
            trail = Polyline(map).apply {
                outlinePaint.color = Color.argb(180, 30, 120, 255)
                outlinePaint.strokeWidth = 8f
            }
            map.overlays.add(0, trail)
        }
        trail?.setPoints(trailPoints)
    }

    private fun applyOrientation(speedKmh: Float, bearing: Float) {
        if (!headingUpMode) {
            map.setMapOrientation(0f)
            return
        }
        if (speedKmh > 5f) {
            map.setMapOrientation(-bearing)
        } else if (speedKmh <= 2f) {
            map.setMapOrientation(0f)
        }
    }

    private fun switchToImuOnly() {
        imuOnlyMode = true
        fusedClient.removeLocationUpdates(locationCallback)
        modeView.text = "MODE: IMU + VISUAL (GPS OFF)"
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
            // Dark-ish background when tiles missing
            setBackgroundColor(Color.rgb(30, 30, 30))
        }

        root.addView(map, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Top overlay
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

        // Heading-up toggle button (top-right)
        headingButton = Button(this).apply {
            text = "HDG UP"
            textSize = 12f
            setOnClickListener {
                headingUpMode = !headingUpMode
                text = if (headingUpMode) "HDG UP" else "N UP"
                if (!headingUpMode) map.setMapOrientation(0f)
            }
        }
        val btnParams = FrameLayout.LayoutParams(
            200,
            120,
            Gravity.TOP or Gravity.END
        ).apply { topMargin = 200; marginEnd = 20 }
        root.addView(headingButton, btnParams)

        // Zoom buttons (bottom-right)
        val zoomIn = Button(this).apply {
            text = "+"
            textSize = 22f
            setOnClickListener { map.controller.zoomIn() }
        }
        val zoomOut = Button(this).apply {
            text = "−"
            textSize = 22f
            setOnClickListener { map.controller.zoomOut() }
        }
        root.addView(zoomIn, FrameLayout.LayoutParams(110, 110, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = 200; marginEnd = 20
        })
        root.addView(zoomOut, FrameLayout.LayoutParams(110, 110, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = 80; marginEnd = 20
        })

        setContentView(root)

        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }

        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1001) else startAll()
    }

    private fun startAll() {
        startLocationUpdates()
        startImu()
        startCamera()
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
                    headingDeg = (headingDeg + gyroDelta + visualYawRate * dt + 360.0) % 360.0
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

                        val effSpeed = if (visualValidFrames > 3) 0.7 * speedMps + 0.3 * visualSpeedMps else speedMps
                        val ds = effSpeed * dt
                        val dNorth = ds * cos(hRad)
                        val dEast = ds * sin(hRad)
                        northMeters += dNorth
                        eastMeters += dEast
                        distanceMeters += ds

                        val lat = anchorLat + northMeters / 111320.0
                        val lon = anchorLon + eastMeters / (111320.0 * cos(Math.toRadians(anchorLat)))
                        val point = GeoPoint(lat, lon)
                        updateMarker(point, headingDeg.toFloat())
                        addTrailPoint(point)
                        applyOrientation((effSpeed * 3.6).toFloat(), headingDeg.toFloat())
                        map.controller.setCenter(point)
                        map.invalidate()

                        statusView.text = String.format(
                            Locale.US,
                            "IMU+V LAT: %.6f LON: %.6f\nSPD: %.1f km/h HDG: %.1f°\nVIS SPD: %.1f  VIS YAW: %.2f  LUMA: %.0f\nDIST: %.0f m",
                            lat, lon, effSpeed * 3.6, headingDeg, visualSpeedMps * 3.6, visualYawRate, meanLuma, distanceMeters
                        )
                    }
                }
            }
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
            camW = 160
            camH = 120
            focalPx = (focalLenMm / sensorW) * camW

            imageReader = ImageReader.newInstance(camW, camH, ImageFormat.YUV_420_888, 2)
            cameraThread = HandlerThread("CamThread").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)

            imageReader?.setOnImageAvailableListener(
                ImageReader.OnImageAvailableListener { reader ->
                    val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
                    try {
                        processFrame(image)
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
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 2)
                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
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
        } catch (e: Exception) {}
    }

    private fun processFrame(image: Image) {
        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride

        val gw = 32
        val gh = 24
        val cur = IntArray(gw * gh)
        val sx = width.toFloat() / gw
        val sy = height.toFloat() / gh
        var sum = 0L
        var sumSq = 0L
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val px = (gx * sx).toInt().coerceIn(0, width - 1)
                val py = (gy * sy).toInt().coerceIn(0, height - 1)
                val idx = py * rowStride + px
                val v = if (idx < buffer.limit()) buffer.get(idx).toInt() and 0xFF else 0
                cur[gy * gw + gx] = v
                sum += v
                sumSq += v * v
            }
        }

        val n = gw * gh
        meanLuma = sum.toDouble() / n
        val variance = sumSq.toDouble() / n - meanLuma * meanLuma
        val contrast = sqrt(variance)

        val prev = prevFrame
        prevFrame = cur
        val nowMs = System.currentTimeMillis()
        val dt = if (lastFrameTimeMs == 0L) 0.033 else (nowMs - lastFrameTimeMs) / 1000.0
        lastFrameTimeMs = nowMs

        val minContrast = if (meanLuma < 60.0) 4.0 else 12.0
        if (prev == null || contrast < minContrast || !imuOnlyMode) {
            visualValidFrames = 0
            return
        }

        var totalDx = 0.0
        var totalExpansion = 0.0
        var blocks = 0
        val blockSize = 4
        val search = 3
        val cx = gw / 2.0
        val cy = gh / 2.0
        val startRow = if (meanLuma < 60.0) gh / 2 else 4

        for (by in startRow until gh - 4 step blockSize) {
            for (bx in 4 until gw - 4 step blockSize) {
                var bestDiff = Int.MAX_VALUE
                var bestDx = 0
                var bestDy = 0
                for (dy in -search..search) {
                    for (dx in -search..search) {
                        var diff = 0
                        for (iy in 0 until blockSize) {
                            for (ix in 0 until blockSize) {
                                val px = bx + ix
                                val py = by + iy
                                val qx = (px + dx).coerceIn(0, gw - 1)
                                val qy = (py + dy).coerceIn(0, gh - 1)
                                diff += abs(cur[py * gw + px] - prev[qy * gw + qx])
                            }
                        }
                        if (diff < bestDiff) {
                            bestDiff = diff
                            bestDx = dx
                            bestDy = dy
                        }
                    }
                }
                val diffLimit = if (meanLuma < 60.0) 15 else 25
                if (bestDiff < blockSize * blockSize * diffLimit) {
                    val bxCenter = bx + blockSize / 2.0
                    val byCenter = by + blockSize / 2.0
                    val rx = bxCenter - cx
                    val ry = byCenter - cy
                    val r = hypot(rx, ry) + 1e-3
                    val radialFlow = (bestDx * rx + bestDy * ry) / r
                    totalExpansion += radialFlow / r
                    totalDx += bestDx
                    blocks++
                }
            }
        }

        if (blocks < 6) {
            visualValidFrames = 0
            return
        }

        val avgDx = totalDx / blocks
        val avgExpansion = totalExpansion / blocks

        visualYawRate = -(avgDx / focalPx) * (180.0 / PI) / dt
        val vVis = avgExpansion * camHeightM * focalPx / dt
        visualSpeedMps = vVis.coerceIn(-2.0, 40.0)
        visualValidFrames++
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
