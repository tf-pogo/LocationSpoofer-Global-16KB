package com.vincenthzr.locationspoofer.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.ui.components.ExpressiveCard
import com.vincenthzr.locationspoofer.ui.components.ExpressiveIconBadge

@Composable
fun SectionHeader(icon: ImageVector, title: String, @Suppress("UNUSED_PARAMETER") isDark: Boolean) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            title,
            color = tint,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp
        )
    }
}

@Composable
private fun ExpressiveFeatureRowCard(
    icon: ImageVector,
    badgeContainer: Color,
    badgeContent: Color,
    title: String,
    subtitle: String,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    showLiveDot: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExpressiveIconBadge(
                icon = icon,
                containerColor = badgeContainer,
                contentColor = badgeContent,
                size = 42.dp,
                iconSize = 21.dp,
                shape = RoundedCornerShape(14.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 15.5.sp
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    color = subtitleColor,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (showLiveDot) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(Modifier.width(8.dp))
            }
            Icon(
                Icons.Rounded.ChevronRight,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
fun AppCoordinateConfigCard(@Suppress("UNUSED_PARAMETER") isDark: Boolean, onClick: () -> Unit) {
    ExpressiveFeatureRowCard(
        icon = Icons.Rounded.Extension,
        badgeContainer = MaterialTheme.colorScheme.secondaryContainer,
        badgeContent = MaterialTheme.colorScheme.onSecondaryContainer,
        title = stringResource(R.string.config_app_coordinate),
        subtitle = stringResource(R.string.config_app_coordinate_desc),
        onClick = onClick
    )
}

@Composable
fun SystemHookAppsConfigCard(
    uiState: AppState,
    @Suppress("UNUSED_PARAMETER") isDark: Boolean,
    onClick: () -> Unit
) {
    val statusDesc = if (uiState.isSystemHookGlobalMode) {
        stringResource(R.string.system_hook_global_mode_title) + "（所有应用生效）"
    } else if (uiState.systemHookPackages.isNotEmpty()) {
        stringResource(R.string.selected_count_format, uiState.systemHookPackages.size)
    } else {
        stringResource(R.string.system_hook_apps_card_desc)
    }
    ExpressiveFeatureRowCard(
        icon = Icons.Rounded.Shield,
        badgeContainer = MaterialTheme.colorScheme.secondaryContainer,
        badgeContent = MaterialTheme.colorScheme.onSecondaryContainer,
        title = stringResource(R.string.system_hook_apps_title),
        subtitle = statusDesc,
        subtitleColor = if (uiState.isSystemHookGlobalMode) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        onClick = onClick
    )
}

@Composable
fun ScannerMapCard(
    @Suppress("UNUSED_PARAMETER") isDark: Boolean,
    uiState: AppState,
    onClick: () -> Unit
) {
    val statusText = if (uiState.isContinuousScanning) {
        stringResource(
            R.string.scanning_reference_points,
            uiState.environmentRecordCount
        )
    } else {
        stringResource(R.string.view_heatmap_start_scan)
    }
    ExpressiveFeatureRowCard(
        icon = Icons.Rounded.Map,
        badgeContainer = MaterialTheme.colorScheme.secondaryContainer,
        badgeContent = MaterialTheme.colorScheme.onSecondaryContainer,
        title = stringResource(R.string.env_map_scan),
        subtitle = statusText,
        showLiveDot = uiState.isContinuousScanning,
        onClick = onClick
    )
}

@Composable
fun ManageDataCard(@Suppress("UNUSED_PARAMETER") isDark: Boolean, onClick: () -> Unit) {
    ExpressiveFeatureRowCard(
        icon = Icons.Rounded.FolderShared,
        badgeContainer = MaterialTheme.colorScheme.secondaryContainer,
        badgeContent = MaterialTheme.colorScheme.onSecondaryContainer,
        title = stringResource(R.string.title_manage_data),
        subtitle = stringResource(R.string.manage_collected_data_desc),
        onClick = onClick
    )
}

@Composable
fun ImportExportDataCard(
    @Suppress("UNUSED_PARAMETER") isDark: Boolean,
    onImportClick: () -> Unit,
    onExportClick: () -> Unit
) {
    ExpressiveCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 15.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExpressiveIconBadge(
                icon = Icons.Rounded.ImportExport,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                size = 42.dp,
                iconSize = 21.dp,
                shape = RoundedCornerShape(14.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.env_data_sharing),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 15.5.sp
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    stringResource(R.string.env_data_sharing_desc),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(
                    onClick = onImportClick,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Text(
                        stringResource(R.string.import_data),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                FilledTonalButton(
                    onClick = onExportClick,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Text(
                        stringResource(R.string.export_data),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }
}

@Composable
fun FooterLinks(@Suppress("UNUSED_PARAMETER") isDark: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current

        // GitHub 胶囊（MD3 Expressive 色调胶囊）
        Surface(
            onClick = { uriHandler.openUri("https://github.com/tf-pogo") },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_github),
                    contentDescription = stringResource(R.string.brand_github),
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "github.com/tf-pogo",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }

        // 邮箱胶囊（MD3 Expressive primaryContainer 胶囊）
        Surface(
            onClick = { uriHandler.openUri("mailto:zzhe0220@gmail.com") },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Email,
                    contentDescription = stringResource(R.string.brand_email),
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "zzhe0220@gmail.com",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}
