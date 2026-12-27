package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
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
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var map: MapView
    private lateinit var statusView: TextView
    private var marker: Marker? = null
    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }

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
            map.invalidate()
            statusView.text = String.format(
                Locale.US,
                "SPEED: %.1f km/h  HDG: %.1f°  ACC: %.1f m",
                loc.speed * 3.6f,
                if (loc.hasBearing()) loc.bearing else -1f,
                loc.accuracy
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
        val tilesDir = listOf("tiles", "Tiles")
            .map { File(osmRoot, it) }
            .firstOrNull { it.exists() } ?: File(osmRoot, "tiles")

        osmConfig.osmdroidBasePath = osmRoot
        osmConfig.osmdroidTileCache = tilesDir

        val sample = File(tilesDir, "Mapnik/7/38/46.png")

        val root = FrameLayout(this)

        val offlineSource = XYTileSource("Mapnik", 7, 14, 256, ".png", arrayOf())

        map = MapView(this).apply {
            setTileSource(offlineSource)
            setUseDataConnection(false)
            setMultiTouchControls(true)
            minZoomLevel = 7.0
            maxZoomLevel = 14.0
            controller.setZoom(7.0)
            controller.setCenter(GeoPoint(43.8, -71.6))
        }

        root.addView(map, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(200, 0, 0, 0))
        }

        val diag = TextView(this).apply {
            text = "CACHE: ${tilesDir.absolutePath}\nSAMPLE: ${sample.exists()}"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(16, 16, 16, 8)
        }
        overlay.addView(diag)

        statusView = TextView(this).apply {
            text = "Waiting for GPS..."
            textSize = 12f
            setTextColor(Color.YELLOW)
            setPadding(16, 0, 16, 16)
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
            startLocationUpdates()
        }
    }

    override fun onResume() { super.onResume(); map.onResume() }
    override fun onPause() { super.onPause(); map.onPause() }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startLocationUpdates()
        }
    }

    private fun startLocationUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        ) {
            fusedClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
    }
}
