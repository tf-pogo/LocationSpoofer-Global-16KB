package com.vincenthzr.locationspoofer.viewmodel

import com.vincenthzr.locationspoofer.data.motion.MotionController
import java.util.Locale
import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.model.RoutePlanStage
import com.vincenthzr.locationspoofer.data.model.RouteRunMode
import com.vincenthzr.locationspoofer.data.model.SavedLocation
import com.vincenthzr.locationspoofer.data.model.SimMode
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// MainViewModel 的路线规划、收藏位置/路线与自动巡航相关扩展函数

/** 无缝切入阈值：当前模拟点距路线起点超过该距离（米）时拼接接近段，小于则直接从起点开始 */
private const val SEAMLESS_APPROACH_MIN_M = 25.0

internal fun MainViewModel.enterRoutePlanning() {
    _uiState.update {
        it.copy(
            routePlanStage = RoutePlanStage.SELECTING,
            selectedCollectionRouteId = null,
            routePoints = emptyList()
        )
    }
}

/** 地图中心确认添加路点 */

internal fun MainViewModel.addRoutePoint(lat: Double, lng: Double) {
    _uiState.update { it.copy(routePoints = it.routePoints + RoutePoint(lat, lng)) }
}

/** 撤销最后一个路点 */

internal fun MainViewModel.undoLastRoutePoint() {
    _uiState.update { state ->
        if (state.routePoints.isEmpty()) state
        else state.copy(routePoints = state.routePoints.dropLast(1))
    }
}

/** 结束选点 → READY */

internal fun MainViewModel.finishSelectingPoints() {
    if (_uiState.value.routePoints.size < 2) return
    _uiState.update { it.copy(routePlanStage = RoutePlanStage.READY) }
}

/** 重新选点：清空路点，回到 SELECTING */

internal fun MainViewModel.restartSelectingPoints() {
    _uiState.update {
        it.copy(
            routePoints = emptyList(),
            routePlanStage = RoutePlanStage.SELECTING,
            selectedCollectionRouteId = null
        )
    }
}

/** 设置路线运行模式 */

internal fun MainViewModel.setRouteRunMode(mode: RouteRunMode) {
    _uiState.update { it.copy(routeRunMode = mode) }
}

internal fun MainViewModel.saveRoute(name: String, points: List<RoutePoint>) {
    viewModelScope.launch(Dispatchers.IO) {
        locationRepository.insertSavedRoute(name, points)
    }
}

internal fun MainViewModel.deleteSavedRoute(route: com.vincenthzr.locationspoofer.data.model.SavedRoute) {
    viewModelScope.launch(Dispatchers.IO) {
        // 我们通过寻找匹配名称的实体进行删除
        // （有点取巧，但目前有效，或者我们可以在 DAO 中添加按名称删除的功能）
        val routes = locationRepository.getSavedRoutes().first()
        val entity = routes.find { it.name == route.name }
        if (entity != null) {
            locationRepository.deleteSavedRoute(entity)
        }
    }
}

/** 设置循环模式速度 */

internal fun MainViewModel.setRouteSimMode(mode: SimMode) {
    _uiState.update { it.copy(routeSimMode = mode) }
    rememberEffectiveSpeed()
    syncSpeedToActiveSession()
}

/** 设置自定义速度 (m/s) */

internal fun MainViewModel.setCustomSpeedMs(speed: Double) {
    _uiState.update { it.copy(customSpeedMs = speed.coerceIn(0.1, 100.0)) }
    rememberEffectiveSpeed()
    if (_uiState.value.routeSimMode == SimMode.CUSTOM) syncSpeedToActiveSession()
}

/** 3.0.78：实时调速过渡的步数与步长（10 步 × 120 ms ≈ 1.2 s 走完整段差值）。 */
private const val LIVE_SPEED_STEPS = 10
private const val LIVE_SPEED_STEP_MS = 120L

/** 3.0.78：过渡代次——新的调速请求会作废还在跑的旧过渡循环。 */
private var liveSpeedToken = 0L

/** 3.0.80：实时步频过渡（5 步 × 150 ms ≈ 0.75 s）。不改模块侧——`SensorStepHooker`
 *  在 `baseCadence` 变化处重锚步数，`SystemStepNativeHooker` 走增量积分，两者都天然连续。 */
private const val LIVE_CADENCE_STEPS = 5
private const val LIVE_CADENCE_STEP_MS = 150L

/** 3.0.80：步频过渡代次 + 最近一次真正推给模块的手动步频（连点时应从"实际在跑的值"起手）。 */
private var liveCadenceToken = 0L
private var lastPushedCadence = -1

