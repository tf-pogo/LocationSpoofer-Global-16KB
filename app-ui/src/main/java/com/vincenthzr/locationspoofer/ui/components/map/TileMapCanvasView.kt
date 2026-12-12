package com.vincenthzr.locationspoofer.ui.components.map

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan
import kotlin.math.PI

/**
 * 纯 Canvas 自绘的栅格瓦片地图 View。
 *
 * 为什么不用 osmdroid / AMap：两者底层均依赖 native 渲染，6.1.20 在部分 ColorOS/一加机型
 * 上点开收藏路线时发生 native SIGSEGV（Java 层 try-catch 完全抓不到，也不落盘）。
 * 这里用标准 Web Mercator（XYZ）投影 + 三星瓦片下载 + Canvas 绘制，全程纯 Java/Dalvik，
 * 不涉及任何 native 地图渲染，从根上消除该类崩溃。
 *
 * 坐标系：本 App 内部统一 GCJ-02；高德栅格瓦片本身是 GCJ-02，直接按 XYZ 索引渲染即可对齐。
 *
 * 能力：
 *  - 拖拽平移、双指缩放、双击放大
 *  - 底图/卫星瓦片源切换
 *  - 折线、圆形、标记（用 [GaodeMarkerHelper] 生成的位图）
 *  - 相机移动（move/animate/fitBounds）与回调
 */
class TileMapCanvasView(context: Context) : View(context) {

    companion object {
        private const val TAG = "TileMap"
        private const val TILE_SIZE = 256
        private const val MIN_ZOOM = 3.0
        private const val MAX_ZOOM = 19.0
        private const val TILE_CACHE_DIR = "tilecache"
        private const val MAX_MEMORY_TILES = 160
        private const val SUBDOMAIN_COUNT = 4
    }

    // ---- 瓦片源 ----
    data class TileSource(
        val urlPattern: String,   // 含 {s}{x}{y}{z}
        val maxZoom: Int,
        val extension: String
    )

    var tileSource: TileSource = OpenTileSources.BASE
        set(value) {
            field = value
            memoryTiles.clear()
            requestRedraw()
        }

    // ---- 相机状态 ----
    // 中心点（GCJ-02，经纬度）
    private var centerLat = 39.9087
    private var centerLng = 116.3975
    private var zoom = 15.0

    private val handler = Handler(Looper.getMainLooper())
    private val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // ---- 覆盖物 ----
    private class PolylineOverlay(
        val points: List<Pair<Double, Double>>,
        val color: Int,
        val widthPx: Float
    )

    private class CircleOverlay(
        val lat: Double,
        val lng: Double,
        val radiusMeters: Double,
        val fillColor: Int,
        val strokeColor: Int,
        val strokeWidthPx: Float
    )

    class MarkerOverlay(
        var lat: Double,
        var lng: Double,
        val title: String,
        val type: com.vincenthzr.locationspoofer.ui.components.MarkerType,
        var bitmap: Bitmap?
    )

    private val polylines = ArrayList<PolylineOverlay>()
    private val circles = ArrayList<CircleOverlay>()
    private val markers = ArrayList<MarkerOverlay>()

