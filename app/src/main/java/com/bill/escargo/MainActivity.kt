package com.bill.escargo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.app.AlertDialog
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
import org.maplibre.android.maps.MapLibreMap.OnCameraMoveStartedListener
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
    private var routeEdit: EditText? = null
    private var mapLibreMap: MapLibreMap? = null
    private var locationSource: GeoJsonSource? = null
    private var routeSource: GeoJsonSource? = null
    private var firstFix = true
    private var followMode = true
    private var centerButton: TextView? = null
    private var glyphServer: ServerSocket? = null

    private val fusedClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val routeExecutor = Executors.newSingleThreadExecutor()

    private var roadsDb: SQLiteDatabase? = null
    private var graphDb: SQLiteDatabase? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // Graph in-memory arrays (loaded lazily on first route)
    private var graphLoaded = false
    private var nodeLat = DoubleArray(0)
    private var nodeLon = DoubleArray(0)
    private var adjStart = IntArray(0)
    private var adjEdge = IntArray(0)      // edge id
    private var adjTo = IntArray(0)       // neighbor node
    private var edgeName = Array(0) { "" }
    private var edgeLen = DoubleArray(0)

    // Current route
    private var routeNodes = IntArray(0)
    private var routeLat = DoubleArray(0)
    private var routeLon = DoubleArray(0)
    private var routeNodeIdx = 0          // nearest route node to current position
    private var routeActive = false
    private var lastTurnAnnouncedNode = -1
    private var lastTurnAnnouncedKind = ""
    private var lastTurnAnnouncedAtMs = 0L
    private var lastCalloutNode = -1
    private var arrivedAnnounced = false

    // Current GPS
    private var curLat = 42.86
    private var curLon = -71.49
    private var curHeadingDeg = 0.0
    private var curSpeedKmh = 0.0

    // Cross-street callouts (throttle)
    private var lastSpokenCross: String? = null
    private var lastSpokenTimeMs = 0L
    private var lastQueryTimeMs = 0L
    private val calloutHistory = mutableListOf<Triple<String, Double, Double>>()

    private lateinit var locationCallback: LocationCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                tts?.setSpeechRate(0.95f)
                ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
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
                    if (firstFix) {
                        builder.zoom(14.0)
                        firstFix = false
                    }
                    if (curSpeedKmh > 5.0) builder.bearing(hdg)
                    map.cameraPosition = builder.build()
                }

                statusView.text = String.format(
                    Locale.US,
                    "GPS: %.6f, %.6f\nSPD: %.1f km/h HDG: %.1f°\nDIST: %.0f m",
                    curLat, curLon, curSpeedKmh, hdg, 0.0
                )
            }
        }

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
            text = "Waiting for GPS..."
            textSize = 12f; setTextColor(Color.YELLOW)
            setPadding(16, 12, 16, 4)
        }
        overlay.addView(statusView)

        crossStreetView = TextView(this).apply {
            text = "CROSS STREET: --"
            textSize = 12f; setTextColor(Color.GREEN)
            setPadding(16, 4, 16, 4)
        }
        overlay.addView(crossStreetView)

        instructionView = TextView(this).apply {
            text = "INSTRUCTION: --"
            textSize = 14f; setTextColor(Color.WHITE)
            setPadding(16, 4, 16, 4)
        }
        overlay.addView(instructionView)

        diagView = TextView(this).apply {
            text = "GPS routing mode"
            textSize = 10f; setTextColor(Color.CYAN)
            setPadding(16, 0, 16, 12)
        }
        overlay.addView(diagView)


        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        routeEdit = EditText(this).apply {
            hint = "Route: Stearns, Cross, Amherst, Peasley"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            textSize = 13f
        }
        inputRow.addView(routeEdit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val goBtn = Button(this).apply {
            text = "GO"
            setOnClickListener {
                val q = routeEdit?.text?.toString() ?: ""
                if (q.isNotBlank()) startTextRoute(q)
            }
        }
        inputRow.addView(goBtn)
        overlay.addView(inputRow)

        val centerBtn = TextView(this).apply {
            text = "CENTER"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(180, 30, 120, 255))
            setPadding(24, 16, 24, 16)
            setOnClickListener {
                followMode = true
                text = "CENTER"
                firstFix = true // re-zoom to user
            }
        }
        centerButton = centerBtn
        centerBtn.setOnLongClickListener { openRouteDialog(); true }
        root.addView(centerBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
            bottomMargin = 80
            marginEnd = 24
        })

        root.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ))

        setContentView(root)
        diagView.text = "BUILD 1.1  children=" + root.childCount

        // Floating ROUTE button at top-right of the map
        val floatingRouteBtn = Button(this).apply {
            text = "ROUTE"
            textSize = 14f
            setBackgroundColor(android.graphics.Color.parseColor("#1E78FF"))
            setTextColor(android.graphics.Color.WHITE)
            setOnClickListener { openRouteDialog() }
        }
        val btnLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        btnLp.gravity = android.view.Gravity.TOP or android.view.Gravity.END
        btnLp.topMargin = 40
        btnLp.marginEnd = 24
        root.addView(floatingRouteBtn, btnLp)
        overlay.bringToFront()

                    gravity = android.view.Gravity.TOP or android.view.Gravity.END
            topMargin = 40
            marginEnd = 24
        })

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ), 1001)
        } else startAll()
    }

    private fun startAll() {
        openRoadsDb()
        startLocationUpdates()
        setupMap()
    }

    private fun openRoadsDb() {
        dbExecutor.execute {
            try {
                val f = File("/storage/emulated/0/osmdroid/roads.db")
                if (f.exists()) {
                    roadsDb = SQLiteDatabase.openDatabase(f.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                    mainHandler.post { diagView.text = "ROADS DB: ${f.length()} B" }
                }
            } catch (e: Exception) { mainHandler.post { diagView.text = "roads.db err: ${e.message}" } }

            try {
                val g = File("/storage/emulated/0/osmdroid/roads_graph.db")
                if (g.exists()) {
                    graphDb = SQLiteDatabase.openDatabase(g.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                }
            } catch (e: Exception) { mainHandler.post { diagView.text = "graph err: ${e.message}" } }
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
            { "id": "transportation", "type": "line", "source": "openmaptiles", "source-layer": "transportation", "paint": { "line-color": "#ffffff", "line-width": 3 } },
            { "id": "transportation_name", "type": "symbol", "source": "openmaptiles", "source-layer": "transportation_name",
              "layout": { "text-field": "{name}", "text-font": ["NotoSansRegular"],
                "text-size": ["interpolate", ["linear"], ["zoom"], 13, 10, 17, 14],
                "symbol-placement": "line", "text-max-angle": 30 },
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
            map.addOnCameraMoveStartedListener(OnCameraMoveStartedListener { reason ->
                if (reason == OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    followMode = false
                    mainHandler.post { centerButton?.text = "CENTER (free)" }
                }
            })
            map.addOnMapLongClickListener { latLng ->
                try {
                    startRoutingTo(latLng.latitude, latLng.longitude)
                } catch (t: Throwable) {
                    mainHandler.post { instructionView.text = "ROUTE error: ${t.message}" }
                }
                true
            }
            val styleBuilder: Style.Builder = Style.Builder().fromJson(styleJson)
            map.setStyle(styleBuilder, object : Style.OnStyleLoaded {
                override fun onStyleLoaded(style: Style) {
                    addUserArrow(style)
                    addRouteLayer(style)
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(42.86, -71.49)).zoom(14.0).build()

                    
                }
            })
        }
    }

    private fun addUserArrow(style: Style) {
        try {
            val source = GeoJsonSource("user-location", FeatureCollection.fromFeatures(emptyArray()))
            style.addSource(source); locationSource = source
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
            val routeLayer = LineLayer("route-line", "route-source").withProperties(
                PropertyFactory.lineColor(Color.parseColor("#1E78FF")),
                PropertyFactory.lineWidth(5f),
                PropertyFactory.lineCap("round"),
                PropertyFactory.lineJoin("round")
            )
            try { style.addLayerBelow(routeLayer, "transportation_name") }
            catch (_: Exception) { style.addLayer(routeLayer) }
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
                                    val bytes = try { assets.open("fonts/$rel").use { it.readBytes() } } catch (e: Exception) { null }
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

    // ---------- ROUTING ----------
    private fun startRoutingTo(destLat: Double, destLon: Double) {
        mainHandler.post { instructionView.text = "INSTRUCTION: routing..." }
        routeExecutor.execute {
            try {
                val db = graphDb ?: run {
                    mainHandler.post { instructionView.text = "INSTRUCTION: graph db missing" }
                    return@execute
                }

                val startNode = nearestNodeInBbox(db, curLat, curLon)
                val endNode = nearestNodeInBbox(db, destLat, destLon)
                if (startNode < 0 || endNode < 0) {
                    mainHandler.post { instructionView.text = "INSTRUCTION: no nearby road" }
                    return@execute
                }

                // Load local subgraph around both endpoints
                val margin = 0.15 // ~9 km
                val minLat = min(curLat, destLat) - margin
                val maxLat = max(curLat, destLat) + margin
                val minLon = min(curLon, destLon) - margin
                val maxLon = max(curLon, destLon) + margin

                val nodes = HashMap<Int, Pair<Double, Double>>()
                db.rawQuery("SELECT id, lat, lon FROM nodes WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
                    arrayOf(minLat.toString(), maxLat.toString(), minLon.toString(), maxLon.toString())).use { c ->
                    while (c.moveToNext()) {
                        nodes[c.getInt(0)] = c.getDouble(1) to c.getDouble(2)
                    }
                }

                val adj = HashMap<Int, MutableList<Pair<Int, Int>>>()
                val names = HashMap<Int, String>()
                val oneWays = HashMap<Int, Int>()
                val lens = HashMap<Int, Double>()

                db.rawQuery("SELECT id, a, b, name, len_m, COALESCE(klass, ''), COALESCE(oneway,0) FROM edges", null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getInt(0)
                        val a = c.getInt(1); val b = c.getInt(2)
                        if (!nodes.containsKey(a) || !nodes.containsKey(b)) continue
                        names[id] = c.getString(3) ?: ""
                        val len = c.getDouble(4)
                        val klass = c.getString(5) ?: ""
                        val ow = c.getInt(6)
                        val classW = when (klass.lowercase()) {
                            "motorway", "trunk", "primary" -> 1.0
                            "secondary", "tertiary" -> 1.1
                            "residential", "unclassified" -> 1.25
                            "service", "track", "path" -> 1.6
                            else -> 1.3
                        }
                        lens[id] = len * classW
                        oneWays[id] = ow
                        adj.getOrPut(a) { mutableListOf() }.add(b to id)
                        adj.getOrPut(b) { mutableListOf() }.add(a to id)
                    }
                }

                // A*
                val gScore = HashMap<Int, Double>()
                val prevBear = HashMap<Int, Double>()
                val fScore = HashMap<Int, Double>()
                val came = HashMap<Int, Int>()
                val closed = HashSet<Int>()

                fun h(n: Int): Double {
                    val (nlat, nlon) = nodes[n] ?: return Double.MAX_VALUE
                    val (glat, glon) = nodes[endNode] ?: return 0.0
                    return haversineM(nlat, nlon, glat, glon)
                }

                val open = PriorityQueue<Int>(compareBy { fScore[it] ?: Double.MAX_VALUE })
                gScore[startNode] = 0.0
                fScore[startNode] = h(startNode)
                open.add(startNode)

                while (open.isNotEmpty()) {
                    val u = open.poll()
                    if (u == endNode) break
                    if (closed.contains(u)) continue
                    closed.add(u)

                    adj[u]?.forEach { (v, eid) ->
                        if (closed.contains(v)) return@forEach
                        val ow = oneWays[eid] ?: 0
                        if (ow == 1 && u > v) return@forEach
                        if (ow == -1 && u < v) return@forEach
                        val (ula, ulo) = nodes[u] ?: return@forEach
                        val (vla, vlo) = nodes[v] ?: return@forEach
                        val br = bearingDeg(ula, ulo, vla, vlo)
                        val prev = prevBear[u]
                        val turnPenalty = if (prev == null) 0.0 else {
                            val a = abs(angleDiff(br, prev))
                            when {
                                a < 20.0 -> 0.0
                                a < 60.0 -> 15.0
                                a < 140.0 -> 40.0
                                else -> 200.0
                            }
                        }
                        val tentative = (gScore[u] ?: Double.MAX_VALUE) + (lens[eid] ?: 0.0) + turnPenalty
                        if (tentative < (gScore[v] ?: Double.MAX_VALUE)) {
                            came[v] = u
                            prevBear[v] = br
                            gScore[v] = tentative
                            fScore[v] = tentative + h(v)
                            open.add(v)
                        }
                    }
                }

                if (!came.containsKey(endNode)) {
                    mainHandler.post { instructionView.text = "INSTRUCTION: no route" }
                    return@execute
                }

                val path = ArrayList<Int>()
                var c = endNode
                while (c != startNode) {
                    path.add(c)
                    c = came[c] ?: break
                }
                path.add(startNode)
                path.reverse()

                routeNodes = path.toIntArray()
                routeLat = DoubleArray(path.size)
                routeLon = DoubleArray(path.size)
                for (i in path.indices) {
                    val (la, lo) = nodes[path[i]]!!
                    routeLat[i] = la
                    routeLon[i] = lo
                }
                routeNodeIdx = 0
                routeActive = true
                arrivedAnnounced = false
                lastTurnAnnouncedNode = -1
                lastTurnAnnouncedKind = ""

                val lls = path.map { n ->
                    val (la, lo) = nodes[n]!!
                    Point.fromLngLat(lo, la)
                }
                val line = LineString.fromLngLats(lls)
                mainHandler.post {
                    try {
                        routeSource?.setGeoJson(Feature.fromGeometry(line))
                        instructionView.text = "ROUTE: ${path.size} nodes"
                    } catch (t: Throwable) {
                        instructionView.text = "ROUTE err: ${t.message}"
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post { instructionView.text = "ROUTE error: ${t.message}" }
            }
        }
    }

    private fun nearestNodeInBbox(db: SQLiteDatabase, lat: Double, lon: Double): Int {
        val margin = 0.02
        var best = -1
        var bestD = Double.MAX_VALUE
        db.rawQuery("SELECT id, lat, lon FROM nodes WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            arrayOf((lat-margin).toString(), (lat+margin).toString(), (lon-margin).toString(), (lon+margin).toString())).use { c ->
            while (c.moveToNext()) {
                val id = c.getInt(0)
                val dlat = c.getDouble(1); val dlon = c.getDouble(2)
                val dn = (dlat - lat) * 111320.0
                val de = (dlon - lon) * 111320.0 * cos(Math.toRadians(lat))
                val d = dn*dn + de*de
                if (d < bestD) { bestD = d; best = id }
            }
        }
        return best
    }

    private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val R = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat/2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon/2).pow(2)
        return R * 2 * asin(sqrt(a))
    }

    // ---------- TURN CALLOUTS ----------
    private fun updateTurnCallouts(lat: Double, lon: Double) {
        if (!routeActive || routeNodes.isEmpty()) return

        var bestIdx = routeNodeIdx
        var bestDist = Double.MAX_VALUE
        val start = max(0, routeNodeIdx - 2)
        val end = min(routeNodes.size - 1, routeNodeIdx + 15)
        for (i in start..end) {
            val d = haversineM(lat, lon, routeLat[i], routeLon[i])
            if (d < bestDist) { bestDist = d; bestIdx = i }
        }
        routeNodeIdx = bestIdx

        if (bestIdx >= routeNodes.size - 2) {
            if (!arrivedAnnounced) {
                arrivedAnnounced = true
                mainHandler.post {
                    instructionView.text = "INSTRUCTION: arrived"
                    if (ttsReady) tts?.speak("You have arrived", TextToSpeech.QUEUE_FLUSH, null, "arrive")
                }
            }
            routeActive = false
            return
        }

        val nextIdx = bestIdx + 1
        if (nextIdx >= routeNodes.size) return

        val b0 = bearingDeg(routeLat[bestIdx], routeLon[bestIdx], routeLat[nextIdx], routeLon[nextIdx])

        var turnIdx = -1
        var turnKind = ""
        for (i in nextIdx until routeNodes.size - 1) {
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
        val turnStreet = routeStreetName(turnIdx)
        val key = "${turnIdx}_${turnKind}"
        val now = System.currentTimeMillis()

        if (distToTurn < 25.0 && key != lastTurnAnnouncedKind) {
            lastTurnAnnouncedNode = turnIdx
            lastTurnAnnouncedKind = key
            lastTurnAnnouncedAtMs = now
            val msg = "$turnKind now onto $turnStreet"
            mainHandler.post {
                instructionView.text = "INSTRUCTION: $msg"
                if (ttsReady) tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "turn")
            }
        } else if (distToTurn in 25.0..220.0 && key != lastTurnAnnouncedKind && now - lastTurnAnnouncedAtMs > 6000) {
            lastTurnAnnouncedNode = turnIdx
            lastTurnAnnouncedKind = key
            lastTurnAnnouncedAtMs = now
            val msg = "In ${(distToTurn / 10).toInt() * 10} meters, $turnKind onto $turnStreet"
            mainHandler.post {
                instructionView.text = "INSTRUCTION: $msg"
                if (ttsReady) tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "turn")
            }
        }
    }

    private fun routeStreetName(idx: Int): String {
        return try {
            val db = graphDb ?: return "the next street"
            if (idx + 1 >= routeNodes.size) return "your destination"
            val a = routeNodes[idx]; val b = routeNodes[idx + 1]
            db.rawQuery("SELECT name FROM edges WHERE (a=? AND b=?) OR (a=? AND b=?) LIMIT 1",
                arrayOf(a.toString(), b.toString(), b.toString(), a.toString())).use { c ->
                if (c.moveToFirst()) c.getString(0) ?: "the next street" else "the next street"
            }
        } catch (_: Throwable) { "the next street" }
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

    // ---------- CROSS STREET CALLOUTS (suppressed while routing) ----------
    private fun scheduleCrossStreetCheck(lat: Double, lon: Double, bearing: Double) {
        if (routeActive) return
        val now = System.currentTimeMillis()
        if (now - lastQueryTimeMs < 1500) return
        lastQueryTimeMs = now

        dbExecutor.execute {
            val db = roadsDb ?: return@execute
            try {
                val cosLat = cos(Math.toRadians(lat))
                val searchLat = 0.002
                val searchLon = 0.002 / max(cosLat, 0.2)
                val cursor = db.rawQuery(
                    "SELECT name, lat1, lon1, lat2, lon2 FROM roads " +
                        "WHERE maxlat >= ? AND minlat <= ? AND maxlon >= ? AND minlon <= ? AND name IS NOT NULL",
                    arrayOf(
                        (lat - searchLat).toString(), (lat + searchLat).toString(),
                        (lon - searchLon).toString(), (lon + searchLon).toString()
                    )
                )

                var bestName: String? = null
                var bestDist = Double.MAX_VALUE
                val hRad = Math.toRadians(bearing)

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
                            calloutHistory.add(Triple(bestName, lat, lon))
                            if (calloutHistory.size > 20) calloutHistory.removeAt(0)
                            calloutHistory.add(Triple(bestName, lat, lon))
                            if (calloutHistory.size > 20) calloutHistory.removeAt(0)
                            calloutHistory.add(Triple(bestName, lat, lon))
                            if (calloutHistory.size > 20) calloutHistory.removeAt(0)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun pointToSegmentDistance(lat: Double, lon: Double, lat1: Double, lon1: Double, lat2: Double, lon2: Double): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians(lat))
        val ax = (lon1 - lon) * 111320.0 * cosLat
        val ay = (lat1 - lat) * 111320.0
        val bx = (lon2 - lon) * 111320.0 * cosLat
        val by = (lat2 - lat) * 111320.0
        val vx = bx - ax; val vy = by - ay
        val len2 = vx * vx + vy * vy
        val t = if (len2 < 1e-6) 0.0 else ((-ax * vx - ay * vy) / len2).coerceIn(0.0, 1.0)
        val px = ax + vx * t; val py = ay + vy * t
        val dist = hypot(px, py)
        val segBearing = (atan2(vx, vy) * 180.0 / PI + 360.0) % 360.0
        return dist to segBearing
    }

    private fun startTextRoute(query: String) {
        val parts = query.split(",", ";", "->", "\\s+via\\s+".toRegex(RegexOption.IGNORE_CASE))
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) { instructionView.text = "route: empty"; return }

        routeExecutor.execute {
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graph missing" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, curLat, curLon)
                if (startNode < 0) { mainHandler.post { instructionView.text = "no nearby road" }; return@execute }

                val seq = ArrayList<Int>()
                seq.add(startNode)
                var prevLat = curLat; var prevLon = curLon

                for (raw in parts) {
                    val term = raw.replace(Regex("^\\d+\\s+"), "").trim()
                    val wp = geocodeStreet(db, term, prevLat, prevLon)
                    if (wp == null) { mainHandler.post { instructionView.text = "not found: $term" }; return@execute }
                    val n = nearestNodeInBbox(db, wp.first, wp.second)
                    if (n < 0) { mainHandler.post { instructionView.text = "no node for $term" }; return@execute }
                    seq.add(n)
                    prevLat = wp.first; prevLon = wp.second
                }

                val full = ArrayList<Int>()
                for (i in 0 until seq.size - 1) {
                    val seg = computeRouteAStar(db, seq[i], seq[i + 1])
                    if (seg.isEmpty()) { mainHandler.post { instructionView.text = "no route: ${parts[i]}" }; return@execute }
                    if (full.isNotEmpty()) full.removeAt(full.size - 1)
                    full.addAll(seg)
                }

                // store coords & draw
                val nodes = HashMap<Int, Pair<Double, Double>>()
                db.rawQuery("SELECT id, lat, lon FROM nodes WHERE id IN (" + full.joinToString(",") + ")", null).use { c ->
                    while (c.moveToNext()) nodes[c.getInt(0)] = c.getDouble(1) to c.getDouble(2)
                }
                routeNodes = full.toIntArray()
                routeLat = DoubleArray(full.size); routeLon = DoubleArray(full.size)
                for (i in full.indices) {
                    val (la, lo) = nodes[full[i]] ?: continue
                    routeLat[i] = la; routeLon[i] = lo
                }
                routeNodeIdx = 0; routeActive = true; arrivedAnnounced = false
                lastTurnAnnouncedNode = -1; lastTurnAnnouncedKind = ""

                val lls = full.map { n ->
                    val (la, lo) = nodes[n]!!
                    Point.fromLngLat(lo, la)
                }
                val line = LineString.fromLngLats(lls)
                mainHandler.post {
                    try {
                        routeSource?.setGeoJson(Feature.fromGeometry(line))
                        instructionView.text = "ROUTE: ${full.size} nodes"
                    } catch (t: Throwable) {
                        instructionView.text = "draw err: ${t.message}"
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post { instructionView.text = "route err: ${t.message}" }
            }
        }
    }

    private fun geocodeStreet(db: SQLiteDatabase, term: String, refLat: Double, refLon: Double): Pair<Double, Double>? {
        val like = "%${term.replace("'", "''")}%"
        var bestLat = 0.0; var bestLon = 0.0; var bestD = Double.MAX_VALUE; var found = false
        db.rawQuery("SELECT lat1,lon1,lat2,lon2 FROM roads WHERE name LIKE ? LIMIT 200", arrayOf(like)).use { c ->
            while (c.moveToNext()) {
                val la1 = c.getDouble(0); val lo1 = c.getDouble(1)
                val la2 = c.getDouble(2); val lo2 = c.getDouble(3)
                val mla = (la1 + la2) / 2; val mlo = (lo1 + lo2) / 2
                val dn = (mla - refLat) * 111320.0
                val de = (mlo - refLon) * 111320.0 * cos(Math.toRadians(refLat))
                val d = dn*dn + de*de
                if (d < bestD) { bestD = d; bestLat = mla; bestLon = mlo; found = true }
            }
        }
        return if (found) bestLat to bestLon else null
    }

    private fun computeRouteAStar(db: SQLiteDatabase, startNode: Int, endNode: Int): List<Int> {
        if (startNode == endNode) return listOf(startNode)
        // Load nodes in bbox
        val sLat = nodeLatOf(db, startNode); val sLon = nodeLonOf(db, startNode)
        val eLat = nodeLatOf(db, endNode); val eLon = nodeLonOf(db, endNode)
        val margin = 0.15
        val minLat = min(sLat, eLat) - margin; val maxLat = max(sLat, eLat) + margin
        val minLon = min(sLon, eLon) - margin; val maxLon = max(sLon, eLon) + margin
        val nodes = HashMap<Int, Pair<Double, Double>>()
        db.rawQuery("SELECT id,lat,lon FROM nodes WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            arrayOf(minLat.toString(), maxLat.toString(), minLon.toString(), maxLon.toString())).use { c ->
            while (c.moveToNext()) nodes[c.getInt(0)] = c.getDouble(1) to c.getDouble(2)
        }
        if (!nodes.containsKey(startNode) || !nodes.containsKey(endNode)) return emptyList()
        val adj = HashMap<Int, MutableList<Pair<Int, Int>>>()
        val lens = HashMap<Int, Double>()
        val oneWays = HashMap<Int, Int>()
        db.rawQuery("SELECT id,a,b,len_m,COALESCE(klass,''),COALESCE(oneway,0) FROM edges", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getInt(0); val a = c.getInt(1); val b = c.getInt(2)
                if (!nodes.containsKey(a) || !nodes.containsKey(b)) continue
                val len = c.getDouble(3); val klass = c.getString(4) ?: ""; val ow = c.getInt(5)
                val classW = when (klass.lowercase()) {
                    "motorway","trunk","primary" -> 1.0
                    "secondary","tertiary" -> 1.1
                    "residential","unclassified" -> 1.25
                    "service","track","path" -> 1.6
                    else -> 1.3
                }
                lens[id] = len * classW
                oneWays[id] = ow
                adj.getOrPut(a){ mutableListOf() }.add(b to id)
                adj.getOrPut(b){ mutableListOf() }.add(a to id)
            }
        }
        val g = HashMap<Int, Double>(); val f = HashMap<Int, Double>(); val came = HashMap<Int, Int>()
        val prevBear = HashMap<Int, Double>(); val closed = HashSet<Int>()
        fun h(n: Int): Double {
            val (la, lo) = nodes[n] ?: return Double.MAX_VALUE
            val (ela, elo) = nodes[endNode] ?: return 0.0
            return haversineM(la, lo, ela, elo)
        }
        val open = PriorityQueue<Int>(compareBy { f[it] ?: Double.MAX_VALUE })
        g[startNode] = 0.0; f[startNode] = h(startNode); open.add(startNode)
        while (open.isNotEmpty()) {
            val u = open.poll()
            if (u == endNode) break
            if (closed.contains(u)) continue
            closed.add(u)
            adj[u]?.forEach { (v, eid) ->
                if (closed.contains(v)) return@forEach
                val ow = oneWays[eid] ?: 0
                if (ow == 1 && u > v) return@forEach
                if (ow == -1 && u < v) return@forEach
                val (ula, ulo) = nodes[u] ?: return@forEach
                val (vla, vlo) = nodes[v] ?: return@forEach
                val br = bearingDeg(ula, ulo, vla, vlo)
                val prev = prevBear[u]
                val turnPenalty = if (prev == null) 0.0 else {
                    val a = abs(angleDiff(br, prev))
                    when { a < 20.0 -> 0.0; a < 60.0 -> 15.0; a < 140.0 -> 40.0; else -> 200.0 }
                }
                val tentative = (g[u] ?: Double.MAX_VALUE) + (lens[eid] ?: 0.0) + turnPenalty
                if (tentative < (g[v] ?: Double.MAX_VALUE)) {
                    came[v] = u; prevBear[v] = br; g[v] = tentative
                    f[v] = tentative + h(v); open.add(v)
                }
            }
        }
        if (!came.containsKey(endNode)) return emptyList()
        val path = ArrayList<Int>()
        var c = endNode
        while (c != startNode) { path.add(c); c = came[c] ?: break }
        path.add(startNode); path.reverse()
        return path
    }

    private fun nodeLatOf(db: SQLiteDatabase, id: Int): Double {
        db.rawQuery("SELECT lat FROM nodes WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return c.getDouble(0)
        }
        return 0.0
    }
    private fun nodeLonOf(db: SQLiteDatabase, id: Int): Double {
        db.rawQuery("SELECT lon FROM nodes WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return c.getDouble(0)
        }
        return 0.0
    }

    private fun openRouteDialog() {
        val input = EditText(this).apply {
            hint = "e.g. Stearns, Cross, Amherst, Peasley"
            setSingleLine(false)
            textSize = 14f
        }

        val recent = calloutHistory.takeLast(5).map { it.first }.distinct()
        val builder = AlertDialog.Builder(this)
            .setTitle("Route via waypoints")
            .setMessage(if (recent.isNotEmpty()) "Recent: " + recent.joinToString(", ") else "")
            .setView(input)
            .setPositiveButton("GO") { _, _ ->
                val q = input.text.toString()
                if (q.isNotBlank()) startTextRoute(q)
            }
            .setNegativeButton("Cancel", null)

        if (recent.isNotEmpty()) {
            builder.setNeutralButton("Use recent") { _, _ ->
                input.setText(recent.joinToString(", "))
            }
        }
        builder.show()
    }

    private fun startTextRoute(query: String) {
        val parts = query.split(",", ";", "->", Regex("\\s+via\\s+", RegexOption.IGNORE_CASE))
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) { instructionView.text = "route: empty"; return }

        routeExecutor.execute {
            val db = graphDb ?: run { mainHandler.post { instructionView.text = "graph missing" }; return@execute }
            try {
                val startNode = nearestNodeInBbox(db, curLat, curLon)
                if (startNode < 0) { mainHandler.post { instructionView.text = "no nearby road" }; return@execute }

                val seq = ArrayList<Int>()
                seq.add(startNode)
                var prevLat = curLat; var prevLon = curLon
                val resolved = ArrayList<String>()

                for (raw in parts) {
                    // Try callout history first (exact name match, case-insensitive)
                    val hist = calloutHistory.lastOrNull { it.first.equals(raw, ignoreCase = true) }
                    val wp: Pair<Double, Double>?
                    if (hist != null) {
                        wp = hist.second to hist.third
                    } else {
                        wp = geocodeStreet(db, raw.replace(Regex("^\\d+\\s+"), "").trim(), prevLat, prevLon)
                    }
                    if (wp == null) { mainHandler.post { instructionView.text = "not found: $raw" }; return@execute }
                    val n = nearestNodeInBbox(db, wp.first, wp.second)
                    if (n < 0) { mainHandler.post { instructionView.text = "no node: $raw" }; return@execute }
                    seq.add(n); resolved.add(raw)
                    prevLat = wp.first; prevLon = wp.second
                }

                val full = ArrayList<Int>()
                for (i in 0 until seq.size - 1) {
                    val seg = computeRouteAStar(db, seq[i], seq[i + 1])
                    if (seg.isEmpty()) { mainHandler.post { instructionView.text = "no segment ${resolved.getOrNull(i) ?: i}" }; return@execute }
                    if (full.isNotEmpty()) full.removeAt(full.size - 1)
                    full.addAll(seg)
                }

                val nodesMap = HashMap<Int, Pair<Double, Double>>()
                val idList = full.joinToString(",")
                db.rawQuery("SELECT id, lat, lon FROM nodes WHERE id IN ($idList)", null).use { c ->
                    while (c.moveToNext()) nodesMap[c.getInt(0)] = c.getDouble(1) to c.getDouble(2)
                }

                routeNodes = full.toIntArray()
                routeLat = DoubleArray(full.size); routeLon = DoubleArray(full.size)
                for (i in full.indices) {
                    val (la, lo) = nodesMap[full[i]] ?: continue
                    routeLat[i] = la; routeLon[i] = lo
                }
                routeNodeIdx = 0; routeActive = true; arrivedAnnounced = false
                lastTurnAnnouncedNode = -1; lastTurnAnnouncedKind = ""

                val lls = full.map { n -> val (la, lo) = nodesMap[n]!!; Point.fromLngLat(lo, la) }
                val line = LineString.fromLngLats(lls)
                mainHandler.post {
                    try {
                        routeSource?.setGeoJson(Feature.fromGeometry(line))
                        instructionView.text = "ROUTE: ${full.size} nodes via ${resolved.joinToString(" > ")}"
                    } catch (t: Throwable) { instructionView.text = "draw err: ${t.message}" }
                }
            } catch (t: Throwable) {
                mainHandler.post { instructionView.text = "route err: ${t.message}" }
            }
        }
    }

    private fun geocodeStreet(db: SQLiteDatabase, term: String, refLat: Double, refLon: Double): Pair<Double, Double>? {
        val like = "%${term.replace("'", "''")}%"
        var bestLat = 0.0; var bestLon = 0.0; var bestD = Double.MAX_VALUE; var found = false
        db.rawQuery("SELECT lat1,lon1,lat2,lon2 FROM roads WHERE name LIKE ? LIMIT 200", arrayOf(like)).use { c ->
            while (c.moveToNext()) {
                val la1 = c.getDouble(0); val lo1 = c.getDouble(1)
                val la2 = c.getDouble(2); val lo2 = c.getDouble(3)
                val mla = (la1 + la2) / 2; val mlo = (lo1 + lo2) / 2
                val dn = (mla - refLat) * 111320.0
                val de = (mlo - refLon) * 111320.0 * cos(Math.toRadians(refLat))
                val d = dn*dn + de*de
                if (d < bestD) { bestD = d; bestLat = mla; bestLon = mlo; found = true }
            }
        }
        return if (found) bestLat to bestLon else null
    }

    private fun computeRouteAStar(db: SQLiteDatabase, startNode: Int, endNode: Int): List<Int> {
        if (startNode == endNode) return listOf(startNode)
        val sLat = nodeLatOf(db, startNode); val sLon = nodeLonOf(db, startNode)
        val eLat = nodeLatOf(db, endNode); val eLon = nodeLonOf(db, endNode)
        val margin = 0.15
        val minLat = min(sLat, eLat) - margin; val maxLat = max(sLat, eLat) + margin
        val minLon = min(sLon, eLon) - margin; val maxLon = max(sLon, eLon) + margin

        val nodes = HashMap<Int, Pair<Double, Double>>()
        db.rawQuery("SELECT id,lat,lon FROM nodes WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            arrayOf(minLat.toString(), maxLat.toString(), minLon.toString(), maxLon.toString())).use { c ->
            while (c.moveToNext()) nodes[c.getInt(0)] = c.getDouble(1) to c.getDouble(2)
        }
        if (!nodes.containsKey(startNode) || !nodes.containsKey(endNode)) return emptyList()

        val adj = HashMap<Int, MutableList<Pair<Int, Int>>>()
        val lens = HashMap<Int, Double>(); val oneWays = HashMap<Int, Int>()
        db.rawQuery("SELECT id,a,b,len_m,COALESCE(klass,''),COALESCE(oneway,0) FROM edges", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getInt(0); val a = c.getInt(1); val b = c.getInt(2)
                if (!nodes.containsKey(a) || !nodes.containsKey(b)) continue
                val len = c.getDouble(3); val klass = c.getString(4) ?: ""; val ow = c.getInt(5)
                val w = when (klass.lowercase()) {
                    "motorway","trunk","primary" -> 1.0
                    "secondary","tertiary" -> 1.1
                    "residential","unclassified" -> 1.25
                    "service","track","path" -> 1.6
                    else -> 1.3
                }
                lens[id] = len * w; oneWays[id] = ow
                adj.getOrPut(a){ mutableListOf() }.add(b to id)
                adj.getOrPut(b){ mutableListOf() }.add(a to id)
            }
        }

        val g = HashMap<Int, Double>(); val f = HashMap<Int, Double>(); val came = HashMap<Int, Int>()
        val prevBear = HashMap<Int, Double>(); val closed = HashSet<Int>()
        fun h(n: Int): Double {
            val (la, lo) = nodes[n] ?: return Double.MAX_VALUE
            val (ela, elo) = nodes[endNode] ?: return 0.0
            return haversineM(la, lo, ela, elo)
        }
        val open = PriorityQueue<Int>(compareBy { f[it] ?: Double.MAX_VALUE })
        g[startNode] = 0.0; f[startNode] = h(startNode); open.add(startNode)

        while (open.isNotEmpty()) {
            val u = open.poll()
            if (u == endNode) break
            if (closed.contains(u)) continue
            closed.add(u)
            adj[u]?.forEach { (v, eid) ->
                if (closed.contains(v)) return@forEach
                val ow = oneWays[eid] ?: 0
                if (ow == 1 && u > v) return@forEach
                if (ow == -1 && u < v) return@forEach
                val (ula, ulo) = nodes[u] ?: return@forEach
                val (vla, vlo) = nodes[v] ?: return@forEach
                val br = bearingDeg(ula, ulo, vla, vlo)
                val prev = prevBear[u]
                val turnPenalty = if (prev == null) 0.0 else {
                    val a = abs(angleDiff(br, prev))
                    when { a < 20.0 -> 0.0; a < 60.0 -> 15.0; a < 140.0 -> 40.0; else -> 200.0 }
                }
                val tentative = (g[u] ?: Double.MAX_VALUE) + (lens[eid] ?: 0.0) + turnPenalty
                if (tentative < (g[v] ?: Double.MAX_VALUE)) {
                    came[v] = u; prevBear[v] = br; g[v] = tentative
                    f[v] = tentative + h(v); open.add(v)
                }
            }
        }
        if (!came.containsKey(endNode)) return emptyList()
        val path = ArrayList<Int>()
        var c = endNode
        while (c != startNode) { path.add(c); c = came[c] ?: break }
        path.add(startNode); path.reverse()
        return path
    }

    private fun nodeLatOf(db: SQLiteDatabase, id: Int): Double {
        db.rawQuery("SELECT lat FROM nodes WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return c.getDouble(0)
        }
        return 0.0
    }
    private fun nodeLonOf(db: SQLiteDatabase, id: Int): Double {
        db.rawQuery("SELECT lon FROM nodes WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) return c.getDouble(0)
        }
        return 0.0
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