/**
 * 3.0.77：模拟进行中的「实时调速」。
 *
 * 一次改完模式与数值再同步，避免「先切 CUSTOM 用旧值锚一次、再改数值锚第二次」的抖动。
 * `syncSpeedToActiveSession()` → `MotionController.setSpeedPreset()` 会把已走距离固定成
 * 偏移再按新速度继续，所以位置连续、不会跳。
 *
 * 3.0.78：改成**分步过渡**（10 步 × 120 ms）。一步到位的阶跃虽然位置连续，但速度本身突变
 * （加速度无穷大）；分步后每步只变 `(target-from)/10`，等效加速度 ≈0.4 m/s²，落在真人起步的
 * 0.5~1.5 m/s² 区间内。配合 `RouteEngine` 的 `freshStart` 判定（已有历史距离时不再套起步
 * ramp），彻底消除「调速瞬间速度掉到 0 再爬 3~6 秒」。
 */
internal fun MainViewModel.setLiveSpeed(speedMs: Double) {
    val target = speedMs.coerceIn(0.5, 8.0)
    val st = motionController.state.value
    val live = st.mode == MotionController.Mode.ROUTE || st.mode == MotionController.Mode.MANUAL
    // 起点取「实际正在跑的速度」而不是界面上的目标值：连点「+」时界面已经先跳到上一个目标，
    // 如果拿界面值当起点，实际速度会从还没走到的地方起跳，形成一次阶跃。
    val from = if (live) st.preset.speedMs else getEffectiveSpeedMs()
    _uiState.update { it.copy(routeSimMode = SimMode.CUSTOM, customSpeedMs = target) }

    if (!live || kotlin.math.abs(target - from) < 0.01) {
        rememberEffectiveSpeed()
        syncSpeedToActiveSession()
        return
    }

    val token = ++liveSpeedToken
    viewModelScope.launch {
        for (i in 1..LIVE_SPEED_STEPS) {
            if (token != liveSpeedToken) return@launch
            val v = from + (target - from) * i / LIVE_SPEED_STEPS
            motionController.setSpeedPreset(MotionController.SpeedPreset(SimMode.CUSTOM.name, v))
            if (i < LIVE_SPEED_STEPS) delay(LIVE_SPEED_STEP_MS)
        }
        // 放到过渡结束再刷持久设置：setSpeedPreset() 每步已经把 cadence_speed_m_s 写成该步速度，
        // 步频因此跟着平滑过渡；若一开始就写目标值，步频会比位置早 1.2 秒先到位。
        if (token == liveSpeedToken) rememberEffectiveSpeed()
    }
}

/**
 * 3.0.60：把「当前生效速度」记进持久设置，作为步频通道 `cadence_speed_m_s` 的取值来源。
 *
 * 定点模式没有位移（`speed_m_s` 恒 0，否则位置会从定点漂走），但用户要求「自定义速度也要决定
 * 步频」，所以这里在速度变化时把新值刷进 Xposed 配置——只更新持久设置那一段（含
 * `cadence_speed_m_s`），坐标、路线点等字段原样保留。
 */
private fun MainViewModel.rememberEffectiveSpeed() {
    settingsRepository.lastEffectiveSpeedMs = getEffectiveSpeedMs()
    if (!_uiState.value.isSpoofingActive) return
    viewModelScope.launch {
        // 空 mutate：patchConfig 内部会重新灌入持久化设置，速度通道随之更新
        locationRepository.patchConfig { _ -> }
    }
}

/**
 * 速度修改即时同步到正在运行的会话：路线模式下重新锚定偏移并写入配置
 * （setSpeedPreset 保证位置不跳变），手动模式下摇杆立即按新速度推进。
 * 此前只改界面状态，导致"改了速度不生效，退出重开才生效"。
 */
private fun MainViewModel.syncSpeedToActiveSession() {
    val st = motionController.state.value
    if (st.mode == MotionController.Mode.ROUTE || st.mode == MotionController.Mode.MANUAL) {
        motionController.setSpeedPreset(
            MotionController.SpeedPreset(_uiState.value.routeSimMode.name, getEffectiveSpeedMs())
        )
    }
}

/** 获取实际生效的速度 (m/s) */

private fun MainViewModel.getEffectiveSpeedMs(): Double {
    val state = _uiState.value
    return if (state.routeSimMode == SimMode.CUSTOM) state.customSpeedMs
    else state.routeSimMode.speedMs
}

/** 摇杆推满时的速度；自定义速度未填或为 0 时回退到步行速度，避免摇杆推不动 */
internal fun MainViewModel.joystickMaxSpeedMs(): Float =
    getEffectiveSpeedMs().takeIf { it > 0.0 }?.toFloat() ?: SimMode.WALKING.speedMs.toFloat()

/** 首页地图确认选点 */