    // ---- 瓦片缓存 ----
    private val memoryTiles = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            if (size > MAX_MEMORY_TILES) {
                eldest?.value?.recycle()
                return true
            }
            return false
        }
    }
    private val loadingTiles = java.util.Collections.synchronizedSet(HashSet<String>())
    private val tileExecutor = Executors.newFixedThreadPool(4)
    private val diskDir: File by lazy {
        File(context.cacheDir, TILE_CACHE_DIR).also { it.mkdirs() }
    }
    private val drawScheduled = AtomicBoolean(false)

    // ---- 相机回调 ----
    var onCameraMove: ((Double, Double) -> Unit)? = null
    var onCameraFinish: ((Double, Double) -> Unit)? = null

    private val finishRunnable = Runnable {
        onCameraFinish?.invoke(centerLat, centerLng)
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e1 == null) return false
            panByPixels(-distanceX, -distanceY)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomAround(e.x, e.y, +1.0)
            return true
        }
    })

    init {
        isClickable = true
        isFocusable = true
        // 关闭硬件层叠加导致的离屏合成问题：使用普通软件包含 Canvas 绘制
    }

    // ======================= 相机 API =======================

    fun getCenterLat(): Double = centerLat
    fun getCenterLng(): Double = centerLng
    fun getZoom(): Double = zoom

    fun setCenter(lat: Double, lng: Double, animate: Boolean = false) {
        centerLat = clampLat(lat)
        centerLng = wrapLng(lng)
        if (animate) animateTo(centerLat, centerLng) else requestRedraw()
        notifyMove()
    }

    fun setZoom(z: Double, animate: Boolean = false) {
        zoom = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (animate) animateZoomTo(zoom) else requestRedraw()
    }

    fun setCenterAndZoom(lat: Double, lng: Double, z: Double?) {
        centerLat = clampLat(lat)
        centerLng = wrapLng(lng)
        if (z != null) zoom = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
        requestRedraw()
        notifyMove()
    }

    fun animateTo(lat: Double, lng: Double) {
        // 简化实现：分段插值到目标（避免依赖属性动画的视图约束）
        val startLat = centerLat
        val startLng = centerLng
        val steps = 12
        var step = 0
        val runnable = object : Runnable {
            override fun run() {
                step++
                val t = step.toFloat() / steps
                val e = easeOut(t)
                centerLat = startLat + (lat - startLat) * e
                centerLng = startLng + (lng - startLng) * e
                requestRedraw()
                notifyMove()
                if (step < steps) handler.postDelayed(this, 16) else onCameraFinish?.invoke(centerLat, centerLng)
            }
        }
        handler.post(runnable)
    }

    private fun animateZoomTo(target: Double) {
        requestRedraw()
        handler.postDelayed({ onCameraFinish?.invoke(centerLat, centerLng) }, 120)
    }

    /** 让所有点落在视野内，padding 为像素。 */
    fun fitBounds(points: List<Pair<Double, Double>>, padding: Int) {
        fitBounds(points, padding, padding, padding, padding)
    }

    fun fitBounds(points: List<Pair<Double, Double>>, left: Int, top: Int, right: Int, bottom: Int) {
        if (points.isEmpty()) return
        var north = -90.0; var south = 90.0; var east = -180.0; var west = 180.0
        points.forEach { (lat, lng) ->
            if (lat > north) north = lat
            if (lat < south) south = lat
            if (lng > east) east = lng
            if (lng < west) west = lng
        }
        if (north - south < 1e-6 && east - west < 1e-6) {
            north += 0.002; south -= 0.002; east += 0.002; west -= 0.002
        }
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        val targetLat = (north + south) / 2.0
        val targetLng = (east + west) / 2.0

        // 找到能把包围盒放进(减 padding 后)区域的最大 zoom
        val availW = (w - left - right).coerceAtLeast(1f)
        val availH = (h - top - bottom).coerceAtLeast(1f)
        var best = MAX_ZOOM
        // 从高到低试探
        var z = MAX_ZOOM
        while (z >= MIN_ZOOM) {
            val nw = project(north, west, z)
            val se = project(south, east, z)
            val dx = abs(se.first - nw.first)
            val dy = abs(se.second - nw.second)
            if (dx <= availW && dy <= availH) {
                best = z
                break
            }
            z -= 0.25
        }
        zoom = best.coerceIn(MIN_ZOOM, MAX_ZOOM)
        centerLat = clampLat(targetLat)
        centerLng = wrapLng(targetLng)
        requestRedraw()
        notifyMove()
        handler.removeCallbacks(finishRunnable)
        handler.postDelayed(finishRunnable, 320L)
    }

    private fun notifyMove() {
        onCameraMove?.invoke(centerLat, centerLng)
        handler.removeCallbacks(finishRunnable)
        handler.postDelayed(finishRunnable, 280L)
    }

    // ======================= 覆盖物 API =======================

    fun clearOverlays() {
        polylines.clear()
        circles.clear()
        markers.clear()
        requestRedraw()
    }

    fun addPolyline(points: List<Pair<Double, Double>>, color: Int, widthPx: Float) {
        if (points.size < 2) return
        polylines.add(PolylineOverlay(points.toList(), color, widthPx))
        requestRedraw()
    }

    fun addCircle(lat: Double, lng: Double, radiusMeters: Double, fillColor: Int, strokeColor: Int, strokeWidthPx: Float) {
        if (radiusMeters <= 0.0 || !radiusMeters.isFinite()) return
        circles.add(CircleOverlay(lat, lng, radiusMeters, fillColor, strokeColor, strokeWidthPx))
        requestRedraw()
    }

    fun addMarker(lat: Double, lng: Double, title: String, type: com.vincenthzr.locationspoofer.ui.components.MarkerType): MarkerOverlay {
        val bmp = runCatching { GaodeMarkerHelper.getMarkerBitmap(context, title, type) }.getOrNull()
        val m = MarkerOverlay(lat, lng, title, type, bmp)
        markers.add(m)
        requestRedraw()
        return m
    }

    fun invalidateOverlays() = requestRedraw()

    // ======================= 手势 =======================

    private var lastTouchDownX = 0f
    private var lastTouchDownY = 0f
    private var isPinching = false
    private var pinchActive = false
    private var pinchStartDist = 0f
    private var pinchStartZoom = 0.0
    private var pinchFocusX = 0f
    private var pinchFocusY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount >= 2) {
            isPinching = true
            when (event.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    val d = distance(event)
                    pinchStartDist = d
                    pinchStartZoom = zoom
                    pinchFocusX = (event.getX(0) + event.getX(1)) / 2f
                    pinchFocusY = (event.getY(0) + event.getY(1)) / 2f
                    pinchActive = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val d = distance(event)
                    if (pinchStartDist == 0f) {
                        pinchStartDist = d
                        pinchStartZoom = zoom
                        pinchFocusX = (event.getX(0) + event.getX(1)) / 2f
                        pinchFocusY = (event.getY(0) + event.getY(1)) / 2f
                        pinchActive = false
                    } else if (d > 0f) {
                        if (!pinchActive && abs(d - pinchStartDist) >= 12f) {
                            pinchActive = true
                            pinchStartDist = d
                            pinchStartZoom = zoom
                            pinchFocusX = (event.getX(0) + event.getX(1)) / 2f
                            pinchFocusY = (event.getY(0) + event.getY(1)) / 2f
                        }
                        if (pinchActive) {
                            val scale = d / pinchStartDist
                            val newZoom = (pinchStartZoom + log2(scale.toDouble())).coerceIn(MIN_ZOOM, MAX_ZOOM)
                            zoomAnchor(pinchFocusX, pinchFocusY, newZoom)
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.pointerCount == 2) {
                        val remainIdx = if (event.actionIndex == 0) 1 else 0
                        lastTouchDownX = event.getX(remainIdx)
                        lastTouchDownY = event.getY(remainIdx)
                    }
                    isPinching = false
                    pinchActive = false
                    pinchStartDist = 0f
                    notifyMove()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPinching = false
                    pinchActive = false
                    pinchStartDist = 0f
                    notifyMove()
                }
            }
            return true
        }
        if (isPinching) {
            // 从双指回到单指，重新锚定剩余手指坐标避免跳跃
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                isPinching = false
                pinchActive = false
                pinchStartDist = 0f
            } else {
                lastTouchDownX = event.x
                lastTouchDownY = event.y
                isPinching = false
                pinchActive = false
                pinchStartDist = 0f
            }
            return true
        }
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchDownX = event.x
                lastTouchDownY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                panByPixels(event.x - lastTouchDownX, event.y - lastTouchDownY)
                lastTouchDownX = event.x
                lastTouchDownY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> notifyMove()
        }
        return true
    }

    private fun distance(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun panByPixels(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        val cx = width / 2.0
        val cy = height / 2.0
        val cur = project(centerLat, centerLng, zoom)
        val nx = cur.first - dx
        val ny = cur.second - dy
        val (lat, lng) = unproject(nx, ny, zoom)
        centerLat = clampLat(lat)
        centerLng = wrapLng(lng)
        requestRedraw()
        notifyMove()
    }

    /** 以屏幕上某点为锚点缩放（保持锚点下的地理点不动）。 */
    private fun zoomAnchor(screenX: Float, screenY: Float, newZoom: Double) {
        val anchorGeo = screenToGeo(screenX, screenY)
        val oldZoom = zoom
        zoom = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        // 新缩放下锚点仍在同一地理点：调整中心
        val anchorWorldNew = project(anchorGeo.first, anchorGeo.second, zoom)
        val offsetX = screenX - width / 2.0
        val offsetY = screenY - height / 2.0
        val newCenterX = anchorWorldNew.first - offsetX
        val newCenterY = anchorWorldNew.second - offsetY
        val (lat, lng) = unproject(newCenterX, newCenterY, zoom)
        centerLat = clampLat(lat)
        centerLng = wrapLng(lng)
        requestRedraw()
        notifyMove()
    }

    private fun zoomAround(screenX: Float, screenY: Float, delta: Double) {
        zoomAnchor(screenX, screenY, zoom + delta)
    }

    // ======================= 坐标投影（Web Mercator XYZ） =======================

    /** 经纬度→世界像素坐标（在给定 zoom 下，原点为世界左上）。 */
    private fun project(lat: Double, lng: Double, z: Double): Pair<Double, Double> {
        val worldSize = TILE_SIZE * Math.pow(2.0, z)
        val x = (lng + 180.0) / 360.0 * worldSize
        val sinLat = sin(lat * PI / 180.0)
        val y = (0.5 - ln((1 + sinLat) / (1 - sinLat)) / (4 * PI)) * worldSize
        return Pair(x, y)
    }

    private fun unproject(x: Double, y: Double, z: Double): Pair<Double, Double> {
        val worldSize = TILE_SIZE * Math.pow(2.0, z)
        val lng = x / worldSize * 360.0 - 180.0
        val n = PI - 2.0 * PI * (y / worldSize)
        val lat = 180.0 / PI * atan(0.5 * (kotlin.math.exp(n) - kotlin.math.exp(-n)))
        return Pair(lat, lng)
    }

    private fun screenToGeo(sx: Float, sy: Float): Pair<Double, Double> {
        val center = project(centerLat, centerLng, zoom)
        val wx = center.first + (sx - width / 2.0)
        val wy = center.second + (sy - height / 2.0)
        return unproject(wx, wy, zoom)
    }

    private fun geoToScreen(lat: Double, lng: Double): PointF {
        val center = project(centerLat, centerLng, zoom)
        val p = project(lat, lng, zoom)
        return PointF(
            (p.first - center.first + width / 2.0).toFloat(),
            (p.second - center.second + height / 2.0).toFloat()
        )
    }

    // ======================= 绘制 =======================

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            canvas.drawColor(Color.parseColor("#E8E8E8"))
            drawTiles(canvas)
            drawCircles(canvas)
            drawPolylines(canvas)
            drawMarkers(canvas)
        } catch (t: Throwable) {
            Log.e(TAG, "onDraw failed", t)
            MapCrashLog.record(t, "tilemap.onDraw")
        }
    }

    private fun drawTiles(canvas: Canvas) {
        val z = floor(zoom).toInt().coerceIn(MIN_ZOOM.toInt(), MAX_ZOOM.toInt())
        val scale = Math.pow(2.0, zoom - z)            // 当前缩放相对整 zoom 的像素倍率
        val tileScreenSize = TILE_SIZE * scale
        val centerWorld = project(centerLat, centerLng, zoom)
        val halfW = width / 2.0
        val halfH = height / 2.0
        // 视野左上角对应的世界像素
        val originX = centerWorld.first - halfW
        val originY = centerWorld.second - halfH

        // 在 tileSize(zoom=z) 世界里，对应范围
        val worldTiles = (1 shl z)
        val minTileX = floor(originX / tileScreenSize).toInt()
        val minTileY = floor(originY / tileScreenSize).toInt()
        val maxTileX = floor((originX + width) / tileScreenSize).toInt()
        val maxTileY = floor((originY + height) / tileScreenSize).toInt()

        val dstRect = Rect()
        for (tx in minTileX..maxTileX) {
            for (ty in minTileY..maxTileY) {
                if (ty < 0 || ty >= worldTiles) continue
                val wrappedX = ((tx % worldTiles) + worldTiles) % worldTiles
                val left = (tx * tileScreenSize - originX).roundToInt()
                val top = (ty * tileScreenSize - originY).roundToInt()
                dstRect.set(left, top, (left + tileScreenSize).roundToInt(), (top + tileScreenSize).roundToInt())
                val bmp = getTile(z, wrappedX, ty)
                if (bmp != null && !bmp.isRecycled) {
                    canvas.drawBitmap(bmp, null, dstRect, mainPaint)
                }
            }
        }
    }

    private fun drawCircles(canvas: Canvas) {
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        for (c in circles) {
            val centerPx = geoToScreen(c.lat, c.lng)
            // 半径换算成屏幕上像素：用经度方向一米的像素近似
            val metersPerPixel = metersPerPixel(c.lat)
            val radiusPx = (c.radiusMeters / metersPerPixel).toFloat()
            if (!radiusPx.isFinite() || radiusPx <= 0f) continue
            fillPaint.color = c.fillColor
            strokePaint.color = c.strokeColor
            strokePaint.strokeWidth = c.strokeWidthPx
            canvas.drawCircle(centerPx.x, centerPx.y, radiusPx, fillPaint)
            canvas.drawCircle(centerPx.x, centerPx.y, radiusPx, strokePaint)
        }
    }

    private fun drawPolylines(canvas: Canvas) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        for (pl in polylines) {
            paint.color = pl.color
            paint.strokeWidth = pl.widthPx
            val path = Path()
            var started = false
            for ((lat, lng) in pl.points) {
                val p = geoToScreen(lat, lng)
                if (!started) { path.moveTo(p.x, p.y); started = true } else path.lineTo(p.x, p.y)
            }
            if (started) canvas.drawPath(path, paint)
        }
    }

    private fun drawMarkers(canvas: Canvas) {
        for (m in markers) {
            val p = geoToScreen(m.lat, m.lng)
            val bmp = m.bitmap
            if (bmp != null && !bmp.isRecycled) {
                // 锚点：底部中心
                val left = p.x - bmp.width / 2f
                val top = p.y - bmp.height.toFloat()
                canvas.drawBitmap(bmp, left, top, mainPaint)
            } else {
                mainPaint.color = Color.RED
                canvas.drawCircle(p.x, p.y, 8f, mainPaint)
            }
        }
    }

    /** 该纬度下每像素米数（zoom 当前值）。 */
    private fun metersPerPixel(lat: Double): Double {
        val earthCircumference = 40075016.686
        return earthCircumference * cos(lat * PI / 180.0) / (TILE_SIZE * Math.pow(2.0, zoom))
    }

    // ======================= 瓦片下载与缓存 =======================

    private fun getTile(z: Int, x: Int, y: Int): Bitmap? {
        val key = "${z}_${x}_$y"
        memoryTiles[key]?.let { if (!it.isRecycled) return it; else memoryTiles.remove(key) }
        // 磁盘缓存
        val file = File(diskDir, "$key.${tileSource.extension.trimStart('.')}")
        if (file.exists()) {
            val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (bmp != null) {
                memoryTiles[key] = bmp
                return bmp
            }
        }
        requestTileDownload(z, x, y, key, file)
        return null
    }

    private fun requestTileDownload(z: Int, x: Int, y: Int, key: String, file: File) {
        if (!loadingTiles.add(key)) return
        tileExecutor.execute {
            try {
                val url = buildTileUrl(z, x, y)
                val bmp = downloadBitmap(url)
                if (bmp != null) {
                    runCatching { file.outputStream().use { os -> bmp.compress(Bitmap.CompressFormat.PNG, 90, os) } }
                    handler.post {
                        memoryTiles[key] = bmp
                        requestRedraw()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "tile download failed $key", t)
            } finally {
                loadingTiles.remove(key)
            }
        }
    }

    private fun buildTileUrl(z: Int, x: Int, y: Int): String {
        val sub = ((x + y) % SUBDOMAIN_COUNT) + 1
        return tileSource.urlPattern
            .replace("{s}", sub.toString())
            .replace("{z}", z.toString())
            .replace("{x}", x.toString())
            .replace("{y}", y.toString())
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection)
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "LocationSpoofer")
            conn.useCaches = true
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } else null
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun requestRedraw() {
        if (drawScheduled.compareAndSet(false, true)) {
            handler.post {
                drawScheduled.set(false)
                invalidate()
            }
        }
    }

    // ======================= 生命周期 =======================

    fun onPauseMap() {
        // 保留内存/磁盘缓存，仅停止刷新
    }

    fun onResumeMap() {
        requestRedraw()
    }

    fun onDestroyMap() {
        handler.removeCallbacksAndMessages(null)
        runCatching { tileExecutor.shutdownNow() }
        memoryTiles.values.forEach { runCatching { it.recycle() } }
        memoryTiles.clear()
    }

    // ======================= 工具 =======================

    private fun clampLat(lat: Double): Double = lat.coerceIn(-85.05112878, 85.05112878)

    private fun wrapLng(lng: Double): Double {
        var l = lng
        while (l > 180.0) l -= 360.0
        while (l < -180.0) l += 360.0
        return l
    }

    private fun easeOut(t: Float): Float = 1f - (1f - t) * (1f - t)
}
