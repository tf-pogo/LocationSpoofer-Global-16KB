package com.vincenthzr.locationspoofer.data.repository

import com.vincenthzr.locationspoofer.data.model.SavedLocation
import com.vincenthzr.locationspoofer.data.model.SavedRoute
import com.vincenthzr.locationspoofer.utils.SettingsManager

class SettingsRepository(private val settingsManager: SettingsManager) {

    fun getSavedLocations(): List<SavedLocation> = settingsManager.getSavedLocations()

    fun setSavedLocations(locations: List<SavedLocation>) = settingsManager.saveLocationList(locations)

    fun addSavedLocation(location: SavedLocation) = settingsManager.addSavedLocation(location)

    fun removeSavedLocation(location: SavedLocation) = settingsManager.removeSavedLocation(location)

    fun getSavedRoutes(): List<SavedRoute> = settingsManager.getSavedRoutes()

    fun addSavedRoute(route: SavedRoute) = settingsManager.addSavedRoute(route)

    fun removeSavedRoute(route: SavedRoute) = settingsManager.removeSavedRoute(route)

    fun isLanguageSet(): Boolean = settingsManager.isLanguageSet

    fun setLanguageSet(value: Boolean) {
        settingsManager.isLanguageSet = value
    }

    fun getLanguage(): String = settingsManager.language

    fun setLanguage(value: String) {
        settingsManager.language = value
    }

    fun getAmapApiKey(): String = settingsManager.amapApiKey

    fun setAmapApiKey(value: String) {
        settingsManager.amapApiKey = value
    }

    fun getBaiduApiKey(): String = settingsManager.baiduApiKey

    fun setBaiduApiKey(value: String) {
        settingsManager.baiduApiKey = value
    }

    fun getGoogleApiKey(): String = settingsManager.googleApiKey

    fun setGoogleApiKey(value: String) {
        settingsManager.googleApiKey = value
    }

    fun getWigleApiToken(): String = settingsManager.wigleApiToken

    fun setWigleApiToken(value: String) {
        settingsManager.wigleApiToken = value
    }

    fun getOpencellidApiToken(): String = settingsManager.opencellidApiToken

    fun setOpencellidApiToken(value: String) {
        settingsManager.opencellidApiToken = value
    }

    fun getMapType(): String = settingsManager.mapType

    fun setMapType(value: String) {
        settingsManager.mapType = value
    }

    fun getMapEngine(): String = settingsManager.mapEngine

    fun setMapEngine(value: String) {
        settingsManager.mapEngine = value
    }

    fun getBottomBarStyle(): String = settingsManager.bottomBarStyle

    fun setBottomBarStyle(value: String) {
        settingsManager.bottomBarStyle = value
    }

    fun getRootSolution(): String = settingsManager.rootSolution

    fun setRootSolution(value: String) {
        settingsManager.rootSolution = value
    }

    fun getVendorOverride(): String = settingsManager.vendorOverride

    fun setVendorOverride(value: String) {
        settingsManager.vendorOverride = value
    }

    var debugDumpSystemServices: Boolean
        get() = settingsManager.debugDumpSystemServices
        set(value) {
            settingsManager.debugDumpSystemServices = value
        }

    fun getIgnoredVersion(): String = settingsManager.ignoredVersion

    fun setIgnoredVersion(value: String) {
        settingsManager.ignoredVersion = value
    }

    fun getAppCoordinateSystems(): Map<String, String> = settingsManager.getAppCoordinateSystems()

    fun setAppCoordinateSystems(map: Map<String, String>) =
        settingsManager.setAppCoordinateSystems(map)

    fun getSystemHookPackages(): Set<String> = settingsManager.getSystemHookPackages()

    fun setSystemHookPackages(packages: Set<String>) =
        settingsManager.setSystemHookPackages(packages)

    var isSystemHookGlobalMode: Boolean
        get() = settingsManager.isSystemHookGlobalMode
        set(value) {
            settingsManager.isSystemHookGlobalMode = value
        }

    var forceLocationEnabled: Boolean
        get() = settingsManager.forceLocationEnabled
        set(value) { settingsManager.forceLocationEnabled = value }

    var isSpoofingActive: Boolean
        get() = settingsManager.isSpoofingActive
        set(value) {
            settingsManager.isSpoofingActive = value
        }