internal fun MainViewModel.confirmMapPoint(lat: Double, lng: Double, isDragging: Boolean = false) {
    _uiState.update {
        it.copy(
            latitudeInput = String.format("%.6f", lat),
            longitudeInput = String.format("%.6f", lng),
            mapConfirmedPoint = Pair(lat, lng),
            showCoordinateError = false
        )
    }
    evaluateMockCapabilities()
    val state = _uiState.value
    if (state.isSpoofingActive) {
        settingsRepository.lastSpoofedLat = lat.toString()
        settingsRepository.lastSpoofedLng = lng.toString()
        viewModelScope.launch {
            if (state.mockWifi && !hasLocalWifiWithin50m(lat, lng) && !isDragging) {
                fetchWifiFromWigleSync(lat, lng)
            }
            if (state.mockCell && !hasLocalCellsWithin50m(lat, lng) && !isDragging) {
                fetchCellFromOpenCellIdSync(lat, lng)
            }
            evaluateMockCapabilitiesSuspend(lat, lng)
            val updatedState = _uiState.value
            locationRepository.updateConfig(
                lat = lat,
                lng = lng,
                simMode = "STILL",
                simBearing = 0f,
                startTime = SpoofingState.startTimestamp,
                routePoints = emptyList(),
                isRouteMode = false,
                appCoordinateSystems = updatedState.appCoordinateSystems,
                wifiJson = updatedState.collectedWifiJson,
                cellJson = updatedState.collectedCellJson,
                bluetoothJson = updatedState.collectedBluetoothJson,
                mockWifi = updatedState.mockWifi && updatedState.canMockWifi,
                mockCell = updatedState.mockCell,
                mockBluetooth = updatedState.mockBluetooth && updatedState.canMockBluetooth,
                enableJitter = updatedState.enableJitter,
                enableGlobalNativeSteps = updatedState.enableGlobalNativeSteps
            )
            motionController.onStaticStarted(lat, lng)
        }
    }
}

/** 清除地图选点状态 */

internal fun MainViewModel.setUseRealRoute(use: Boolean) {
    _uiState.update { it.copy(useRealRoute = use) }
}

internal fun MainViewModel.setStopAtDestination(stop: Boolean) {
    _uiState.update { it.copy(stopAtDestination = stop) }
}

internal fun MainViewModel.setRouteLateralDeviation(enable: Boolean) {
    _uiState.update { it.copy(routeLateralDeviation = enable) }
}

internal fun MainViewModel.setEnableStepSimulation(enable: Boolean) {
    _uiState.update { it.copy(enableStepSimulation = enable) }
}

/**
 * 3.0.77：步频可**模拟中**热调。
 *
 * 以前只改界面状态，配置里的 `step_cadence_spm` 要等下次整份重写才更新，所以模拟中拖步频
 * 不生效、必须退出重开。这里在会话进行中直接把字段 patch 进配置（`patchConfig` 只动这两个键，
 * 坐标/路线/速度等原样保留）。Xposed 侧 `SensorStepHooker` 会在步频变化处重新锚定步数基准，
 * 因此总步数连续、不会跳。
 */
internal fun MainViewModel.setStepCadenceSpm(spm: Int) {
    val clamped = spm.coerceIn(60, 240)
    val previousUi = _uiState.value.stepCadenceSpm
    _uiState.update { it.copy(stepCadenceSpm = clamped) }
    if (!_uiState.value.isSpoofingActive) return

    // 自动步频下这个值只是「切手动时要用的目标」，不参与计算，直接写即可。
    // 但仍要记成 lastPushedCadence：切到手动后模块立刻用这个值生效，
    // 下一次拖动必须从这里起手，否则会先跳回更早的手动值（两次阶跃）。
    if (_uiState.value.isAutoCadence) {
        lastPushedCadence = clamped
        viewModelScope.launch {
            locationRepository.patchConfig { it.put("step_cadence_spm", clamped) }
        }
        return
    }

    // 3.0.80：从「实际正在跑的手动步频」起手，而不是界面值。连点时界面已经跳到上一个目标，
    // 若从界面值起手，实际步频会阶跃（与 3.0.78 修掉的调速 bug 同源）。
    val from = if (lastPushedCadence in 60..240) lastPushedCadence else previousUi
    if (kotlin.math.abs(clamped - from) < 1) {
        lastPushedCadence = clamped
        viewModelScope.launch {
            locationRepository.patchConfig { it.put("step_cadence_spm", clamped) }
        }
        return
    }

    val token = ++liveCadenceToken
    viewModelScope.launch {
        for (i in 1..LIVE_CADENCE_STEPS) {
            if (token != liveCadenceToken) return@launch
            val v = from + (clamped - from) * i / LIVE_CADENCE_STEPS
            lastPushedCadence = v
            locationRepository.patchConfig { it.put("step_cadence_spm", v) }
            if (i < LIVE_CADENCE_STEPS) delay(LIVE_CADENCE_STEP_MS)
        }
    }
}

