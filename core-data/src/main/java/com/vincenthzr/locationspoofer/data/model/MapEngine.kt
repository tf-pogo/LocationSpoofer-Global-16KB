package com.vincenthzr.locationspoofer.data.model

enum class MapEngine {
    AUTO, AMAP, BAIDU, GOOGLE,

    /** 开放地图：公开栅格瓦片，无需任何 API Key、不依赖作者服务器 */
    OPEN
}
