package com.vincenthzr.locationspoofer.data.model

/**
 * 底部悬浮导航栏样式：
 * - [LIQUID_GLASS]：保留原版液态玻璃（AGSL 折射 + 背景模糊 + 重力高光）悬浮底栏
 * - [MATERIAL_EXPRESSIVE]：严格遵循 Material Design 3 Expressive 规范的悬浮胶囊底栏
 */
enum class BottomBarStyle {
    LIQUID_GLASS,
    MATERIAL_EXPRESSIVE;

    companion object {
        fun fromName(name: String?): BottomBarStyle =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: LIQUID_GLASS
    }
}