internal fun MainViewModel.setIsAutoCadence(auto: Boolean) {
    _uiState.update { it.copy(isAutoCadence = auto) }
    if (!_uiState.value.isSpoofingActive) return
    // 3.0.80：切到自动时作废还在跑的手动步频过渡，否则它会把手动值继续写回配置
    if (auto) {
        liveCadenceToken++
        lastPushedCadence = -1
    } else {
        // 3.0.80：切手动时模块立刻改用 step_cadence_spm（就是此刻界面上的值），
        // 下一次拖动必须从这里起手，否则会先跳回更早的手动值再过渡（两次阶跃）。
        lastPushedCadence = _uiState.value.stepCadenceSpm
    }
    viewModelScope.launch {
        locationRepository.patchConfig { it.put("is_auto_cadence", auto) }
    }
}

/**
 * 开始路线模拟。
 * - 手动模式：路线以暂停状态开始并自动打开悬浮摇杆，摇杆自由移动，点"开始"后沿路线前进。
 * - 循环模式：启动 spoofing，自动沿路线点按速度移动，到终点后反向循环。
 */

internal fun MainViewModel.startRoutePlanning() {
    val state = _uiState.value
    if (state.isContinuousScanning || state.isStoppingCollection) {
        android.widget.Toast.makeText(
            context,
            context.getString(com.vincenthzr.locationspoofer.ui.R.string.disable_continuous_scan_route_first),
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return
    }
    if (state.routePoints.size < 2) return
    // 手动模式完全靠悬浮摇杆操作，没有悬浮窗权限就不启动，免得路线停在起点无法控制
    if (state.routeRunMode == RouteRunMode.MANUAL && !ensureOverlayPermission()) return

    if (state.useRealRoute) {
        _uiState.update { it.copy(isFetchingRoute = true) }
        fetchRealRouteAndStart(state.routePoints, state)
    } else {
        startSimulationWithPoints(state.routePoints, state)
    }
}

private fun MainViewModel.fetchRealRouteAndStart(points: List<RoutePoint>, state: AppState) {
    viewModelScope.launch(Dispatchers.IO) {
        try {
            com.amap.api.services.core.ServiceSettings.updatePrivacyShow(context, true, true)
            com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(context, true)

            val routeSearch = com.amap.api.services.route.RouteSearch(context)
            val allRealPoints = mutableListOf<RoutePoint>()
            var hasError = false

            for (i in 0 until points.size - 1) {
                // 从起点到终点，中间点作为途经点
                val start = com.amap.api.services.core.LatLonPoint(points[i].lat, points[i].lng)
                val end =
                    com.amap.api.services.core.LatLonPoint(points[i + 1].lat, points[i + 1].lng)
                val fromAndTo = com.amap.api.services.route.RouteSearch.FromAndTo(start, end)

                // 创建驾车路线查询 (0: 速度优先，不考虑路况)
                val query = com.amap.api.services.route.RouteSearch.DriveRouteQuery(
                    fromAndTo,
                    com.amap.api.services.route.RouteSearch.DrivingDefault,
                    null,
                    null,
                    ""
                )

                val result = routeSearch.calculateDriveRoute(query)
                if (result != null && result.paths.isNotEmpty()) {
                    val path = result.paths[0]
                    val segmentPoints = mutableListOf<RoutePoint>()
                    val stepEndIndices = mutableListOf<Int>()
                    for (step in path.steps) {
                        for (polyline in step.polyline) {
                            segmentPoints.add(
                                RoutePoint(
                                    polyline.latitude,
                                    polyline.longitude,
                                    0.0
                                )
                            )
                        }
                        if (segmentPoints.isNotEmpty()) {
                            stepEndIndices.add(segmentPoints.size - 1)
                        }
                    }
                    val trafficLights = path.totalTrafficlights
                    if (trafficLights > 0 && stepEndIndices.isNotEmpty()) {
                        stepEndIndices.shuffled().take(trafficLights).forEach { idx ->
                            segmentPoints[idx] = segmentPoints[idx].copy(waitSec = 15.0)
                        }
                    }
                    allRealPoints.addAll(segmentPoints)
                } else {
                    hasError = true
                    break
                }
            }

            if (!hasError && allRealPoints.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(isFetchingRoute = false) }
                    startSimulationWithPoints(allRealPoints, state)
                }
            } else {
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(isFetchingRoute = false) }
                    android.widget.Toast.makeText(
                        context,
                        context.getString(R.string.route_plan_failed_fallback_straight),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    startSimulationWithPoints(points, state)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(isFetchingRoute = false) }
                var msg = context.getString(R.string.route_request_exception, e.message ?: "")
                if (e is com.amap.api.services.core.AMapException) {
                    val errCode = e.errorCode
                    val errMsg = e.errorMessage ?: ""
                    msg = context.getString(R.string.amap_api_exception_format, errCode, errMsg)
                    if (errCode == 10003 || errCode == 10012 || errCode == 10013 || errCode == 1800 || errCode == 18000 ||
                        errMsg.contains("额度") || errMsg.contains("limit", ignoreCase = true)
                    ) {
                        msg = context.getString(R.string.amap_quota_exhausted_fallback_format, errMsg)
                    }
                }
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG)
                    .show()
                startSimulationWithPoints(points, state)
            }
        }
    }
}