    var lastSpoofedLat: String
        get() = settingsManager.lastSpoofedLat
        set(value) {
            settingsManager.lastSpoofedLat = value
        }

    var lastSpoofedLng: String
        get() = settingsManager.lastSpoofedLng
        set(value) {
            settingsManager.lastSpoofedLng = value
        }

    var mockWifi: Boolean
        get() = settingsManager.mockWifi
        set(value) {
            settingsManager.mockWifi = value
        }

    var mockCell: Boolean
        get() = settingsManager.mockCell
        set(value) {
            settingsManager.mockCell = value
        }

    var mockBluetooth: Boolean
        get() = settingsManager.mockBluetooth
        set(value) {
            settingsManager.mockBluetooth = value
        }

    var enableJitter: Boolean
        get() = settingsManager.enableJitter
        set(value) {
            settingsManager.enableJitter = value
        }

    var restartAppsOnSpoof: Boolean
        get() = settingsManager.restartAppsOnSpoof
        set(value) {
            settingsManager.restartAppsOnSpoof = value
        }

    var altitude: String
        get() = settingsManager.altitude
        set(value) {
            settingsManager.altitude = value
        }

    var altitudeVariationM: Int
        get() = settingsManager.altitudeVariationM
        set(value) {
            settingsManager.altitudeVariationM = value
        }

    var realismLevel: Int
        get() = settingsManager.realismLevel
        set(value) {
            settingsManager.realismLevel = value
        }

    var speedFluctuationPct: Int
        get() = settingsManager.speedFluctuationPct
        set(value) {
            settingsManager.speedFluctuationPct = value
        }

    var gaitTemplate: String
        get() = settingsManager.gaitTemplate
        set(value) {
            settingsManager.gaitTemplate = value
        }

    var useGaitTemplate: Boolean
        get() = settingsManager.useGaitTemplate
        set(value) {
            settingsManager.useGaitTemplate = value
        }

    var enableGlobalNativeSteps: Boolean
        get() = settingsManager.enableGlobalNativeSteps
        set(value) {
            settingsManager.enableGlobalNativeSteps = value
        }

    /** 3.0.59：全局原生步频安全模式（off / probe / rewrite），只在 enableGlobalNativeSteps 开启时生效 */
    var stepNativeMode: String
        get() = settingsManager.stepNativeMode
        set(value) {
            settingsManager.stepNativeMode = value
        }

    /** 3.0.59：崩溃保护一键复位（一次性标记，由模块侧消费后自动清除） */
    var stepNativeGuardReset: Boolean
        get() = settingsManager.stepNativeGuardReset
        set(value) {
            settingsManager.stepNativeGuardReset = value
        }

    /**
     * 3.0.62：静止/定点时是否也涨步数，默认 false。
     * 由 Lead 在 ConfigManager.putPersistentSettings 里写进框架配置（键 step_grow_when_still），
     * 这里只负责把界面上的选择落到 SharedPreferences。
     */
    var stepGrowWhenStill: Boolean
        get() = settingsManager.stepGrowWhenStill
        set(value) {
            settingsManager.stepGrowWhenStill = value
        }

    /** 3.0.60：最近一次生效的模拟速度，只用于让步频跟随「自定义速度」（写入配置的 cadence_speed_m_s） */
    var lastEffectiveSpeedMs: Double
        get() = settingsManager.lastEffectiveSpeedMs
        set(value) {
            settingsManager.lastEffectiveSpeedMs = value
        }

    var keepLastMapPosition: Boolean
        get() = settingsManager.keepLastMapPosition
        set(value) {
            settingsManager.keepLastMapPosition = value
        }

    /** 最后一次选定的地图位置（GCJ-02），未保存过时返回 null */
    fun getLastMapPosition(): Pair<String, String>? {
        val lat = settingsManager.lastMapLat
        val lng = settingsManager.lastMapLng
        return if (lat.isNotBlank() && lng.isNotBlank()) lat to lng else null
    }

    fun setLastMapPosition(lat: String, lng: String) {
        settingsManager.lastMapLat = lat
        settingsManager.lastMapLng = lng
    }

    var satelliteCount: String
        get() = settingsManager.satelliteCount
        set(value) {
            settingsManager.satelliteCount = value
        }

    var checkBetaUpdates: Boolean
        get() = settingsManager.checkBetaUpdates
        set(value) {
            settingsManager.checkBetaUpdates = value
        }
}
