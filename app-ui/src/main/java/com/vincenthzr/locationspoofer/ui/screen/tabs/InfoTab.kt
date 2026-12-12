package com.vincenthzr.locationspoofer.ui.screen.tabs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.data.model.BottomBarStyle
import com.vincenthzr.locationspoofer.data.model.MapEngine
import com.vincenthzr.locationspoofer.progress.AdaptationProgress
import com.vincenthzr.locationspoofer.progress.AdaptationProgressSource
import com.vincenthzr.locationspoofer.ui.BuildConfig
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.ui.components.ExpressiveIconBadge
import com.vincenthzr.locationspoofer.ui.components.ExpressiveStatusPill
import com.vincenthzr.locationspoofer.ui.components.expressiveSegmentedShape
import com.vincenthzr.locationspoofer.ui.screen.FooterLinks
import com.vincenthzr.locationspoofer.ui.screen.LANGUAGES
import com.vincenthzr.locationspoofer.vendor.VendorProfile
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel
import com.vincenthzr.locationspoofer.viewmodel.getSavedLanguage
import com.vincenthzr.locationspoofer.viewmodel.setBottomBarStyle

private data class SettingsEntrySpec(
    val icon: ImageVector,
    val containerColor: Color,
    val contentColor: Color,
    val title: String,
    val previewChip: String? = null,
    val onClick: () -> Unit
)

@Composable
fun InfoTab(
    viewModel: MainViewModel,
    uiState: AppState,
    tabBarHeight: Dp = 90.dp,
    onNavigateToLanguage: () -> Unit = {},
    onNavigateToMapEngine: () -> Unit = {},
    onNavigateToSignatureAuth: () -> Unit = {},
    onNavigateToRootDiagnostics: () -> Unit = {},
    onNavigateToVendorScheme: () -> Unit = {},
    onNavigateToMotionRealism: () -> Unit = {},
    onNavigateToBackgroundKeepAlive: () -> Unit = {},
    onNavigateToEnvTokens: () -> Unit = {}
) {
    val isDark = isSystemInDarkTheme()
    var showBottomBarStyleDialog by remember { mutableStateOf(false) }

    val defaultLangText = stringResource(R.string.default_language)
    val savedLangCode = viewModel.getSavedLanguage()
    val currentLangName = remember(savedLangCode, defaultLangText) {
        LANGUAGES.firstOrNull { it.code == savedLangCode }?.nativeName ?: defaultLangText
    }

    val progressContext = LocalContext.current
    val statusVerified = stringResource(R.string.progress_status_verified)
    val statusPartial = stringResource(R.string.progress_status_partial)
    val statusBroken = stringResource(R.string.progress_status_broken)
    val statusUnverified = stringResource(R.string.progress_status_unverified)
    val adaptationStatusChip = remember {
        if (!BuildConfig.GLOBAL_SCHEME) return@remember null
        val markdown = AdaptationProgressSource(progressContext).local().markdown
        val family = VendorProfile.current.family
        when (AdaptationProgress.findGlobalSystem(markdown, family.progressKeywords)?.status) {
            AdaptationProgress.Status.VERIFIED -> statusVerified
            AdaptationProgress.Status.PARTIAL -> statusPartial
            AdaptationProgress.Status.BROKEN -> statusBroken
            else -> statusUnverified
        }
    }

    val realismLevelNames = listOf(
        stringResource(R.string.realism_level_off),
        stringResource(R.string.realism_level_low),
        stringResource(R.string.realism_level_medium),
        stringResource(R.string.realism_level_high)
    )
    val currentRealismLevelName = realismLevelNames.getOrNull(uiState.realismLevel) ?: realismLevelNames[2]

    val autoText = stringResource(R.string.map_engine_auto)
    val amapText = stringResource(R.string.map_engine_amap)
    val baiduText = stringResource(R.string.map_engine_baidu)
    val googleText = stringResource(R.string.map_engine_google)
    val openText = stringResource(R.string.map_engine_open)
    val currentEngineName = remember(uiState.mapEngine, autoText, amapText, baiduText, googleText, openText) {
        when (uiState.mapEngine) {
            MapEngine.AUTO -> autoText
            MapEngine.AMAP -> amapText
            MapEngine.BAIDU -> baiduText
            MapEngine.GOOGLE -> googleText
            MapEngine.OPEN -> openText
        }
    }

    val currentBottomBarStyleLabel = when (uiState.bottomBarStyle) {
        BottomBarStyle.LIQUID_GLASS -> stringResource(R.string.bottom_bar_style_liquid_glass)
        BottomBarStyle.MATERIAL_EXPRESSIVE -> stringResource(R.string.bottom_bar_style_md3_expressive)
    }

    val scheme = MaterialTheme.colorScheme
    val entries = listOf(
        SettingsEntrySpec(
            icon = Icons.Rounded.BlurOn,
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
            title = stringResource(R.string.bottom_bar_style_title),
            previewChip = currentBottomBarStyleLabel,
            onClick = { showBottomBarStyleDialog = true }
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.Language,
            containerColor = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
            title = stringResource(R.string.select_language),
            previewChip = currentLangName,
            onClick = onNavigateToLanguage
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.Map,
            containerColor = scheme.tertiaryContainer,
            contentColor = scheme.onTertiaryContainer,
            title = stringResource(R.string.map_config),
            previewChip = currentEngineName,
            onClick = onNavigateToMapEngine
        ),
        SettingsEntrySpec(
            icon = Icons.AutoMirrored.Rounded.DirectionsWalk,
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
            title = stringResource(R.string.motion_realism_title),
            previewChip = currentRealismLevelName,
            onClick = onNavigateToMotionRealism
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.Security,
            containerColor = scheme.tertiaryContainer,
            contentColor = scheme.onTertiaryContainer,
            title = stringResource(R.string.env_and_signature),
            onClick = onNavigateToSignatureAuth
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.Shield,
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
            title = stringResource(R.string.root_solution_title),
            onClick = onNavigateToRootDiagnostics
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.Devices,
            containerColor = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
            title = stringResource(R.string.system_adaptation_title),
            previewChip = adaptationStatusChip,
            onClick = onNavigateToVendorScheme
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.BatteryChargingFull,
            containerColor = scheme.tertiaryContainer,
            contentColor = scheme.onTertiaryContainer,
            title = stringResource(R.string.background_keep_alive_title),
            onClick = onNavigateToBackgroundKeepAlive
        ),
        SettingsEntrySpec(
            icon = Icons.Rounded.VpnKey,
            containerColor = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
            title = stringResource(R.string.env_datasource_tokens_title),
            onClick = onNavigateToEnvTokens
        )
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = tabBarHeight + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. 顶部品牌 Hero 区域（MD3 Expressive 排版与动态色图标）
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(top = 20.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(76.dp)
                            .shadow(
                                elevation = 4.dp,
                                shape = CircleShape,
                                clip = false
                            )
                            .clip(CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                android.widget.ImageView(ctx).apply {
                                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                                    try {
                                        val icon = ctx.packageManager.getApplicationIcon(ctx.packageName)
                                        setImageDrawable(icon)
                                    } catch (_: Exception) {
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )

                    Spacer(Modifier.height(6.dp))

                    Text(
                        text = stringResource(R.string.app_slogan),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                }
            }

            // 2. Material Design 3 Expressive 分段设置卡片组（24.dp 外圆角 / 6.dp 内接缝 / 2.dp 间距）
            item {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    entries.forEachIndexed { index, entry ->
                        ExpressiveSettingsRow(
                            entry = entry,
                            shape = expressiveSegmentedShape(index = index, count = entries.size)
                        )
                    }
                }
            }

            // 3. 底部维护者信息与开源入口
            item {
                Spacer(Modifier.height(4.dp))
                FooterLinks(isDark = isDark)
            }
        }
    }

    if (showBottomBarStyleDialog) {
        BottomBarStyleSelectorDialog(
            currentStyle = uiState.bottomBarStyle,
            onSelect = { style ->
                viewModel.setBottomBarStyle(style)
                showBottomBarStyleDialog = false
            },
            onDismiss = { showBottomBarStyleDialog = false }
        )
    }
}