private fun MainViewModel.startSimulationWithPoints(pointsToRun: List<RoutePoint>, state: AppState) {
    // 3.0.80：新会话要重置步频过渡基准，否则会拿上一条路线的手动步频当起手值，第一次拖动就阶跃
    lastPushedCadence = -1
    val isLoop = _uiState.value.routeRunMode == RouteRunMode.LOOP
    // 无缝切入：自动模式下若固定点模拟正在进行且当前位置离路线起点较远，
    // 把当前位置拼为路线首点——位置从当前点平滑走到原路线起点再沿路线前进，
    // 目标 App 不会看到瞬移；手动模式已有"走回起点"逻辑（returning 分支），不拼。
    val effectivePoints = if (isLoop && state.isSpoofingActive) {
        val here = com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(
            SpoofingState.latitude, SpoofingState.longitude
        )
        val origin = com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(
            pointsToRun.first().lat, pointsToRun.first().lng
        )
        val gapM = com.vincenthzr.locationspoofer.utils.GeoMath.distance(here, origin)
        if (gapM > SEAMLESS_APPROACH_MIN_M) {
            listOf(RoutePoint(here.lat, here.lng)) + pointsToRun
        } else {
            pointsToRun
        }
    } else {
        pointsToRun
    }
    val startPoint = effectivePoints.first()
    routeArrivedHandled = false

    _uiState.update {
        it.copy(
            latitudeInput = String.format("%.6f", startPoint.lat),
            longitudeInput = String.format("%.6f", startPoint.lng),
            routePlanStage = RoutePlanStage.RUNNING,
            routePoints = effectivePoints
        )
    }

    val now = System.currentTimeMillis()
    val speed = getEffectiveSpeedMs()

    SpoofingState.startTimestamp = now
    SpoofingState.latitude = startPoint.lat
    SpoofingState.longitude = startPoint.lng
    SpoofingState.simBearing = 0f

    viewModelScope.launch {
        // 配置必须来自路线起点，避免将此前地图位置的环境数据带入模拟。
        val records = environmentRecordsAt(startPoint.lat, startPoint.lng)
        val (wifi, cell, bluetooth) = locationToJson(records, startPoint.lat, startPoint.lng)
        _uiState.update { it.copy(collectedWifiJson = wifi, collectedCellJson = cell, collectedBluetoothJson = bluetooth) }
        val startOk = runCatching {
            locationRepository.startSpoofing(
                context,
                startPoint.lat,
                startPoint.lng,
                if (isLoop) _uiState.value.routeSimMode.name else "STILL",
                0f,
                now,
                effectivePoints,
                isLoop,
                _uiState.value.appCoordinateSystems,
                _uiState.value.collectedWifiJson,
                _uiState.value.collectedCellJson,
                _uiState.value.collectedBluetoothJson,
                _uiState.value.mockWifi,
                _uiState.value.mockCell,
                _uiState.value.mockBluetooth,
                _uiState.value.enableJitter,
                speedMs = speed,
                stopAtDestination = _uiState.value.stopAtDestination,
                enableStepSimulation = _uiState.value.enableStepSimulation,
                stepCadenceSpm = _uiState.value.stepCadenceSpm,
                isAutoCadence = _uiState.value.isAutoCadence,
                enableGlobalNativeSteps = _uiState.value.enableGlobalNativeSteps
            )
        }.onFailure {
            android.util.Log.e("LocationSpoofer", "startSpoofing (route) failed", it)
            val msg = if (it.message == "physical_route_recording_active")
                context.getString(com.vincenthzr.locationspoofer.ui.R.string.physical_route_stop_recording_first)
            else it.message ?: "start route simulation failed"
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        }.isSuccess
        if (!startOk) return@launch
        val preset = MotionController.SpeedPreset(_uiState.value.routeSimMode.name, joystickMaxSpeedMs().toDouble())
        // 平滑路线：种子与 start_timestamp 同源（Xposed 端缺省回退值一致），显式写入保证暂停/续跑携带
        val lateral = _uiState.value.routeLateralDeviation
        val lateralSeed = now
        locationRepository.patchConfig { json ->
            json.put("route_lateral_deviation", lateral)
            json.put("route_lateral_seed", lateralSeed)
        }
        // 手动模式同样加载路线，只是以暂停状态开始、由悬浮摇杆控制，点"开始"后沿路线前进
        motionController.onRouteStarted(
            effectivePoints, preset, _uiState.value.stopAtDestination, now,
            startPaused = !isLoop,
            lateralDeviation = lateral,
            lateralSeed = lateralSeed
        )
        // 悬浮摇杆只在手动模式下出现；停止模拟后它会随 MotionController 结束会话自行关闭
        if (!isLoop) locationRepository.setFloatingJoystickVisible(context, true)
        _uiState.update {
            it.copy(isSpoofingActive = true)
        }
    }
}

