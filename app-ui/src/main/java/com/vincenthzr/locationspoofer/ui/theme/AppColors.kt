package com.vincenthzr.locationspoofer.ui.theme

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color

// 兼容旧引用名的静态色板常量（保留给极少数非 Composable 场景，如地图折线 ARGB）
val DarkBg = Color(0xFF111318)
val SurfaceDark = Color(0xFF191C20)
val SurfaceCardDark = Color(0xFF1D2024)
val SurfaceVariantDark = Color(0xFF282A2F)
val DividerColorDark = Color(0xFF43474E)
val TextPrimaryDark = Color(0xFFE2E2E9)
val TextSecondaryDark = Color(0xFFC3C7CF)

val LightBg = Color(0xFFF8F9FF)
val SurfaceLight = Color(0xFFFFFFFF)
val SurfaceCardLight = Color(0xFFF2F3FA)
val SurfaceCardCustomLight = Color(0xFFECEEF4)
val SurfaceVariantLight = Color(0xFFE6E8EE)
val DividerColorLight = Color(0xFFC3C7CF)
val TextPrimaryLight = Color(0xFF191C20)
val TextSecondaryLight = Color(0xFF43474E)

// 语义强调色（与 Material 3 Expressive 动态色板协同使用）
val AccentBlue = Color(0xFF388BFD)
val AccentBlueContainerLight = Color(0xFFE8F1FF)
val AccentBlueContainerDark = Color(0xFF143058)
val AccentGreen = Color(0xFF2EA043)
val AccentOrange = Color(0xFFD29922)
val ErrorRed = Color(0xFFF85149)
val ErrorRedLight = Color(0xFFCF222E)
val ErrorContainerLight = Color(0xFFFFEBE9)
val ErrorContainerDark = Color(0xFF4C1817)

// 兼容旧变量名，指向 MD3 Expressive 回退色板
val AppColorSchemeLight = ExpressiveLightColorScheme
val AppColorSchemeDark = ExpressiveDarkColorScheme

/**
 * 全局动态语义色彩访问器：全部委托给当前 MaterialTheme.colorScheme，
 * 确保 Android 12+ 壁纸动态取色自动贯通全部页面、二级设置页与弹窗。
 */
object AppColors {
    @Composable
    fun textSecondary(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Color =
        MaterialTheme.colorScheme.onSurfaceVariant

    @Composable
    fun surface(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Color =
        MaterialTheme.colorScheme.surfaceContainerLow

    @Composable
    fun cardBackground(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Color =
        MaterialTheme.colorScheme.surfaceContainer

    @Composable
    fun topBarBackground(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Color =
        MaterialTheme.colorScheme.surfaceContainerLow

    @Composable
    fun background(@Suppress("UNUSED_PARAMETER") isDark: Boolean): Color =
        MaterialTheme.colorScheme.background
}

/**
 * 彻底取消点击水波纹/高亮特效的全局 Modifier 扩展
 */
fun Modifier.noRippleClickable(onClick: () -> Unit): Modifier = composed {
    clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = null,
        onClick = onClick
    )
}