@Composable
private fun ExpressiveSettingsRow(
    entry: SettingsEntrySpec,
    shape: Shape
) {
    Surface(
        onClick = entry.onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExpressiveIconBadge(
                icon = entry.icon,
                containerColor = entry.containerColor,
                contentColor = entry.contentColor,
                size = 38.dp,
                iconSize = 20.dp,
                shape = RoundedCornerShape(13.dp)
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = entry.title,
                style = MaterialTheme.typography.titleSmall,
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (entry.previewChip != null) {
                ExpressiveStatusPill(
                    text = entry.previewChip,
                    containerColor = entry.containerColor,
                    contentColor = entry.contentColor
                )
                Spacer(Modifier.width(8.dp))
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * Material Design 3 Expressive 悬浮底栏样式切换弹窗：
 * 支持实时在「液态玻璃（原版）」与「MD3 悬浮栏（纯 Material Design 3 Expressive）」间切换。
 */
@Composable
private fun BottomBarStyleSelectorDialog(
    currentStyle: BottomBarStyle,
    onSelect: (BottomBarStyle) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ExpressiveIconBadge(
                        icon = Icons.Rounded.BlurOn,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        size = 42.dp,
                        iconSize = 22.dp,
                        shape = CircleShape
                    )
                    Column {
                        Text(
                            text = stringResource(R.string.bottom_bar_style_title),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.bottom_bar_style_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(2.dp))

                BottomBarStyleOptionCard(
                    icon = Icons.Rounded.AutoAwesome,
                    title = stringResource(R.string.bottom_bar_style_liquid_glass),
                    description = stringResource(R.string.bottom_bar_style_liquid_glass_desc),
                    selected = currentStyle == BottomBarStyle.LIQUID_GLASS,
                    onClick = { onSelect(BottomBarStyle.LIQUID_GLASS) }
                )

                BottomBarStyleOptionCard(
                    icon = Icons.Rounded.ViewCarousel,
                    title = stringResource(R.string.bottom_bar_style_md3_expressive),
                    description = stringResource(R.string.bottom_bar_style_md3_expressive_desc),
                    selected = currentStyle == BottomBarStyle.MATERIAL_EXPRESSIVE,
                    onClick = { onSelect(BottomBarStyle.MATERIAL_EXPRESSIVE) }
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, shape = CircleShape) {
                        Text(
                            text = stringResource(R.string.close),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomBarStyleOptionCard(
    icon: ImageVector,
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val border = if (selected) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    }

    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = containerColor,
        contentColor = contentColor,
        border = border
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExpressiveIconBadge(
                icon = icon,
                containerColor = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                contentColor = if (selected) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                size = 40.dp,
                iconSize = 20.dp,
                shape = CircleShape
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = contentColor
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.8f)
                )
            }
            if (selected) {
                Spacer(Modifier.width(10.dp))
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}
