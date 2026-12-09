package com.vincenthzr.locationspoofer.data.recording

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 实际路线录制的对外相位。
 *
 * 与 3.0.20 一致：`IDLE` 无草稿；`RECORDING` 采样中；`PAUSED` 暂停但仍持有草稿；
 * `FINISHED` 已结束、等待命名保存（草稿 `finished = true`）。
 */
enum class PhysicalRoutePhase {
    IDLE,
    RECORDING,
    PAUSED,
    FINISHED,
}

/**
 * 跨进程命令。录制的真正状态机常驻宿主进程，界面通过启动/绑定前台服务下发这些命令，
 * 服务把命令交回同一个 [PhysicalRouteRecorder] 实例执行。
 */
enum class PhysicalRouteCommand {
    START,
    RESUME,
    PAUSE,
    FINISH,
}

/**
 * 录制过程中的提示 / 降级原因。
 *
 * 顺序与 3.0.20 的枚举声明顺序一致（只影响序列化的 ordinal，界面按 `when` 映射文案）。
 */
enum class PhysicalRouteIssue {
    /** 一切正常 */
    NONE,

    /** 还没有拿到可用定位（室外走动 / 等待 GPS 首次定位） */
    WAITING,

    /** 系统 GPS 开关关闭 */
    GPS_OFF,

    /** 单点精度太差或坐标非法，该点被丢弃 */
    POOR_ACCURACY,

    /** 定位时间戳过期 / 回退（该点被丢弃） */
    STALE,

    /** 定位来自模拟提供者（系统 mock） */
    MOCK_LOCATION,

    /** 相邻点位移速度/距离突变，判定为跳点并丢弃 */
    JUMP,

    /** 轨迹出现断档，录制自动暂停 */
    GAP,

    /** 点数达到上限，录制自动暂停 */
    LIMIT,

    /** 缺少精确定位权限 */
    PERMISSION,

    /** 草稿读写失败（保留内存数据，可重试） */
    STORAGE,

    /** 进程/服务被杀，草稿已恢复但录制被中断 */
    INTERRUPTED,

    /** 正在模拟中，不能开始/继续实际路线录制 */
    SIMULATION_ACTIVE,
}

/** 一次原始定位样本（只保留录制需要的字段）。 */
data class PhysicalRouteFix(
    val lat: Double,
    val lng: Double,
    val accuracyM: Float,
    val elapsedNanos: Long,
    val mock: Boolean = false,
)

/**
 * 录制状态机对外唯一状态。
 *
 * [ready] 在构造后异步恢复草稿完成前置为 `false`，此前所有命令都会被拒绝，
 * 避免界面在"草稿尚未恢复"时把状态读成"无草稿"而误开新会话。
 */
data class PhysicalRouteRecordingState(
    val ready: Boolean = false,
    /** 当前草稿 UUID；`null` 表示没有草稿 */
    val id: String? = null,
    val phase: PhysicalRoutePhase = PhysicalRoutePhase.IDLE,
    val points: List<RoutePoint> = emptyList(),
    val distanceM: Double = 0.0,
    val durationMillis: Long = 0L,
    val accuracyM: Float? = null,
    val issue: PhysicalRouteIssue = PhysicalRouteIssue.NONE,
    val saving: Boolean = false,
) {
    /** 是否存在未保存的草稿 */
    val hasDraft: Boolean get() = id != null

    /** 是否正在采样 */
    val recording: Boolean get() = phase == PhysicalRoutePhase.RECORDING

    val paused: Boolean get() = phase == PhysicalRoutePhase.PAUSED

    val finished: Boolean get() = phase == PhysicalRoutePhase.FINISHED
}

/**
 * 落盘草稿。
 *
 * 点坐标一律是 **WGS-84**（真实 GPS 原始坐标系）；保存进数据库前由
 * [PhysicalRouteRecorder.save] 统一转换成旧版全链路使用的 GCJ-02。
 */
