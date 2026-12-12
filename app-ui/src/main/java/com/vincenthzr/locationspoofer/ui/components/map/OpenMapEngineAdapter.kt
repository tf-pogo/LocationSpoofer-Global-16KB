package com.vincenthzr.locationspoofer.ui.components.map

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.ui.components.AppMapController
import com.vincenthzr.locationspoofer.ui.components.AppMapMarker
import com.vincenthzr.locationspoofer.ui.components.MarkerType
import java.io.File

/**
 * "开放地图"引擎：不依赖任何厂商 API Key，也不依赖 3.0.20 的作者服务器。
 *
 * 字体/样式/瓦片全部走公开栅格瓦片端点：
 * - 标准底图：高德公开栅格瓦片（GCJ-02，和本 App 内部坐标系统一）
 * - 卫星图：高德公开卫星瓦片（同样是 GCJ-02，可直接叠加）
 *
 * 渲染：由 [TileMapCanvasView] 纯 Canvas 自绘，不依赖 osmdroid / AMap 的 native 渲染层，
 * 以彻底消除部分 ColorOS/一加机型上「点收藏路线 native 崩溃且无日志」的问题。
 *
 * 说明：
 * - 瓦片端点是第三方公共服务，受对方服务条款与限流约束，不提供 SLA；失效时可在
 *   [OpenTileSources] 里替换成 Esri / 其他栅格源，不影响其它地图引擎。
 * - 坐标系：本 App 内部统一 GCJ-02（见 SpoofingState 注释），高德瓦片本身就是 GCJ-02，
 *   因此这里不做任何转换，标记点/路线/圆与瓦片天然对齐。
 */
object OpenTileSources {

    /** 首选底图 URL 模板（高德 webrd 域名） */
    const val BASE_PATTERN =
        "https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}"

    /** 备用底图 URL 模板（高德 wprd 域名） */
    const val FALLBACK_PATTERN =
        "https://wprd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}"

    /** 标准底图（高德公开栅格，style=8 路网） */
    val BASE = TileMapCanvasView.TileSource(
        urlPattern = BASE_PATTERN,
        maxZoom = 19,
        extension = "png",
    )

    /** 备用底图：高德另一组公开域名（wprd0x）。 */
    val FALLBACK = TileMapCanvasView.TileSource(
        urlPattern = FALLBACK_PATTERN,
        maxZoom = 19,
        extension = "png",
    )

    /** 卫星图（高德公开卫星瓦片，style=6） */
    val SATELLITE = TileMapCanvasView.TileSource(
        urlPattern = "https://webst0{s}.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}",
        maxZoom = 19,
        extension = "jpg",
    )
}

class OpenMapControllerImpl(
    private val view: TileMapCanvasView,
    private val context: Context,
) : AppMapController {

    private var currentMapType: AppMapType = AppMapType.NORMAL

    private inline fun guardedMapOp(tag: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) {
            MapCrashLog.record(t, "map.$tag")
        }
    }

    init {
        MapCrashLog.init(context)
        view.onCameraMove = { lat, lng -> cameraMoveListener?.invoke(lat, lng) }
        view.onCameraFinish = { lat, lng -> cameraFinishListener?.invoke(lat, lng) }
    }

    private var cameraFinishListener: ((Double, Double) -> Unit)? = null
    private var cameraMoveListener: ((Double, Double) -> Unit)? = null

    override fun clear() = guardedMapOp("clear") {
        view.clearOverlays()
    }

    override fun addPolyline(points: List<Pair<Double, Double>>, colorInt: Int, width: Float) = guardedMapOp("addPolyline") {
        if (points.size < 2) return@guardedMapOp
        view.addPolyline(points, colorInt, width)
    }

    override fun addCircle(
        lat: Double, lng: Double, radius: Double,
        fillColorInt: Int, strokeColorInt: Int, strokeWidth: Float,
    ) = guardedMapOp("addCircle") {
        view.addCircle(lat, lng, radius, fillColorInt, strokeColorInt, strokeWidth)
    }

    override fun addMarker(lat: Double, lng: Double, title: String, type: MarkerType): AppMapMarker {
        var created: TileMapCanvasView.MarkerOverlay? = null
        guardedMapOp("addMarker") {
            created = view.addMarker(lat, lng, title, type)
        }
        val marker = created
        return object : AppMapMarker {
            override fun setPosition(lat: Double, lng: Double) = guardedMapOp("moveMarker") {
                val p = marker ?: return@guardedMapOp
                p.lat = lat
                p.lng = lng
                view.invalidateOverlays()
            }
        }
    }

    override fun animateCamera(lat: Double, lng: Double, zoom: Float?) = guardedMapOp("animateCamera") {
        if (zoom != null) view.setZoom(zoom.toDouble())
        view.animateTo(lat, lng)
    }

    override fun fitBounds(points: List<Pair<Double, Double>>, padding: Int) {
        fitBounds(points, padding, padding, padding, padding)
    }

    override fun fitBounds(
        points: List<Pair<Double, Double>>,
        paddingLeft: Int, paddingTop: Int, paddingRight: Int, paddingBottom: Int,
    ) = guardedMapOp("fitBounds") {
        if (points.isEmpty()) return@guardedMapOp
        view.fitBounds(points, paddingLeft, paddingTop, paddingRight, paddingBottom)
    }

    override fun moveCamera(lat: Double, lng: Double, zoom: Float?) = guardedMapOp("moveCamera") {
        view.setCenterAndZoom(lat, lng, zoom?.toDouble())
    }

    override val cameraTargetLat: Double? get() = runCatching { view.getCenterLat() }.getOrDefault(0.0)
    override val cameraTargetLng: Double? get() = runCatching { view.getCenterLng() }.getOrDefault(0.0)

    override fun setOnCameraChangeListener(onFinish: (lat: Double, lng: Double) -> Unit) {
        cameraFinishListener = onFinish
    }

    override fun setOnCameraMoveListener(onMove: (lat: Double, lng: Double) -> Unit) {
        cameraMoveListener = onMove
    }

    override fun disableUiControls() {
        // Canvas 视图不内置缩放控件，无需处理。
    }

    override fun setMapType(type: AppMapType) {
        currentMapType = type
        guardedMapOp("setMapType") {
            view.tileSource = when (type) {
                AppMapType.SATELLITE -> OpenTileSources.SATELLITE
                AppMapType.NORMAL, AppMapType.MAP_3D -> OpenTileSources.BASE
            }
        }
    }

    override fun setDarkMode(isDark: Boolean, context: Context) {
        // 开放地图使用第三方栅格瓦片，没有夜间样式；保持原图。
    }
}