/** 停止路线模拟，重置所有状态 */

internal fun MainViewModel.cancelRoutePlanning() {
    _uiState.update {
        it.copy(
            routePlanStage = RoutePlanStage.IDLE,
            routePoints = emptyList(),
            routeRunMode = RouteRunMode.LOOP
        )
    }
}

internal fun MainViewModel.stopRoutePlanning() {
    settingsRepository.isSpoofingActive = false
    locationSyncJob?.cancel()
    locationSyncJob = null
    motionController.onStopped()
    environmentUpdateJob?.cancel()
    viewModelScope.launch {
        locationRepository.stopSpoofing(context)
        _uiState.update {
            it.copy(
                isSpoofingActive = false,
                routePlanStage = RoutePlanStage.IDLE,
                routePoints = emptyList(),
                routeRunMode = RouteRunMode.LOOP
            )
        }
    }
}

// 保存位置
internal fun MainViewModel.saveCurrentLocation(name: String) {
    val lng = _uiState.value.longitudeInput.toDoubleOrNull() ?: return
    val lat = _uiState.value.latitudeInput.toDoubleOrNull() ?: return
    val state = _uiState.value
    settingsRepository.addSavedLocation(
        SavedLocation(
            name,
            lat,
            lng,
            state.collectedWifiJson,
            state.collectedCellJson,
            // 此前漏了这一段，导致从定位页保存的收藏点丢失蓝牙指纹
            state.collectedBluetoothJson
        )
    )
    _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

/** 与卡片标题（LocalDataItem.primaryTitle）保持一致的取名优先级：地名优先，其次备注——
 *  否则收藏成功的 Toast 报的名字会和用户在列表上看到的标题对不上。 */

private fun MainViewModel.resolveFavoriteName(record: com.vincenthzr.locationspoofer.data.db.CompleteLocation): String {
    val lat = record.location.lat
    val lng = record.location.lng
    return when {
        record.location.placeName.isNotBlank() -> record.location.placeName
        record.location.remark.isNotBlank() -> record.location.remark
        else -> String.format(Locale.US, "(%.5f, %.5f)", lat, lng)
    }
}

/** 串行化收藏切换：避免短时间内两次点击的"判断是否已收藏"互相在对方写入落盘前读取，
 *  导致本该互相抵消的两次操作都走进同一个分支。 */

/**
 * 收藏/取消收藏一条采集记录。"本地采集数据源"弹窗和"管理采集数据"页共用同一个入口，
 * 避免两处各自维护一份几乎相同的逻辑而互相漂移。
 */
internal fun MainViewModel.toggleCollectedLocationFavorite(
    locationId: Long,
    onResult: (FavoriteToggleResult) -> Unit
) {
    viewModelScope.launch {
        favoriteToggleMutex.withLock {
            val record = withContext(Dispatchers.IO) {
                environmentDao.getCompleteLocationById(locationId)
            }
            if (record == null) {
                onResult(FavoriteToggleResult.Failed)
                return@withLock
            }

            val lat = record.location.lat
            val lng = record.location.lng
            // 优先按来源 id 关联：这样即便之后编辑了这条采集点的坐标，依然认得出
            // "这是同一条"，不会静默失联。只有老版本写入、没有 sourceLocationId 的
            // 收藏才退回按坐标匹配。删除时会精确匹配 sourceLocationId 或
            // name+lat+lng（见 SettingsManager.isSameSavedLocation），不会波及
            // 同坐标下其他名字/其他来源的收藏。
            val existing = settingsRepository.getSavedLocations().firstOrNull {
                it.sourceLocationId == locationId ||
                    (it.sourceLocationId == null && it.lat == lat && it.lng == lng)
            }

            if (existing != null) {
                settingsRepository.removeSavedLocation(existing)
                _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
                onResult(FavoriteToggleResult.Removed(existing.name))
            } else {
                val name = resolveFavoriteName(record)
                val (wifiJson, cellJson, btJson) = locationToJson(listOf(record), lat, lng)
                settingsRepository.addSavedLocation(
                    SavedLocation(name, lat, lng, wifiJson, cellJson, btJson, sourceLocationId = locationId)
                )
                _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
                onResult(FavoriteToggleResult.Added(name))
            }
        }
    }
}

/**
 * 编辑采集点坐标后，同步更新它对应的收藏记录坐标（按 sourceLocationId 关联），
 * 避免收藏因为坐标变了而找不到关联、变成孤儿数据。老版本收藏（没有 sourceLocationId）
 * 本来就是按坐标关联的独立快照，不受这次编辑影响，这里也不会去动它们。
 */

internal fun MainViewModel.syncFavoriteCoordinateIfExists(locationId: Long, newLat: Double, newLng: Double) {
    val existing = settingsRepository.getSavedLocations()
        .firstOrNull { it.sourceLocationId == locationId } ?: return
    if (existing.lat == newLat && existing.lng == newLng) return
    settingsRepository.removeSavedLocation(existing)
    settingsRepository.addSavedLocation(existing.copy(lat = newLat, lng = newLng))
    _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

internal fun MainViewModel.parseWifiCount(wifiJson: String?): Int {
    if (wifiJson.isNullOrBlank()) return 0
    return try {
        val obj = org.json.JSONObject(wifiJson)
        val nearbyCount = obj.optJSONArray("nearbyWifi")?.length() ?: 0
        val connectedCount = if (obj.optBoolean("isConnected", false) && !obj.isNull("connectedWifi")) 1 else 0
        nearbyCount + connectedCount
    } catch (e: Exception) {
        try {
            org.json.JSONArray(wifiJson).length()
        } catch (e2: Exception) {
            0
        }
    }
}

internal fun MainViewModel.loadSavedLocation(loc: SavedLocation) {
    val wifiCount = parseWifiCount(loc.wifiJson)
    _uiState.update {
        it.copy(
            latitudeInput = String.format(java.util.Locale.US, "%.6f", loc.lat),
            longitudeInput = String.format(java.util.Locale.US, "%.6f", loc.lng),
            collectedWifiJson = loc.wifiJson,
            collectedCellJson = loc.cellJson,
            wifiApCount = wifiCount,
            wifiLoadStatus = if (wifiCount > 0) com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.DONE else com.vincenthzr.locationspoofer.data.model.WifiLoadStatus.IDLE
        )
    }
}

internal fun MainViewModel.removeSavedLocation(location: SavedLocation) {
    settingsRepository.removeSavedLocation(location)
    _uiState.update { it.copy(savedLocations = settingsRepository.getSavedLocations()) }
}

internal fun MainViewModel.addSavedRoute(name: String) {
    val points = _uiState.value.routePoints
    if (points.size >= 2) {
        settingsRepository.addSavedRoute(
            com.vincenthzr.locationspoofer.data.model.SavedRoute(
                name,
                points
            )
        )
        _uiState.update { it.copy(savedRoutes = settingsRepository.getSavedRoutes()) }
    }
}

internal fun MainViewModel.removeSavedRoute(route: com.vincenthzr.locationspoofer.data.model.SavedRoute) {
    settingsRepository.removeSavedRoute(route)
    _uiState.update { it.copy(savedRoutes = settingsRepository.getSavedRoutes()) }
}

internal fun MainViewModel.loadSavedRoute(route: com.vincenthzr.locationspoofer.data.model.SavedRoute) {
    _uiState.update {
        it.copy(
            routePoints = route.points,
            routePlanStage = com.vincenthzr.locationspoofer.data.model.RoutePlanStage.READY
        )
    }
}

// 搜索


// 内部工具

/**
 * 路线播放、摇杆（包括悬浮窗摇杆）移动时由进程级 MotionController 推进位置，
 * 这里把位置同步到界面，并按移动距离刷新周边环境数据；悬浮窗切换的速度档位也同步回界面。
 */
internal fun MainViewModel.observeMotionController() {
    viewModelScope.launch {
        motionController.state.collect { st ->
            if (!st.active) return@collect
            if (st.mode == MotionController.Mode.ROUTE || st.mode == MotionController.Mode.MANUAL) {
                updatePosition(st.lat, st.lng, st.bearing)
            }
            // 无缝切回：路线到达终点（开了"到达后停下"）后自动归位为定点模拟，
            // 全程 active 不中断，目标 App 只看到"减速停在终点后静止"
            if (st.routeArrived && !routeArrivedHandled) {
                routeArrivedHandled = true
                onRouteArrivedDestination(st.lat, st.lng, st.bearing)
            }
            val simMode = SimMode.entries.firstOrNull { it.name == st.preset.name }
            if (simMode != null && simMode != _uiState.value.routeSimMode) {
                _uiState.update { it.copy(routeSimMode = simMode) }
            }
        }
    }
}

/** 路线到达终点：把配置切回定点模拟（终点处），UI 回到规划态，模拟不中断 */
private fun MainViewModel.onRouteArrivedDestination(lat: Double, lng: Double, bearing: Float) {
    val now = System.currentTimeMillis()
    SpoofingState.startTimestamp = now
    viewModelScope.launch {
        val state = _uiState.value
        locationRepository.updateConfig(
            lat = lat,
            lng = lng,
            simMode = "STILL",
            simBearing = bearing,
            startTime = now,
            routePoints = emptyList(),
            isRouteMode = false,
            appCoordinateSystems = state.appCoordinateSystems,
            wifiJson = state.collectedWifiJson,
            cellJson = state.collectedCellJson,
            bluetoothJson = state.collectedBluetoothJson,
            mockWifi = state.mockWifi && state.canMockWifi,
            mockCell = state.mockCell,
            mockBluetooth = state.mockBluetooth && state.canMockBluetooth,
            enableJitter = state.enableJitter,
            // 到达终点后人是静止的：冻结步频（否则注入引擎按 autoCadence(0)=95 步/分继续涨步数，
            // 位移为 0 而步数狂涨是校园跑类 App 的经典检测向量）。下次开跑由 startSpoofing 重新写入 true。
            enableStepSimulation = false,
            enableGlobalNativeSteps = state.enableGlobalNativeSteps
        )
        motionController.onStaticStarted(lat, lng)
        _uiState.update {
            it.copy(
                routePlanStage = RoutePlanStage.IDLE,
                latitudeInput = String.format("%.6f", lat),
                longitudeInput = String.format("%.6f", lng),
                isSpoofingActive = true
            )
        }
        android.widget.Toast.makeText(
            context,
            context.getString(R.string.route_arrived_switched_toast),
            android.widget.Toast.LENGTH_LONG
        ).show()
    }
}

/** 更新当前模拟位置到 UI 和 SpoofingState */
private fun MainViewModel.updatePosition(lat: Double, lng: Double, bearing: Float) {
    _uiState.update {
        it.copy(
            latitudeInput = String.format("%.6f", lat),
            longitudeInput = String.format("%.6f", lng),
            simBearing = bearing,
            showCoordinateError = false
        )
    }
    SpoofingState.latitude = lat
    SpoofingState.longitude = lng
    SpoofingState.simBearing = bearing

    // 检查是否需要查询数据库（例如：自上次查询以来移动了超过 20 米）
    val dLat = Math.toRadians(lat - lastDbQueryLat)
    val dLng = Math.toRadians(lng - lastDbQueryLng)
    val a = kotlin.math.sin(dLat / 2).let { it * it } + kotlin.math.cos(
        Math.toRadians(lastDbQueryLat)
    ) * kotlin.math.cos(Math.toRadians(lat)) * kotlin.math.sin(dLng / 2).let { it * it }
    val distance =
        2 * 6378137.0 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))

    val coveredRouteId = com.vincenthzr.locationspoofer.data.model.CollectionRouteMatcher.routeAt(
        collectionRoutes.value,
        com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(lat, lng),
        _uiState.value.selectedCollectionRouteId
    )?.route?.id
    // 跨越路线边界立即切换环境；沿途仍按 20 米刷新附近样本。
    if (distance > 20.0 || coveredRouteId != lastEnvironmentRouteId) {
        lastEnvironmentRouteId = coveredRouteId
        lastDbQueryLat = lat
        lastDbQueryLng = lng

        environmentUpdateJob?.cancel()
        environmentUpdateJob = viewModelScope.launch {
            val records = environmentRecordsAt(lat, lng)
            val jsons = locationToJson(records, lat, lng)
            locationRepository.updateEnvironment(jsons.first, jsons.second, jsons.third)
        }
    }
}

