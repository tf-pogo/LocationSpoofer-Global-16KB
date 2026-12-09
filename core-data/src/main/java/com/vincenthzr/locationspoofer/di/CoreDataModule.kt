package com.vincenthzr.locationspoofer.di

import android.os.SystemClock
import com.vincenthzr.locationspoofer.data.db.AppDatabase
import com.vincenthzr.locationspoofer.data.db.SavedRouteDao
import com.vincenthzr.locationspoofer.data.db.SavedRouteEntity
import com.vincenthzr.locationspoofer.data.model.SavedRoute
import com.vincenthzr.locationspoofer.data.recording.AtomicPhysicalRouteDraftStorage
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteRecorder
import com.vincenthzr.locationspoofer.data.motion.ConfigMotionSink
import com.vincenthzr.locationspoofer.data.motion.MotionController
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.data.repository.LocationRepository
import com.vincenthzr.locationspoofer.data.repository.SettingsRepository
import com.vincenthzr.locationspoofer.data.repository.WifiRepository
import com.vincenthzr.locationspoofer.utils.ConfigManager
import com.vincenthzr.locationspoofer.utils.EnvironmentScanner
import com.vincenthzr.locationspoofer.utils.LSPosedManager
import com.vincenthzr.locationspoofer.utils.OpenCellIdClient
import com.vincenthzr.locationspoofer.utils.RootManager
import com.vincenthzr.locationspoofer.utils.SettingsManager
import com.vincenthzr.locationspoofer.utils.WigleClient
import com.vincenthzr.locationspoofer.data.repository.HookStatusRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.json.JSONArray
import org.json.JSONObject
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val coreDataModule = module {
    single { RootManager() }
    single { ConfigManager(androidContext(), get()) }
    single { LSPosedManager() }
    single { SettingsManager(androidContext()) }
    single { EnvironmentScanner(androidContext()) }

    single { WigleClient() }
    single { OpenCellIdClient() }
    single { WifiRepository(get()) }

    // 实际路线录制：必须是 single —— 前台录制 Service 与界面/仓库共享同一个状态机。
    // 保存时把 WGS84 草稿点转成旧版全链路使用的 GCJ-02 后写库，并同步进"收藏路线"列表。
    single {
        val savedRouteDao = get<SavedRouteDao>()
        val settings = get<SettingsManager>()
        PhysicalRouteRecorder(
            storage = AtomicPhysicalRouteDraftStorage(androidContext()),
            saveRecordedRoute = { name, points ->
                val arr = JSONArray()
                points.forEach { p ->
                    arr.put(JSONObject().apply {
                        put("lat", p.lat)
                        put("lng", p.lng)
                    })
                }
                savedRouteDao.insertSavedRoute(
                    SavedRouteEntity(
                        name = name,
                        pointsJson = arr.toString(),
                        recorded = true
                    )
                )
                settings.addSavedRoute(SavedRoute(name, points))
            },
            simulation = { SpoofingState.isActive },
            millis = SystemClock::elapsedRealtime,
            nanos = SystemClock::elapsedRealtimeNanos,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            // 显式注入命令通道，避免状态机内部回退到全局 Koin 查找
            sendCommand = { command ->
                get<com.vincenthzr.locationspoofer.data.recording.PhysicalRouteServiceController>()
                    .send(androidContext(), command)
            }
        )
    }

    single { LocationRepository(get(), get(), get(), get(), get(), get(), get()) }
    single { SettingsRepository(get()) }
    single { HookStatusRepository(get()) }
    single {
        val settings = get<SettingsManager>()
        MotionController(
            sink = ConfigMotionSink(get(), get()),
            realismParams = {
                (SpoofingState.realismLevel.takeIf { it >= 0 } ?: settings.realismLevel) to
                    (SpoofingState.speedFluctuationPct.takeIf { it >= 0 } ?: settings.speedFluctuationPct)
            }
        )
    }

    single { AppDatabase.getDatabase(androidContext()) }
    single { get<AppDatabase>().environmentDao() }
    single { get<AppDatabase>().savedRouteDao() }
}