/** 探测某个瓦片模板在当前网络下是否可达（3.5s 超时，失败即视为不可用）。 */
private fun probeTilePattern(urlPattern: String, timeoutMs: Int = 3500): Boolean {
    val url = urlPattern
        .replace("{s}", "1")
        .replace("{z}", "10")
        .replace("{x}", "843")
        .replace("{y}", "388")
    return runCatching {
        val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", "LocationSpoofer")
        connection.useCaches = false
        try {
            connection.responseCode in 200..299 && connection.inputStream.use { it.read() >= 0 }
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
}

@Composable
fun OpenMapViewContainer(
    context: Context,
    lifecycleOwner: LifecycleOwner,
    isDark: Boolean,
    modifier: Modifier,
    onMapReady: (AppMapController) -> Unit,
    onControllerCreated: (AppMapController) -> Unit,
) {
    var sourceHint by remember { mutableStateOf<String?>(null) }
    val mapView = remember {
        runCatching {
            TileMapCanvasView(context).apply {
                tileSource = OpenTileSources.BASE
                setCenterAndZoom(39.9087, 116.3975, 15.0)
            }
        }.onFailure {
            android.util.Log.e("OpenMap", "TileMapCanvasView init failed", it)
        }.getOrNull()
    }

    if (mapView == null) {
        androidx.compose.foundation.layout.Box(
            modifier = modifier,
            contentAlignment = androidx.compose.ui.Alignment.Center
        ) {
            androidx.compose.material3.Text("Open map failed to initialise")
        }
        return
    }

    // 启动探测：首选域名不通时自动切备用域名，避免个别网络/ROM 一直白屏。
    // 探测在 IO 线程做，切源再回主线程。
    LaunchedEffect(mapView) {
        val probe = withContext(Dispatchers.IO) {
            val baseOk = probeTilePattern(OpenTileSources.BASE_PATTERN)
            val fallbackOk = if (!baseOk) probeTilePattern(OpenTileSources.FALLBACK_PATTERN) else false
            Pair(baseOk, fallbackOk)
        }
        val baseOk = probe.first
        val fallbackOk = probe.second
        withContext(Dispatchers.Main) {
            when {
                baseOk -> { /* 首选源可用，保持默认 */ }
                fallbackOk -> {
                    runCatching { mapView.tileSource = OpenTileSources.FALLBACK }
                        .onFailure { MapCrashLog.record(it, "probeTilePattern.fallback") }
                    sourceHint = "首选地图源不可达，已自动切换备用源"
                }
                else -> {
                    sourceHint = "地图瓦片加载失败：请检查网络，或在设置里切换地图引擎"
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner.lifecycle, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResumeMap()
                Lifecycle.Event.ON_PAUSE -> mapView.onPauseMap()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            mapView.onResumeMap()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { mapView.onPauseMap() }
        }
    }

    val touchBlocker = LocalMapOverlayTouchBlocker.current

    androidx.compose.foundation.layout.Box(modifier = modifier) {
        AndroidView(
            factory = { ctx ->
                val container = MapTouchGuardLayout(ctx, touchBlocker)
                (mapView.parent as? android.view.ViewGroup)?.removeView(mapView)
                container.addView(
                    mapView,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                val controller = OpenMapControllerImpl(mapView, context)
                controller.setDarkMode(isDark, context)
                onControllerCreated(controller)
                onMapReady(controller)
                container
            },
            modifier = Modifier.fillMaxSize()
        )
        sourceHint?.let { hint ->
            androidx.compose.material3.Text(
                text = hint,
                color = androidx.compose.ui.graphics.Color.White,
                fontSize = 12.sp,
                modifier = Modifier
                    .align(androidx.compose.ui.Alignment.BottomCenter)
                    .padding(bottom = 72.dp)
            )
        }
    }
}
