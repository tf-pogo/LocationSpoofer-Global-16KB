package com.vincenthzr.locationspoofer.ui.screen

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteIssue
import com.vincenthzr.locationspoofer.data.recording.PhysicalRoutePhase
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteRecordingState
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel
import com.vincenthzr.locationspoofer.viewmodel.discardPhysicalRouteDraft
import com.vincenthzr.locationspoofer.viewmodel.finishPhysicalRouteRecording
import com.vincenthzr.locationspoofer.viewmodel.pausePhysicalRouteRecording
import com.vincenthzr.locationspoofer.viewmodel.physicalRouteState
import com.vincenthzr.locationspoofer.viewmodel.resumePhysicalRouteRecording
import com.vincenthzr.locationspoofer.viewmodel.savePhysicalRouteRecording
import com.vincenthzr.locationspoofer.viewmodel.startPhysicalRouteRecording

/**
 * "实际路线录制"卡片：用真实 GPS 走一遍，把轨迹保存成可回放的收藏路线。
 * 对应 3.0.20 的 PhysicalRouteRecordingService + PhysicalRouteRecorder 子系统。
 */
@Composable
fun ActualRouteRecordingCard(
    viewModel: MainViewModel,
    isDark: Boolean
) {
    val context = LocalContext.current
    val state by viewModel.physicalRouteState.collectAsState()
    var showSaveDialog by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.Route,
                    contentDescription = null,
                    tint = AccentBlue,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.physical_route_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Text(
                text = statusText(state),
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )

            if (state.points.isNotEmpty() || state.distanceM > 0.0) {
                Text(
                    text = context.getString(
                        R.string.physical_route_statistics,
                        state.distanceM.toInt(),
                        formatDuration(state.durationMillis),
                        state.points.size
                    ),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    state.recording -> {
                        OutlinedButton(onClick = { viewModel.pausePhysicalRouteRecording() }) {
                            Text(stringResource(R.string.physical_route_pause))
                        }
                        Button(onClick = { viewModel.finishPhysicalRouteRecording() }) {
                            Text(stringResource(R.string.physical_route_finish))
                        }
                    }

                    state.hasDraft -> {
                        Button(onClick = { viewModel.resumePhysicalRouteRecording() }) {
                            Text(stringResource(R.string.physical_route_resume))
                        }
                        OutlinedButton(onClick = { viewModel.finishPhysicalRouteRecording() }) {
                            Text(stringResource(R.string.physical_route_finish))
                        }
                        OutlinedButton(onClick = { showDiscardDialog = true }) {
                            Text(stringResource(R.string.physical_route_discard))
                        }
                        Button(onClick = { showSaveDialog = true }) {
                            Text(stringResource(R.string.physical_route_save))
                        }
                    }

                    else -> {
                        Button(onClick = { viewModel.startPhysicalRouteRecording() }) {
                            Text(stringResource(R.string.physical_route_start))
                        }
                    }
                }

                if (state.issue == PhysicalRouteIssue.GPS_OFF) {
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }) {
                        Text(stringResource(R.string.physical_route_open_gps))
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        SaveNameDialog(
            title = stringResource(R.string.physical_route_save),
            isDark = isDark,
            onConfirm = { name ->
                showSaveDialog = false
                viewModel.savePhysicalRouteRecording(name)
            },
            onDismiss = { showSaveDialog = false }
        )
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text(stringResource(R.string.physical_route_discard)) },
            text = { Text(stringResource(R.string.physical_route_discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardDialog = false
                    viewModel.discardPhysicalRouteDraft()
                }) {
                    Text(stringResource(R.string.physical_route_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun statusText(state: PhysicalRouteRecordingState): String {
    val issue = state.issue
    return when {
        issue == PhysicalRouteIssue.WAITING -> stringResource(R.string.physical_route_waiting)
        issue == PhysicalRouteIssue.GPS_OFF -> stringResource(R.string.physical_route_gps_off)
        issue == PhysicalRouteIssue.PERMISSION -> stringResource(R.string.physical_route_permission)
        issue == PhysicalRouteIssue.STORAGE -> stringResource(R.string.physical_route_storage)
        issue == PhysicalRouteIssue.LIMIT -> stringResource(R.string.physical_route_limit)
        issue == PhysicalRouteIssue.GAP -> stringResource(R.string.physical_route_gap)
        issue == PhysicalRouteIssue.POOR_ACCURACY -> stringResource(R.string.physical_route_weak)
        issue == PhysicalRouteIssue.SIMULATION_ACTIVE -> stringResource(R.string.physical_route_stop_simulation_first)
        state.recording -> stringResource(R.string.physical_route_recording)
        state.phase == PhysicalRoutePhase.PAUSED -> stringResource(R.string.physical_route_paused)
        state.phase == PhysicalRoutePhase.FINISHED -> stringResource(R.string.physical_route_paused)
        state.hasDraft -> stringResource(R.string.physical_route_paused)
        else -> stringResource(R.string.physical_route_start)
    }
}

private fun formatDuration(millis: Long): String {
    val totalSec = (millis / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}