private fun MainViewModel.haversineMeters(a: RoutePoint, b: RoutePoint): Double {
    val R = 6378137.0
    val lat1 = Math.toRadians(a.lat);
    val lat2 = Math.toRadians(b.lat)
    val dLat = Math.toRadians(b.lat - a.lat);
    val dLng = Math.toRadians(b.lng - a.lng)
    val h = kotlin.math.sin(dLat / 2).let { it * it } +
            kotlin.math.cos(lat1) * kotlin.math.cos(lat2) * kotlin.math.sin(dLng / 2)
        .let { it * it }
    return 2 * R * kotlin.math.atan2(kotlin.math.sqrt(h), kotlin.math.sqrt(1 - h))
}

private fun MainViewModel.bearingBetween(from: RoutePoint, to: RoutePoint): Double {
    val lat1 = Math.toRadians(from.lat)
    val lat2 = Math.toRadians(to.lat)
    val dLng = Math.toRadians(to.lng - from.lng)
    val x = kotlin.math.sin(dLng) * kotlin.math.cos(lat2)
    val y = kotlin.math.cos(lat1) * kotlin.math.sin(lat2) -
            kotlin.math.sin(lat1) * kotlin.math.cos(lat2) * kotlin.math.cos(dLng)
    return (Math.toDegrees(kotlin.math.atan2(x, y)) + 360) % 360
}