data class PhysicalRouteDraft(
    val id: String,
    val pointsWgs84: List<RoutePoint>,
    val durationMillis: Long,
    val finished: Boolean = false,
) {

    /** 序列化为单行 JSON（字段顺序与 3.0.20 的草稿格式一致）。 */
    fun encode(): String {
        val points = JSONArray()
        pointsWgs84.forEach { point ->
            points.put(
                JSONArray().apply {
                    put(point.lat)
                    put(point.lng)
                }
            )
        }
        return JSONObject().apply {
            put(KEY_VERSION, FORMAT_VERSION)
            put(KEY_COORDINATE_SYSTEM, COORDINATE_SYSTEM)
            put(KEY_ID, id)
            put(KEY_DURATION_MILLIS, durationMillis)
            put(KEY_FINISHED, finished)
            put(KEY_POINTS, points)
        }.toString()
    }

    companion object {
        /** 草稿格式版本 */
        const val FORMAT_VERSION: Int = 1

        /** 草稿点坐标系（固定 WGS-84） */
        const val COORDINATE_SYSTEM: String = "WGS84"

        /** 单条轨迹的最大点数（与 [PhysicalRouteTrack.MAX_POINTS] 一致） */
        const val MAX_POINTS: Int = 10_000

        /** 草稿 JSON 的最大字符数 / 文件最大字节数 */
        const val MAX_JSON_CHARS: Int = 2_000_000

        /** 录制时长上限：7 天（毫秒） */
        const val MAX_DURATION_MILLIS: Long = 604_800_000L

        private const val KEY_VERSION = "version"
        private const val KEY_COORDINATE_SYSTEM = "coordinateSystem"
        private const val KEY_ID = "id"
        private const val KEY_DURATION_MILLIS = "durationMillis"
        private const val KEY_FINISHED = "finished"
        private const val KEY_POINTS = "points"

        /**
         * 解析草稿。
         *
         * 与 3.0.20 的严格校验一致：任何不满足都抛 [IllegalArgumentException]（`require`），
         * JSON 语法错误由 `org.json` 抛 [org.json.JSONException]。调用方负责把异常降级成
         * [PhysicalRouteIssue.STORAGE]，不要静默当成"没有草稿"。
         */
        fun decode(json: String?): PhysicalRouteDraft {
            requireNotNull(json) { "draft json is null" }
            require(json.length <= MAX_JSON_CHARS) { "draft json too large" }

            val obj = JSONObject(json)
            require(obj.getInt(KEY_VERSION) == FORMAT_VERSION) { "unsupported draft version" }
            require(obj.getString(KEY_COORDINATE_SYSTEM) == COORDINATE_SYSTEM) {
                "unsupported draft coordinate system"
            }

            val id = obj.getString(KEY_ID)
            // 只接受规范形式 UUID，避免脏数据把 id 当成任意字符串用
            require(UUID.fromString(id).toString() == id) { "draft id is not a canonical UUID" }

            val array = obj.getJSONArray(KEY_POINTS)
            require(array.length() <= MAX_POINTS) { "draft has too many points" }
            val points = ArrayList<RoutePoint>(array.length())
            for (index in 0 until array.length()) {
                val pair = array.getJSONArray(index)
                require(pair.length() == 2) { "draft point is not a [lat, lng] pair" }
                val lat = pair.getDouble(0)
                val lng = pair.getDouble(1)
                require(isValidLatitude(lat) && isValidLongitude(lng)) { "draft point out of range" }
                points += RoutePoint(lat, lng)
            }

            val durationMillis = obj.getLong(KEY_DURATION_MILLIS)
            require(durationMillis in 0..MAX_DURATION_MILLIS) { "draft duration out of range" }

            return PhysicalRouteDraft(
                id = id,
                pointsWgs84 = points,
                durationMillis = durationMillis,
                finished = obj.getBoolean(KEY_FINISHED),
            )
        }

        private fun isValidLatitude(lat: Double): Boolean = lat.isFinite() && lat >= -90.0 && lat <= 90.0

        private fun isValidLongitude(lng: Double): Boolean = lng.isFinite() && lng >= -180.0 && lng <= 180.0
    }
}
