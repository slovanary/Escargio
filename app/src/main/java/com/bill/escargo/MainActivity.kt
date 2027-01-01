package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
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
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.*

class MainActivity : Activity() {

    private lateinit var mapView: MapView
    private lateinit var statusView: TextView
    private lateinit var diagView: TextView
    private lateinit var crossStreetView: TextView
    private lateinit var instructionView: TextView
    private var centerButton: Button? = null

    private var mapLibreMap: MapLibreMap? = null
    private var locationSource: GeoJsonSource? = null
    private var routeSource: GeoJsonSource? = null
    private var pendingDestLat: Double? = null
    private var pendingDestLon: Double? = null
    private val pendingVias = mutableListOf<Pair<Double,Double>>()
    private var pickViaMode = false

    private var followMode = true
    private var firstFix = true
    private var glyphServer: ServerSocket? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val routeExecutor = Executors.newSingleThreadExecutor()

    private var roadsDb: SQLiteDatabase? = null
    private var graphDb: SQLiteDatabase? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var curLat = 42.86
    private var curLon = -71.49
    private var curHeadingDeg = 0.0
    private var curSpeedKmh = 0.0

    private var routeNodes = IntArray(0)
    private var routeLat = DoubleArray(0)
    private var routeLon = DoubleArray(0)
    private var routeActive = false
    private var routeNodeIdx = 0
    private var arrivedAnnounced = false
    private var lastTurnKey = ""
    private var lastTurnAtMs = 0L

    private var lastSpokenCross: String? = null
    private var lastSpokenTimeMs = 0L
    private var lastQueryTimeMs = 0L

    private lateinit var locationCallback: LocationCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                tts?.setSpeechRate(0.95f)
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                curLat = loc.latitude
                curLon = loc.longitude
                curSpeedKmh = (loc.speed * 3.6f).toDouble()
                curHeadingDeg = if (loc.hasBearing()) loc.bearing.toDouble() else curHeadingDeg

                val hdg = (curHeadingDeg + 360.0) % 360.0
                updateUserArrow(curLat, curLon, hdg)
                scheduleCrossStreetCheck(curLat, curLon, hdg)

                if (routeActive) {
                    routeExecutor.execute { updateTurnCallouts(curLat, curLon) }
                }

                val map = mapLibreMap
                if (map != null && followMode) {
                    val builder = CameraPosition.Builder().target(LatLng(curLat, curLon))
                    if (firstFix) { builder.zoom(14.0); firstFix = false }
                    if (curSpeedKmh > 5.0) builder.bearing(hdg)
                    map.cameraPosition = builder.build()
                }

