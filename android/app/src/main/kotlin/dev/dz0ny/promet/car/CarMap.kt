package dev.dz0ny.promet.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import android.view.Surface
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/** A pin on the car map; the opening view fits the [near] ones. */
data class CarPin(val item: CarItem, val near: Boolean = false)

/**
 * The map behind the car screen, drawn by the app on the host's surface:
 * the phone map's default tiles (Esri imagery with its road and place-name
 * layers; keep in sync with `BaseMap.satellite` in base_tile_layer.dart),
 * the pins and the car's position. The host sends drags and pinches here.
 */
class CarMap(
    context: Context,
    private val onPinClick: (CarItem) -> Unit,
    /** The view moved and has settled (main thread). */
    private val onViewChange: () -> Unit,
) : SurfaceCallback {
    private class Layer(val id: String, val url: String, val opaque: Boolean)

    private val layers = listOf(
        Layer("img", "$ESRI/World_Imagery/MapServer/tile/%d/%d/%d", true),
        Layer("road", "$ESRI/Reference/World_Transportation/MapServer/tile/%d/%d/%d", false),
        Layer("name", "$ESRI/Reference/World_Boundaries_and_Places/MapServer/tile/%d/%d/%d", false),
    )

    private val lock = Any()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val viewChanged = Runnable { onViewChange() }
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 160
    private var visible = Rect()

    // The view: what is under the middle of the visible area.
    private var lat = 46.12
    private var lon = 14.82
    private var zoom = 8.0

    /** Until the driver moves the map, it frames the car and the near pins. */
    private var following = true
    private var here: Pair<Double, Double>? = null
    private var pins: List<CarPin> = emptyList()
    private var selected: String? = null
    private var picture: Bitmap? = null
    private var pictureNote: String? = null

    private val draw = Executors.newSingleThreadExecutor()
    private val fetch = Executors.newFixedThreadPool(4)
    private val drawQueued = AtomicBoolean()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** Tiles on screen at the last draw: a fetch for any other is dropped. */
    @Volatile
    private var wanted: Set<String> = emptySet()

    private val memory = object : LruCache<String, Bitmap>(48 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    // In the app's cache directory: the system clears it when space is short.
    private val disk = File(context.cacheDir, "car_tiles")

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
    }
    private val credit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.RIGHT
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    // --- What the screen tells the map ---

    /** The car's position; the view follows it until the driver drags the map. */
    fun setLocation(newLat: Double, newLon: Double) {
        synchronized(lock) {
            here = newLat to newLon
            frame()
        }
        requestDraw()
    }

    fun setPins(newPins: List<CarPin>) {
        synchronized(lock) {
            pins = newPins
            frame()
        }
        requestDraw()
    }

    /** Marks the pin of the item with [id] (null: none). */
    fun select(id: String?) {
        synchronized(lock) { selected = id }
        requestDraw()
    }

    /**
     * A camera's picture over the map, or [note] in its place while it loads
     * (both null: nothing). The host's panel can't show a picture this size.
     */
    fun showPicture(bitmap: Bitmap?, note: String? = null) {
        synchronized(lock) {
            picture = bitmap
            pictureNote = note
        }
        requestDraw()
    }

    /**
     * Whether a place is on the map on screen. The whole surface counts: the
     * host's "visible area" also leaves out the strips beside its buttons.
     */
    fun inView(placeLat: Double, placeLon: Double): Boolean = synchronized(lock) {
        val world = worldPixels()
        val (ax, ay) = anchor()
        val x = ax + (lonToX(placeLon) - lonToX(lon)) * world
        val y = ay + (latToY(placeLat) - latToY(lat)) * world
        x >= 0 && x <= width && y >= 0 && y <= height
    }

    /** Tells the screen once the view has stopped moving. */
    private fun viewMoved() {
        main.removeCallbacks(viewChanged)
        main.postDelayed(viewChanged, SETTLE_MS)
    }

    fun zoomBy(steps: Double) {
        synchronized(lock) {
            following = false
            zoom = (zoom + steps).coerceIn(MIN_ZOOM, MAX_ZOOM)
        }
        viewMoved()
        requestDraw()
    }

    /** Back to the car and the near pins. */
    fun recenter() {
        synchronized(lock) {
            following = true
            frame()
        }
        requestDraw()
    }

    /** While [following]: fits the car and the near pins in the visible area. */
    private fun frame() {
        if (!following) return
        val before = Triple(lat, lon, zoom)
        val points = listOfNotNull(here) +
            pins.filter { it.near }.map { it.item.lat to it.item.lon }
        if (points.isEmpty()) return
        val xs = points.map { lonToX(it.second) }
        val ys = points.map { latToY(it.first) }
        lon = xToLon((xs.min() + xs.max()) / 2)
        lat = yToLat((ys.min() + ys.max()) / 2)
        val w = (if (visible.isEmpty) width else visible.width()).coerceAtLeast(1)
        val h = (if (visible.isEmpty) height else visible.height()).coerceAtLeast(1)
        // Room around the outermost pins.
        val spanX = (xs.max() - xs.min()) / (w * FRAME_FILL)
        val spanY = (ys.max() - ys.min()) / (h * FRAME_FILL)
        val span = maxOf(spanX, spanY)
        zoom = if (span <= 0.0) {
            FRAME_MAX_ZOOM
        } else {
            // A whole zoom level: the tiles' lettering stays sharp.
            floor(ln(1 / (span * TILE * density())) / ln(2.0)).coerceIn(MIN_ZOOM, FRAME_MAX_ZOOM)
        }
        if (before != Triple(lat, lon, zoom)) viewMoved()
    }

    fun destroy() {
        main.removeCallbacks(viewChanged)
        draw.shutdownNow()
        fetch.shutdownNow()
    }

    // --- SurfaceCallback (main thread) ---

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        synchronized(lock) {
            surface = container.surface
            width = container.width
            height = container.height
            dpi = container.dpi
            frame()
        }
        requestDraw()
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        // The host may hand over the next surface before it takes this one away.
        synchronized(lock) { if (surface === container.surface) surface = null }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        synchronized(lock) {
            visible = Rect(visibleArea)
            frame()
        }
        requestDraw()
    }

    /** A drag: [distanceX]/[distanceY] is how far the finger moved back. */
    override fun onScroll(distanceX: Float, distanceY: Float) {
        synchronized(lock) {
            val world = worldPixels()
            following = false
            lon = xToLon(lonToX(lon) + distanceX / world)
            lat = yToLat((latToY(lat) + distanceY / world).coerceIn(0.0, 1.0))
        }
        viewMoved()
        requestDraw()
    }

    /** A pinch or double tap around ([focusX], [focusY]); that point stays put. */
    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor <= 0f) return
        synchronized(lock) {
            val (ax, ay) = anchor()
            // A focus outside the surface (rotary zoom) means "around the middle".
            val fx = if (focusX in 0f..width.toFloat()) focusX.toDouble() else ax
            val fy = if (focusY in 0f..height.toFloat()) focusY.toDouble() else ay
            val before = worldPixels()
            val wx = lonToX(lon) + (fx - ax) / before
            val wy = latToY(lat) + (fy - ay) / before
            zoom = (zoom + ln(scaleFactor.toDouble()) / ln(2.0)).coerceIn(MIN_ZOOM, MAX_ZOOM)
            val after = worldPixels()
            following = false
            lon = xToLon(wx - (fx - ax) / after)
            lat = yToLat((wy - (fy - ay) / after).coerceIn(0.0, 1.0))
        }
        viewMoved()
        requestDraw()
    }

    override fun onClick(x: Float, y: Float) {
        val hit = synchronized(lock) {
            val world = worldPixels()
            val (ax, ay) = anchor()
            val cx = lonToX(lon)
            val cy = latToY(lat)
            val reach = 28.0 * density()
            pins.filter { shown(it, zoom) }.map { pin ->
                val px = ax + (lonToX(pin.item.lon) - cx) * world
                val py = ay + (latToY(pin.item.lat) - cy) * world
                pin to (px - x) * (px - x) + (py - y) * (py - y)
            }.filter { it.second <= reach * reach }.minByOrNull { it.second }?.first
        }
        if (hit != null) onPinClick(hit.item)
    }

    // --- Drawing ---

    private fun requestDraw() {
        if (!drawQueued.compareAndSet(false, true)) return
        runCatching {
            draw.execute {
                drawQueued.set(false)
                // A surface that is going away refuses the canvas: the next one redraws.
                runCatching { drawFrame() }
            }
        }
    }

    private fun density() = (dpi / 160.0).coerceAtLeast(1.0)

    /** Width of the whole world in surface pixels at the current zoom. */
    private fun worldPixels() = TILE * density() * 2.0.pow(zoom)

    /** The surface point the view's centre sits on. */
    private fun anchor(): Pair<Double, Double> =
        if (visible.isEmpty) width / 2.0 to height / 2.0
        else visible.exactCenterX().toDouble() to visible.exactCenterY().toDouble()

    private fun drawFrame() {
        val target: Surface
        val w: Int
        val h: Int
        val world: Double
        val ax: Double
        val ay: Double
        val cx: Double
        val cy: Double
        val z: Int
        val d: Double
        val area: Rect
        val nowPins: List<CarPin>
        val nowHere: Pair<Double, Double>?
        val nowSelected: String?
        val nowPicture: Bitmap?
        val nowNote: String?
        synchronized(lock) {
            target = surface ?: return
            w = width
            h = height
            world = worldPixels()
            anchor().let { ax = it.first; ay = it.second }
            cx = lonToX(lon)
            cy = latToY(lat)
            z = floor(zoom).toInt().coerceIn(MIN_ZOOM.toInt(), MAX_TILE_ZOOM)
            d = density()
            area = if (visible.isEmpty) Rect(0, 0, width, height) else Rect(visible)
            val at = zoom
            nowPins = pins.filter { shown(it, at) }
            nowHere = here
            nowSelected = selected
            nowPicture = picture
            nowNote = pictureNote
        }
        if (!target.isValid || w == 0 || h == 0) return

        val n = 1 shl z
        val size = world / n // one tile on the surface
        val left = cx * world - ax // the world pixel at the surface's left edge
        val top = cy * world - ay
        val x0 = floor(left / size).toInt()
        val x1 = floor((left + w) / size).toInt()
        val y0 = floor(top / size).toInt().coerceAtLeast(0)
        val y1 = floor((top + h) / size).toInt().coerceAtMost(n - 1)

        val need = HashSet<String>()
        val missing = ArrayList<() -> Unit>()
        val canvas = target.lockCanvas(null) ?: return
        try {
            canvas.drawColor(BACKGROUND)
            val dst = RectF()
            for (layer in layers) {
                for (ty in y0..y1) {
                    for (tx in x0..x1) {
                        val wrapped = ((tx % n) + n) % n
                        dst.set(
                            (tx * size - left).toFloat(),
                            (ty * size - top).toFloat(),
                            ((tx + 1) * size - left).toFloat(),
                            ((ty + 1) * size - top).toFloat(),
                        )
                        drawTile(canvas, layer, z, wrapped, ty, dst, need, missing)
                    }
                }
            }
            // Only now: a fetch checks [wanted] before it starts.
            wanted = need
            missing.forEach { it() }

            fun sx(lo: Double) = (ax + (lonToX(lo) - cx) * world).toFloat()
            fun sy(la: Double) = (ay + (latToY(la) - cy) * world).toFloat()
            // Cameras under the events and reports, the selected pin on top.
            for (pin in nowPins.sortedBy {
                when {
                    it.item.id == nowSelected -> 2
                    it.item.kind == CarItemKind.CAMERA -> 0
                    else -> 1
                }
            }) {
                drawPin(canvas, pin, sx(pin.item.lon), sy(pin.item.lat), d, pin.item.id == nowSelected)
            }
            if (nowHere != null) {
                val x = sx(nowHere.second)
                val y = sy(nowHere.first)
                fill.color = Color.WHITE
                canvas.drawCircle(x, y, (11 * d).toFloat(), fill)
                fill.color = HERE
                canvas.drawCircle(x, y, (8 * d).toFloat(), fill)
            }
            if (nowPicture != null || nowNote != null) drawPicture(canvas, nowPicture, nowNote, area, d)
            credit.textSize = (11 * d).toFloat()
            canvas.drawText(
                CREDIT,
                area.right - (8 * d).toFloat(),
                area.bottom - (8 * d).toFloat(),
                credit,
            )
        } finally {
            runCatching { target.unlockCanvasAndPost(canvas) }
        }
    }

    /** The tile, or until it arrives the matching part of a loaded parent. */
    private fun drawTile(
        canvas: Canvas,
        layer: Layer,
        z: Int,
        x: Int,
        y: Int,
        dst: RectF,
        need: MutableSet<String>,
        missing: MutableList<() -> Unit>,
    ) {
        val key = key(layer, z, x, y)
        need += key
        val tile = memory.get(key)
        if (tile != null) {
            canvas.drawBitmap(tile, null, dst, tilePaint)
            return
        }
        missing += { request(layer, z, x, y, key) }
        for (up in 1..4) {
            if (z - up < 0) break
            val parent = memory.get(key(layer, z - up, x shr up, y shr up)) ?: continue
            val part = parent.width shr up
            if (part == 0) break
            val px = (x and ((1 shl up) - 1)) * part
            val py = (y and ((1 shl up) - 1)) * part
            canvas.drawBitmap(parent, Rect(px, py, px + part, py + part), dst, tilePaint)
            return
        }
    }

    private fun drawPin(canvas: Canvas, pin: CarPin, x: Float, y: Float, d: Double, selected: Boolean) {
        val camera = pin.item.kind == CarItemKind.CAMERA
        fill.color = when (pin.item.kind) {
            CarItemKind.ACCIDENT -> 0xFFE65100.toInt()
            CarItemKind.CLOSED -> 0xFFD32F2F.toInt()
            CarItemKind.JAM, CarItemKind.ROADWORKS -> 0xFFFBC02D.toInt()
            CarItemKind.REPORT -> 0xFF1565C0.toInt()
            CarItemKind.OTHER -> 0xFF546E7A.toInt()
            CarItemKind.CAMERA -> 0xFF263238.toInt()
        }
        val r = (((if (camera) 8 else 11) + (if (selected) 4 else 0)) * d).toFloat()
        stroke.strokeWidth = ((if (selected) 4 else 2) * d).toFloat()
        canvas.drawCircle(x, y, r, fill)
        canvas.drawCircle(x, y, r, stroke)
        if (camera) {
            // A lens.
            fill.color = Color.WHITE
            canvas.drawCircle(x, y, r * 0.4f, fill)
        }
    }

    /** The camera picture, as large as the free part of the map allows. */
    private fun drawPicture(canvas: Canvas, bitmap: Bitmap?, note: String?, area: Rect, d: Double) {
        val margin = (12 * d).toFloat()
        val maxW = area.width() - 2 * margin
        val maxH = area.height() - 2 * margin - (16 * d).toFloat()
        if (maxW <= 0 || maxH <= 0) return
        val ratio = if (bitmap != null) bitmap.width.toFloat() / bitmap.height else 16f / 9f
        val w = minOf(maxW, maxH * ratio)
        val h = w / ratio
        val left = area.exactCenterX() - w / 2
        val top = area.bottom - margin - (16 * d).toFloat() - h
        val box = RectF(left, top, left + w, top + h)
        val corner = (8 * d).toFloat()
        fill.color = 0xE61B1F23.toInt()
        canvas.drawRoundRect(box, corner, corner, fill)
        if (bitmap != null) {
            canvas.save()
            canvas.clipPath(android.graphics.Path().apply { addRoundRect(box, corner, corner, android.graphics.Path.Direction.CW) })
            canvas.drawBitmap(bitmap, null, box, tilePaint)
            canvas.restore()
        } else if (note != null) {
            credit.textAlign = Paint.Align.CENTER
            credit.textSize = (14 * d).toFloat()
            canvas.drawText(note, box.centerX(), box.centerY(), credit)
            credit.textAlign = Paint.Align.RIGHT
        }
        stroke.strokeWidth = (2 * d).toFloat()
        canvas.drawRoundRect(box, corner, corner, stroke)
    }

    /** Cameras only show once the map is close enough to tell them apart. */
    private fun shown(pin: CarPin, zoom: Double) =
        pin.item.kind != CarItemKind.CAMERA || zoom >= CAMERA_ZOOM

    // --- Tiles ---

    private fun key(layer: Layer, z: Int, x: Int, y: Int) = "${layer.id}/$z/$x/$y"

    private fun request(layer: Layer, z: Int, x: Int, y: Int, key: String) {
        val failed = failedAt[key]
        if (failed != null && System.currentTimeMillis() - failed < RETRY_MS) return
        if (!pending.add(key)) return
        runCatching {
            fetch.execute {
                try {
                    // The view moved on while this waited in the queue.
                    if (key !in wanted) return@execute
                    val tile = load(layer, z, x, y, key)
                    if (tile != null) {
                        memory.put(key, tile)
                        failedAt.remove(key)
                        requestDraw()
                    } else {
                        failedAt[key] = System.currentTimeMillis()
                    }
                } finally {
                    pending.remove(key)
                }
            }
        }.onFailure { pending.remove(key) }
    }

    private fun load(layer: Layer, z: Int, x: Int, y: Int, key: String): Bitmap? {
        val file = File(disk, key)
        val bytes = runCatching { if (file.isFile) file.readBytes() else null }.getOrNull()
            ?: download(layer.url.format(z, y, x))?.also { fresh ->
                runCatching {
                    file.parentFile?.mkdirs()
                    file.writeBytes(fresh)
                }
            }
            ?: return null
        val options = BitmapFactory.Options().apply {
            // Imagery has no transparency: half the memory.
            if (layer.opaque) inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: null.also { runCatching { file.delete() } }
    }

    private fun download(url: String): ByteArray? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "dev.dz0ny.promet")
            if (c.responseCode !in 200..299) null else c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    private companion object {
        const val ESRI = "https://server.arcgisonline.com/ArcGIS/rest/services"
        const val CREDIT = "Esri, Maxar, Earthstar Geographics"
        const val TILE = 256.0
        const val MIN_ZOOM = 6.0
        const val MAX_ZOOM = 18.0
        const val MAX_TILE_ZOOM = 18
        const val FRAME_MAX_ZOOM = 13.0
        const val FRAME_FILL = 0.7
        const val CAMERA_ZOOM = 10.0
        const val SETTLE_MS = 600L
        const val RETRY_MS = 30_000L
        const val BACKGROUND = 0xFF1B1F23.toInt()
        const val HERE = 0xFF1A73E8.toInt()

        // Web Mercator, the whole world as 0..1 in both directions.
        fun lonToX(lon: Double) = (lon + 180.0) / 360.0
        fun xToLon(x: Double) = (x - floor(x)) * 360.0 - 180.0
        fun latToY(lat: Double): Double {
            val rad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
            return (1 - ln(tan(rad) + 1 / kotlin.math.cos(rad)) / PI) / 2
        }
        fun yToLat(y: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
    }
}