                statusView.text = String.format(
                    Locale.US,
                    "GPS: %.6f, %.6f\nSPD: %.1f km/h HDG: %.1f°\nDIST: 0 m",
                    curLat, curLon, curSpeedKmh, hdg
                )
            }
        }

        buildUi()
        requestPermissions()
    }

    private fun buildUi() {
        val root = FrameLayout(this)
        mapView = MapView(this)
        root.addView(mapView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(190, 0, 0, 0))
        }
        statusView = TextView(this).apply {
            text = "Waiting for GPS..."; textSize = 12f; setTextColor(Color.YELLOW)
            setPadding(16, 12, 16, 4)
        }
        overlay.addView(statusView)

        crossStreetView = TextView(this).apply {
            text = "CROSS STREET: --"; textSize = 12f; setTextColor(Color.GREEN)
            setPadding(16, 4, 16, 4)
        }
        overlay.addView(crossStreetView)

        instructionView = TextView(this).apply {
            text = "INSTRUCTION: --"; textSize = 13f; setTextColor(Color.WHITE)
            setPadding(16, 4, 16, 4)
        }
        overlay.addView(instructionView)

        diagView = TextView(this).apply {
            text = "BUILD 1.1  ROADS: --"; textSize = 10f; setTextColor(Color.CYAN)
            setPadding(16, 0, 16, 12)
        }
        overlay.addView(diagView)

        root.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))

        // CENTER button bottom-right; long-press opens route dialog
        val cb = Button(this).apply {
            text = "CENTER"
            textSize = 13f
            setOnClickListener {
                followMode = true
                text = "CENTER"
                firstFix = true
            }
            setOnLongClickListener {
                openRouteDialog()
                true
            }
        }
        centerButton = cb
        root.addView(cb, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            bottomMargin = 80; marginEnd = 24
        })

        // Floating ROUTE button top-right (below the top overlay)
        val rb = Button(this).apply {
            text = "ROUTE"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#1E78FF"))
            setTextColor(Color.WHITE)
            setOnClickListener { openRouteDialog() }
        }
        root.addView(rb, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = 200; marginEnd = 24
        })

        setContentView(root)
        diagView.text = "BUILD 1.1  children=" + root.childCount
    }

    private fun requestPermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1001) else startAll()
    }

    private fun startAll() {
        openDbs()
        startLocationUpdates()
        setupMap()
    }

    private fun openDbs() {
        dbExecutor.execute {
            try {
                val rf = File("/storage/emulated/0/osmdroid/roads.db")
                if (rf.exists()) roadsDb = SQLiteDatabase.openDatabase(rf.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            } catch (_: Exception) {}
            try {
                val gf = File("/storage/emulated/0/osmdroid/roads_graph.db")
                if (gf.exists()) graphDb = SQLiteDatabase.openDatabase(gf.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            } catch (_: Exception) {}
            val rf = File("/storage/emulated/0/osmdroid/roads.db")
            mainHandler.post { diagView.text = "BUILD 1.1  ROADS: ${if (rf.exists()) rf.length() else 0} B" }
        }
    }

    private fun startLocationUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(500L).build()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            fusedClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
        }
    }

    private fun setupMap() {
        val mbtilesFile = File("/storage/emulated/0/osmdroid/new-hampshire.mbtiles")
        if (!mbtilesFile.exists()) return
        val port = startGlyphServer()
        val styleJson = """
        {
          "version": 8,
          "glyphs": "http://127.0.0.1:$port/fonts/{fontstack}/{range}.pbf",
          "sources": { "openmaptiles": { "type": "vector", "url": "mbtiles://${mbtilesFile.absolutePath}" } },
          "layers": [
            { "id": "background", "type": "background", "paint": { "background-color": "#f8f4f0" } },
            { "id": "water", "type": "fill", "source": "openmaptiles", "source-layer": "water", "paint": { "fill-color": "#a0c8f0" } },
            { "id": "building", "type": "fill", "source": "openmaptiles", "source-layer": "building", "paint": { "fill-color": "#e6e2dd" } },
            { "id": "transportation", "type": "line", "source": "openmaptiles", "source-layer": "transportation",
              "paint": { "line-color": "#ffffff", "line-width": ["interpolate", ["linear"], ["zoom"], 12, 1, 16, 4] } },
            { "id": "transportation_name", "type": "symbol", "source": "openmaptiles", "source-layer": "transportation_name",
              "layout": { "text-field": "{name}", "text-font": ["NotoSansRegular"],
                "text-size": ["interpolate", ["linear"], ["zoom"], 13, 10, 17, 14], "symbol-placement": "line", "text-max-angle": 30 },
              "paint": { "text-color": "#333333", "text-halo-color": "#ffffff", "text-halo-width": 1 } },
            { "id": "place", "type": "symbol", "source": "openmaptiles", "source-layer": "place",
              "layout": { "text-field": "{name}", "text-font": ["NotoSansRegular"],
                "text-size": ["interpolate", ["linear"], ["zoom"], 10, 10, 14, 13] },
              "paint": { "text-color": "#222222", "text-halo-color": "#ffffff", "text-halo-width": 1 } },
            { "id": "poi", "type": "symbol", "source": "openmaptiles", "source-layer": "poi",
              "layout": { "text-field": "{name}", "text-font": ["NotoSansRegular"], "text-size": 10 },
              "paint": { "text-color": "#666666" } }
          ]
        }
        """.trimIndent()

        mapView.getMapAsync { map: MapLibreMap ->
            mapLibreMap = map
            map.addOnCameraMoveStartedListener(MapLibreMap.OnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    followMode = false
                    mainHandler.post { centerButton?.text = "CENTER (free)" }
                }
            })
            map.addOnMapLongClickListener { latLng ->
                if (pickViaMode) {
                    pickViaMode = false
                    val name = reverseGeocodeRoadName(latLng.latitude, latLng.longitude)
                    pendingVias.add(latLng.latitude to latLng.longitude)
                    instructionView.text = "Via added: " + (name ?: String.format(Locale.US, "%.5f,%.5f", latLng.latitude, latLng.longitude))
                    openRouteDialog()
                } else {
                    pendingDestLat = latLng.latitude
                    pendingDestLon = latLng.longitude
                    openRouteDialog()
                }
                true
            }
            val styleBuilder: Style.Builder = Style.Builder().fromJson(styleJson)
            map.setStyle(styleBuilder, object : Style.OnStyleLoaded {
                override fun onStyleLoaded(style: Style) {
                    addUserArrow(style)
                    addRouteLayer(style)
                    map.cameraPosition = CameraPosition.Builder().target(LatLng(42.86, -71.49)).zoom(14.0).build()
                }
            })
        }
    }

    private fun addUserArrow(style: Style) {
        try {
            val src = GeoJsonSource("user-location", FeatureCollection.fromFeatures(emptyArray()))
            style.addSource(src); locationSource = src
            style.addLayer(CircleLayer("user-dot-halo", "user-location").withProperties(
                PropertyFactory.circleRadius(11f), PropertyFactory.circleColor(Color.argb(90, 30, 120, 255))))
            style.addLayer(CircleLayer("user-dot", "user-location").withProperties(
                PropertyFactory.circleRadius(7f), PropertyFactory.circleColor(Color.parseColor("#1E78FF")),
                PropertyFactory.circleStrokeWidth(2f), PropertyFactory.circleStrokeColor(Color.WHITE)))
        } catch (_: Exception) {}
    }

    private fun addRouteLayer(style: Style) {
        try {
            val src = GeoJsonSource("route-source", FeatureCollection.fromFeatures(emptyArray()))
            style.addSource(src); routeSource = src
            val layer = LineLayer("route-line", "route-source").withProperties(
                PropertyFactory.lineColor(Color.parseColor("#1E78FF")),
                PropertyFactory.lineWidth(5f),
                PropertyFactory.lineCap("round"),
                PropertyFactory.lineJoin("round")
            )
            try { style.addLayerBelow(layer, "transportation_name") } catch (_: Exception) { style.addLayer(layer) }
        } catch (_: Exception) {}
    }

    private fun updateUserArrow(lat: Double, lon: Double, bearingDeg: Double) {
        try {
            val dist = 0.00035; val rad = Math.toRadians(bearingDeg)
            val tipLat = lat + cos(rad) * dist; val tipLon = lon + sin(rad) * dist
            val lb = Math.toRadians(bearingDeg + 150.0); val rb = Math.toRadians(bearingDeg - 150.0)
            val bd = dist * 0.6
            val lLat = lat + cos(lb) * bd; val lLon = lon + sin(lb) * bd
            val rLat = lat + cos(rb) * bd; val rLon = lon + sin(rb) * bd
            val arrow = org.maplibre.geojson.Polygon.fromLngLats(listOf(listOf(
                Point.fromLngLat(lon, lat), Point.fromLngLat(lLon, lLat),
                Point.fromLngLat(tipLon, tipLat), Point.fromLngLat(rLon, rLat), Point.fromLngLat(lon, lat))))
            locationSource?.setGeoJson(Feature.fromGeometry(arrow))
        } catch (_: Exception) {}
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
                                while (true) { val l = reader.readLine() ?: break; if (l.isEmpty()) break }
                                val out = sock.getOutputStream()
                                if (path.startsWith("/fonts/")) {
                                    val rel = path.removePrefix("/fonts/")
                                    val bytes = try { assets.open("fonts/$rel").use { it.readBytes() } } catch (_: Exception) { null }
                                    if (bytes != null) {
                                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/x-protobuf\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                        out.write(bytes)
                                    } else out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                                } else out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
        return port
    }

    private fun routeTo(destLat: Double, destLon: Double) {
        routeExecutor.execute {
            routeActive = false
            mainHandler.post { try { routeSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray())) } catch (_: Exception) {} }
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graphDb NULL" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, curLat, curLon)
                val endNode = nearestNodeInBbox(db, destLat, destLon)
                if (startNode < 0 || endNode < 0) { mainHandler.post { instructionView.text = "INSTRUCTION: no nearby road" }; return@execute }
                val path = computeRouteAStar(db, startNode, endNode)
                if (path.isEmpty()) { mainHandler.post { instructionView.text = "INSTRUCTION: no route" }; return@execute }
                drawRoute(db, path)
            } catch (t: Throwable) { mainHandler.post { instructionView.text = "route err: ${t.message}" } }
        }
    }

    private fun openRouteDialog() {
        val ll = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val startEdit = EditText(this).apply {
            hint = "Start (blank = current GPS)"
            setText(String.format(Locale.US, "%.5f,%.5f", curLat, curLon))
            textSize = 13f
        }
        val viaEdit = EditText(this).apply {
            hint = "Via streets (comma separated) or lat,lon"
            textSize = 13f
            if (pendingVias.isNotEmpty()) {
                setText(pendingVias.joinToString(", ") { String.format(Locale.US, "%.5f,%.5f", it.first, it.second) })
            }
        }
        val destEdit = EditText(this).apply {
            hint = "Destination street or lat,lon"
            textSize = 13f
        }

        val pdLat = pendingDestLat; val pdLon = pendingDestLon
        if (pdLat != null && pdLon != null) {
            val name = reverseGeocodeRoadName(pdLat, pdLon)
            if (name != null && name.isNotBlank()) destEdit.setText(name as CharSequence)
            else destEdit.setText((String.format(Locale.US, "%.5f,%.5f", pdLat, pdLon)) as CharSequence)
        }

        ll.addView(startEdit)
        ll.addView(viaEdit)
        // "Pick Via" row
        val pickViaBtn = Button(this).apply {
            text = "Pick Via on map"
            setOnClickListener {
                pickViaMode = true
                // dismiss dialog and prompt user
                instructionView.text = "Long-press map to add Via"
                (ll.parent as? android.app.Dialog)?.dismiss()
            }
        }
        ll.addView(pickViaBtn)
        ll.addView(destEdit)

        AlertDialog.Builder(this)
            .setTitle("Plan route")
            .setView(ll)
            .setPositiveButton("GO") { _, _ ->
                val startStr = startEdit.text.toString().trim()
                val viaStr = viaEdit.text.toString().trim()
                val destStr = destEdit.text.toString().trim()

                val startPt: Pair<Double, Double>? = if (startStr.isBlank()) curLat to curLon else parseLatLon(startStr)
                if (startPt == null) { instructionView.text = "bad start coords"; return@setPositiveButton }

                val destPt = parseLatLon(destStr)
                val vias = if (viaStr.isBlank()) emptyList() else {
                    val coordRegex = Regex("-?\\d+\\.\\d+\\s*,\\s*-?\\d+\\.\\d+")
                    val coordTokens = coordRegex.findAll(viaStr).map { it.value.trim() }.toList()
                    val remaining = coordRegex.replace(viaStr, " ")
                    val nameTokens = remaining.split(Regex("[,;]|->|\\s+via\\s+", RegexOption.IGNORE_CASE))
                        .map { it.trim() }.filter { it.isNotEmpty() }
                    coordTokens + nameTokens
                }

                if (destPt != null) {
                    routeWithStartAndDestCoords(startPt, vias, destPt)
                } else {
                    if (destStr.isBlank()) { instructionView.text = "missing destination"; return@setPositiveButton }
                    routeWithStartAndDest(startPt, vias, destStr)
                }

                pendingDestLat = null; pendingDestLon = null
                pendingVias.clear()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun routeWithStartAndDestCoords(startPt: Pair<Double, Double>, vias: List<String>, destPt: Pair<Double, Double>) {
        routeExecutor.execute {
            routeActive = false
            mainHandler.post { try { routeSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray())) } catch (_: Exception) {} }
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graphDb NULL" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, startPt.first, startPt.second)
                if (startNode < 0) { mainHandler.post { instructionView.text = "no road near start" }; return@execute }
                val seq = ArrayList<Int>(); seq.add(startNode)
                var pLat = startPt.first; var pLon = startPt.second
                for (raw in vias) {
                    val wp: Pair<Double,Double>? = parseLatLon(raw) ?: geocodeStreet(db, raw, pLat, pLon)
                    if (wp == null) { mainHandler.post { instructionView.text = "not found: $raw" }; return@execute }
                    val n = nearestNodeInBbox(db, wp.first, wp.second)
                    if (n < 0) { mainHandler.post { instructionView.text = "no node: $raw" }; return@execute }
                    seq.add(n); pLat = wp.first; pLon = wp.second
                }
                val destNode = nearestNodeInBbox(db, destPt.first, destPt.second)
                if (destNode < 0) { mainHandler.post { instructionView.text = "no node at dest" }; return@execute }
                seq.add(destNode)
                val full = ArrayList<Int>()
                for (i in 0 until seq.size - 1) {
                    val seg = computeRouteAStar(db, seq[i], seq[i+1])
                    if (seg.isEmpty()) { mainHandler.post { instructionView.text = "no segment $i" }; return@execute }
                    if (full.isNotEmpty()) full.removeAt(full.size - 1)
                    full.addAll(seg)
                }
                drawRoute(db, full)
            } catch (t: Throwable) { mainHandler.post { instructionView.text = "route err: ${t.message}" } }
        }
    }

    private fun reverseGeocodeRoadName(lat: Double, lon: Double): String? {
        val db = roadsDb ?: return null
        val cosLat = cos(Math.toRadians(lat))
        var bestName: String? = null; var bestD = Double.MAX_VALUE
        try {
            db.rawQuery("SELECT name, lat1, lon1, lat2, lon2 FROM roads WHERE minlat < ? AND maxlat > ? AND minlon < ? AND maxlon > ? LIMIT 30",
                arrayOf((lat+0.002).toString(), (lat-0.002).toString(), (lon+0.002).toString(), (lon-0.002).toString())).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)
                    val la1 = c.getDouble(1); val lo1 = c.getDouble(2)
                    val la2 = c.getDouble(3); val lo2 = c.getDouble(4)
                    val mla = (la1+la2)/2; val mlo = (lo1+lo2)/2
                    val dn = (mla-lat)*111320.0; val de = (mlo-lon)*111320.0*cosLat
                    val d = dn*dn+de*de
                    if (d < bestD) { bestD = d; bestName = name }
                }
            }
        } catch (_: Exception) {}
        return bestName
    }

    private fun parseLatLon(s: String): Pair<Double, Double>? {
        val parts = s.split(",").map { it.trim() }
        if (parts.size != 2) return null
        val la = parts[0].toDoubleOrNull() ?: return null
        val lo = parts[1].toDoubleOrNull() ?: return null
        return la to lo
    }

    private fun routeWithStartAndDest(startPt: Pair<Double, Double>, vias: List<String>, destStr: String) {
        mainHandler.post { instructionView.text = "rws: ${startPt.first},${startPt.second} dest=$destStr vias=$vias" }
        routeExecutor.execute {
            routeActive = false
            mainHandler.post { try { routeSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray())) } catch (_: Exception) {} }
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graphDb NULL" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, startPt.first, startPt.second)
                if (startNode < 0) { mainHandler.post { instructionView.text = "no road near start" }; return@execute }

                val seq = ArrayList<Int>(); seq.add(startNode)
                var pLat = startPt.first; var pLon = startPt.second

                for (raw in vias) {
                    val wp: Pair<Double,Double>? = parseLatLon(raw) ?: geocodeStreet(db, raw, pLat, pLon)
                    if (wp == null) { mainHandler.post { instructionView.text = "not found: $raw" }; return@execute }
                    val n = nearestNodeInBbox(db, wp.first, wp.second)
                    if (n < 0) { mainHandler.post { instructionView.text = "no node: $raw" }; return@execute }
                    seq.add(n); pLat = wp.first; pLon = wp.second
                }

                val destWp = geocodeStreet(db, destStr, pLat, pLon)
                if (destWp == null) { mainHandler.post { instructionView.text = "not found: $destStr" }; return@execute }
                val destNode = nearestNodeInBbox(db, destWp.first, destWp.second)
                if (destNode < 0) { mainHandler.post { instructionView.text = "no node: $destStr" }; return@execute }
                seq.add(destNode)

                val full = ArrayList<Int>()
                for (i in 0 until seq.size - 1) {
                    val seg = computeRouteAStar(db, seq[i], seq[i + 1])
                    if (seg.isEmpty()) { mainHandler.post { instructionView.text = "no segment $i" }; return@execute }
                    if (full.isNotEmpty()) full.removeAt(full.size - 1)
                    full.addAll(seg)
                }

                drawRoute(db, full)
            } catch (t: Throwable) { mainHandler.post { instructionView.text = "route err: ${t.message}" } }
        }
    }

    
    private fun routeWithStartAndDest(startPt: Pair<Double, Double>, vias: List<String>, destPt: Pair<Double, Double>) {
        routeExecutor.execute {
            routeActive = false
            mainHandler.post { try { routeSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray())) } catch (_: Exception) {} }
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graphDb NULL" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, startPt.first, startPt.second)
                if (startNode < 0) { mainHandler.post { instructionView.text = "no road near start" }; return@execute }

                val seq = ArrayList<Int>(); seq.add(startNode)
                var pLat = startPt.first; var pLon = startPt.second
                for (raw in vias) {
                    val wp: Pair<Double,Double>? = parseLatLon(raw) ?: geocodeStreet(db, raw, pLat, pLon)
                    if (wp == null) { mainHandler.post { instructionView.text = "not found: $raw" }; return@execute }
                    val n = nearestNodeInBbox(db, wp.first, wp.second)
                    if (n < 0) { mainHandler.post { instructionView.text = "no node: $raw" }; return@execute }
                    seq.add(n); pLat = wp.first; pLon = wp.second
                }
                val destNode = nearestNodeInBbox(db, destPt.first, destPt.second)
                if (destNode < 0) { mainHandler.post { instructionView.text = "no node at dest" }; return@execute }
                seq.add(destNode)

                val full = ArrayList<Int>()
                for (i in 0 until seq.size - 1) {
                    val seg = computeRouteAStar(db, seq[i], seq[i+1])
                    if (seg.isEmpty()) { mainHandler.post { instructionView.text = "no segment $i" }; return@execute }
                    if (full.isNotEmpty()) full.removeAt(full.size - 1)
                    full.addAll(seg)
                }
                drawRoute(db, full)
            } catch (t: Throwable) { mainHandler.post { instructionView.text = "route err: ${t.message}" } }
        }
    }

    private fun routeViaText(query: String) {
        val parts = query.split(Regex("[,;]|->|\\s+via\\s+", RegexOption.IGNORE_CASE))
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) { instructionView.text = "route: empty"; return }
        routeExecutor.execute {
            routeActive = false
            mainHandler.post { try { routeSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray())) } catch (_: Exception) {} }
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graphDb NULL" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, curLat, curLon)
                if (startNode < 0) { mainHandler.post { instructionView.text = "no nearby road" }; return@execute }
                val seq = ArrayList<Int>()
                val resolvedNames = ArrayList<String>(); seq.add(startNode)
                var pLat = curLat; var pLon = curLon
                for (raw in parts) {
                    val wp = geocodeStreet(roadsDb ?: db, raw, pLat, pLon)
                    if (wp == null) { mainHandler.post { instructionView.text = "not found: $raw" }; return@execute }
                    val n = nearestNodeInBbox(db, wp.first, wp.second)
                    mainHandler.post { instructionView.text = String.format(Locale.US, "wp %s -> %.4f,%.4f node=%d", raw, wp.first, wp.second, n) }
                    if (n < 0) { mainHandler.post { instructionView.text = "no node: $raw" }; return@execute }
                    resolvedNames.add(raw + "@" + String.format(Locale.US, "%.4f,%.4f", wp.first, wp.second))
                    seq.add(n); pLat = wp.first; pLon = wp.second
                }
                val full = ArrayList<Int>()
                for (i in 0 until seq.size - 1) {
                    val seg = computeRouteAStar(db, seq[i], seq[i + 1])
                    if (seg.isEmpty()) { mainHandler.post { instructionView.text = "no segment $i from node ${seq[i]} to ${seq[i+1]}" }; return@execute }
                    if (full.isNotEmpty()) full.removeAt(full.size - 1)
                    full.addAll(seg)
                }
                drawRoute(db, full)
            } catch (t: Throwable) { mainHandler.post { instructionView.text = "route err: ${t.message}" } }
        }
    }

    private fun drawRoute(db: SQLiteDatabase, path: List<Int>) {
        val nmap = HashMap<Int, Pair<Double, Double>>()
        db.rawQuery("SELECT id,lat,lon FROM nodes WHERE id IN (" + path.joinToString(",") + ")", null).use { c ->
            while (c.moveToNext()) nmap[c.getInt(0)] = c.getDouble(1) to c.getDouble(2)
        }
        routeNodes = path.toIntArray()
        routeLat = DoubleArray(path.size); routeLon = DoubleArray(path.size)
        routeNodeIdx = 0
        arrivedAnnounced = false
        lastTurnKey = ""
        lastTurnAtMs = 0L
        for (i in path.indices) { val (la, lo) = nmap[path[i]] ?: continue; routeLat[i] = la; routeLon[i] = lo }
        routeNodeIdx = 0; routeActive = true; arrivedAnnounced = false
        lastTurnKey = ""; lastTurnAtMs = 0L
        val lls = path.map { n -> val (la, lo) = nmap[n]!!; Point.fromLngLat(lo, la) }
        val line = LineString.fromLngLats(lls)
        mainHandler.post {
            try {
                routeSource?.setGeoJson(Feature.fromGeometry(line))
                instructionView.text = "ROUTE: ${path.size} nodes"
            } catch (t: Throwable) { instructionView.text = "draw err: ${t.message}" }
        }
    }

    private fun geocodeStreet(db: SQLiteDatabase, term: String, refLat: Double, refLon: Double): Pair<Double, Double>? {
        val srcDb = roadsDb ?: db
        val t = term.trim()
        if (t.isEmpty()) return null

        val like = "%${t.replace("'", "''")}%"
        var bestLat = 0.0; var bestLon = 0.0; var bestD = Double.MAX_VALUE; var found = false
        val cosRef = cos(Math.toRadians(refLat))

        // 1) Prefer exact name match; 2) name starting with term; 3) any substring
        val tiers = listOf(
            "SELECT lat1,lon1,lat2,lon2 FROM roads WHERE LOWER(name) = LOWER(?)",
            "SELECT lat1,lon1,lat2,lon2 FROM roads WHERE LOWER(name) LIKE LOWER(?)",
            "SELECT lat1,lon1,lat2,lon2 FROM roads WHERE LOWER(name) LIKE LOWER(?)"
        )

        for (i in tiers.indices) {
            val q = tiers[i]
            val arg = when (i) { 0 -> t; 1 -> "$t%"; else -> "%$t%" }
            found = false; bestD = Double.MAX_VALUE
            srcDb.rawQuery(q, arrayOf(arg)).use { c ->
                while (c.moveToNext()) {
                    val la1 = c.getDouble(0); val lo1 = c.getDouble(1)
                    val la2 = c.getDouble(2); val lo2 = c.getDouble(3)
                    val mla = (la1 + la2) / 2; val mlo = (lo1 + lo2) / 2
                    val dn = (mla - refLat) * 111320.0
                    val de = (mlo - refLon) * 111320.0 * cosRef
                    val d = dn*dn + de*de
                    if (d < bestD) { bestD = d; bestLat = mla; bestLon = mlo; found = true }
                }
            }
            if (found) break
        }
        return if (found) bestLat to bestLon else null
    }

    private fun nearestNodeInBbox(db: SQLiteDatabase, lat: Double, lon: Double): Int {
        val margin = 0.02
        var best = -1; var bestD = Double.MAX_VALUE
        db.rawQuery("SELECT id,lat,lon FROM nodes WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            arrayOf((lat - margin).toString(), (lat + margin).toString(), (lon - margin).toString(), (lon + margin).toString())).use { c ->
            while (c.moveToNext()) {
                val id = c.getInt(0); val la = c.getDouble(1); val lo = c.getDouble(2)
                val dn = (la - lat) * 111320.0; val de = (lo - lon) * 111320.0 * cos(Math.toRadians(lat))
                val d = dn * dn + de * de
                if (d < bestD) { bestD = d; best = id }
            }
        }
        return best
    }

    private fun computeRouteAStar(db: SQLiteDatabase, startNode: Int, endNode: Int): List<Int> {
        if (startNode == endNode) return listOf(startNode)

        fun nodeLatLon(id: Int): Pair<Double, Double>? {
            db.rawQuery("SELECT lat,lon FROM nodes WHERE id=?", arrayOf(id.toString())).use { c ->
                if (c.moveToNext()) return c.getDouble(0) to c.getDouble(1)
            }
            return null
        }
        fun neighbors(u: Int): List<Pair<Int, Double>> {
            val out = ArrayList<Pair<Int, Double>>()
            db.rawQuery("SELECT a,b,len_m,COALESCE(klass,'') FROM edges WHERE a=? OR b=?",
                arrayOf(u.toString(), u.toString())).use { c ->
                while (c.moveToNext()) {
                    val a = c.getInt(0); val b = c.getInt(1)
                    val v = if (a == u) b else a
                    val len = c.getDouble(2)
                    val klass = c.getString(3) ?: ""
                    val w = when (klass.lowercase()) {
                        "motorway","trunk","primary" -> 1.0
                        "secondary","tertiary" -> 1.1
                        "residential","unclassified" -> 1.5
                        "service","track","path" -> 1.6
                        "connector" -> 5.0
                        "snap" -> 1.6
                        else -> 1.4
                    }
                    out.add(v to len * w)
                }
            }
            return out
        }

        val endLL = nodeLatLon(endNode) ?: return emptyList()
        fun h(id: Int): Double {
            val ll = nodeLatLon(id) ?: return Double.MAX_VALUE
            return haversineM(ll.first, ll.second, endLL.first, endLL.second)
        }

        val g = HashMap<Int, Double>()
        val f = HashMap<Int, Double>()
        val came = HashMap<Int, Int>()
        val closed = HashSet<Int>()
        val open = PriorityQueue<Int>(compareBy { f[it] ?: Double.MAX_VALUE })

        g[startNode] = 0.0; f[startNode] = h(startNode); open.add(startNode)

        while (open.isNotEmpty()) {
            val u = open.poll()
            if (u == endNode) break
            if (!closed.add(u)) continue
            val gu = g[u] ?: continue
            for ((v, edgeCost) in neighbors(u)) {
                if (closed.contains(v)) continue
                val tentative = gu + edgeCost
                if (tentative < (g[v] ?: Double.MAX_VALUE)) {
                    came[v] = u
                    g[v] = tentative
                    f[v] = tentative + h(v)
                    open.add(v)
                }
            }
        }

        if (!came.containsKey(endNode)) return emptyList()
        val path = ArrayList<Int>()
        var c = endNode
        while (c != startNode) {
            path.add(c); c = came[c] ?: break
        }
        path.add(startNode); path.reverse()
        return path
    }

    private fun nodeLatOf(db: SQLiteDatabase, id: Int): Double {
        db.rawQuery("SELECT lat FROM nodes WHERE id=?", arrayOf(id.toString())).use { c -> if (c.moveToFirst()) return c.getDouble(0) }
        return 0.0
    }
    private fun nodeLonOf(db: SQLiteDatabase, id: Int): Double {
        db.rawQuery("SELECT lon FROM nodes WHERE id=?", arrayOf(id.toString())).use { c -> if (c.moveToFirst()) return c.getDouble(0) }
        return 0.0
    }

    private fun updateTurnCallouts(lat: Double, lon: Double) {
        if (!routeActive || routeNodes.isEmpty()) return
        var bestIdx = routeNodeIdx; var bestDist = Double.MAX_VALUE
        val start = max(0, routeNodeIdx - 2); val end = min(routeNodes.size - 1, routeNodeIdx + 15)
        for (i in start..end) {
            val d = haversineM(lat, lon, routeLat[i], routeLon[i])
            if (d < bestDist) { bestDist = d; bestIdx = i }
        }
        routeNodeIdx = bestIdx

        if (bestIdx >= routeNodes.size - 2) {
            if (!arrivedAnnounced) {
                arrivedAnnounced = true; routeActive = false
                mainHandler.post {
                    instructionView.text = "INSTRUCTION: arrived"
                    if (ttsReady) tts?.speak("You have arrived", TextToSpeech.QUEUE_FLUSH, null, "arrive")
                }
            }
            return
        }

        val b0 = bearingDeg(routeLat[bestIdx], routeLon[bestIdx], routeLat[bestIdx + 1], routeLon[bestIdx + 1])
        var turnIdx = -1; var turnKind = ""
        for (i in bestIdx + 1 until routeNodes.size - 1) {
            val br = bearingDeg(routeLat[i], routeLon[i], routeLat[i + 1], routeLon[i + 1])
            val diff = angleDiff(br, b0)
            if (abs(diff) > 30.0) {
                turnIdx = i
                turnKind = when {
                    abs(diff) < 45.0 -> if (diff > 0) "slight right" else "slight left"
                    abs(diff) < 135.0 -> if (diff > 0) "right" else "left"
                    else -> "U-turn"
                }
                break
            }
        }
        if (turnIdx == -1) return
        val distToTurn = haversineM(lat, lon, routeLat[turnIdx], routeLon[turnIdx])
        val key = "${turnIdx}_$turnKind"
        val now = System.currentTimeMillis()
        if (distToTurn < 25.0 && key != lastTurnKey) {
            lastTurnKey = key; lastTurnAtMs = now
            val msg = "$turnKind now"
            mainHandler.post {
                instructionView.text = "INSTRUCTION: $msg"
                if (ttsReady) tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "turn")
            }
        } else if (distToTurn in 25.0..220.0 && key != lastTurnKey && now - lastTurnAtMs > 6000) {
            lastTurnKey = key; lastTurnAtMs = now
            val msg = "In ${(distToTurn / 10).toInt() * 10} meters, $turnKind"
            mainHandler.post {
                instructionView.text = "INSTRUCTION: $msg"
                if (ttsReady) tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "turn")
            }
        }
    }

    private fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(Math.toRadians(lat2))
        val x = cos(Math.toRadians(lat1)) * sin(Math.toRadians(lat2)) -
                sin(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b + 540.0) % 360.0 - 180.0
        if (d > 180.0) d -= 360.0
        return d
    }

    private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val R = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return R * 2 * asin(sqrt(a))
    }

    private fun scheduleCrossStreetCheck(lat: Double, lon: Double, bearing: Double) {
        if (routeActive) return
        val now = System.currentTimeMillis()
        if (now - lastQueryTimeMs < 1500) return
        lastQueryTimeMs = now
        dbExecutor.execute {
            val db = roadsDb ?: return@execute
            try {
                val cosLat = cos(Math.toRadians(lat))
                val searchLat = 0.002; val searchLon = 0.002 / max(cosLat, 0.2)
                val cursor = db.rawQuery(
                    "SELECT name, lat1, lon1, lat2, lon2 FROM roads " +
                        "WHERE maxlat >= ? AND minlat <= ? AND maxlon >= ? AND minlon <= ? AND name IS NOT NULL",
                    arrayOf((lat - searchLat).toString(), (lat + searchLat).toString(),
                            (lon - searchLon).toString(), (lon + searchLon).toString())
                )
                var bestName: String? = null; var bestDist = Double.MAX_VALUE
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0)
                        val lat1 = c.getDouble(1); val lon1 = c.getDouble(2)
                        val lat2 = c.getDouble(3); val lon2 = c.getDouble(4)
                        val (dist, segBearing) = pointToSegmentDistance(lat, lon, lat1, lon1, lat2, lon2)
                        if (dist > 200.0) continue
                        var diff = abs((segBearing - bearing + 540.0) % 360.0 - 180.0)
                        if (diff > 180.0) diff = 360.0 - diff
                        val perp = abs(90.0 - min(diff, 180.0 - diff))
                        val score = dist + perp * 2.0
                        if (score < bestDist) { bestDist = score; bestName = name }
                    }
                }
                if (bestName != null) {
                    val speakNow = bestName != lastSpokenCross && System.currentTimeMillis() - lastSpokenTimeMs > 4000
                    mainHandler.post {
                        crossStreetView.text = "CROSS STREET: $bestName"
                        if (speakNow && ttsReady) {
                            tts?.speak("Approaching $bestName", TextToSpeech.QUEUE_ADD, null, "cross")
                            lastSpokenCross = bestName
                            lastSpokenTimeMs = System.currentTimeMillis()
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun pointToSegmentDistance(lat: Double, lon: Double, lat1: Double, lon1: Double, lat2: Double, lon2: Double): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians(lat))
        val ax = (lon1 - lon) * 111320.0 * cosLat; val ay = (lat1 - lat) * 111320.0
        val bx = (lon2 - lon) * 111320.0 * cosLat; val by = (lat2 - lat) * 111320.0
        val vx = bx - ax; val vy = by - ay
        val len2 = vx * vx + vy * vy
        val t = if (len2 < 1e-6) 0.0 else ((-ax * vx - ay * vy) / len2).coerceIn(0.0, 1.0)
        val px = ax + vx * t; val py = ay + vy * t
        val dist = hypot(px, py)
        val segBearing = (atan2(vx, vy) * 180.0 / PI + 360.0) % 360.0
        return dist to segBearing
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
        mapView.onDestroy()
        try { roadsDb?.close() } catch (_: Exception) {}
        try { graphDb?.close() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        try { glyphServer?.close() } catch (_: Exception) {}
        dbExecutor.shutdownNow()
        routeExecutor.shutdownNow()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}
