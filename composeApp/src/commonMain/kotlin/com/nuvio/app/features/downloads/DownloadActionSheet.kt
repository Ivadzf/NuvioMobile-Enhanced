package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.nuvio.app.core.ui.NuvioBottomSheetActionRow
import com.nuvio.app.core.ui.NuvioBottomSheetDivider
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioSafeBottomPadding
import com.nuvio.app.core.ui.nuvioTypeScale
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_delete
import nuvio.composeapp.generated.resources.action_play
import nuvio.composeapp.generated.resources.action_resume
import nuvio.composeapp.generated.resources.action_retry
import nuvio.composeapp.generated.resources.compose_action_pause
import nuvio.composeapp.generated.resources.cw_action_go_to_details
import nuvio.composeapp.generated.resources.downloads_export
import nuvio.composeapp.generated.resources.downloads_share
import nuvio.composeapp.generated.resources.player_live_record_stop
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadActionSheet(
    item: DownloadItem?,
    watchStatus: DownloadWatchStatus,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onToggleTransfer: () -> Unit,
    onOpenDetails: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    if (item == null) return
    val tokens = MaterialTheme.nuvio
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()

    fun dismissAfter(action: () -> Unit) {
        action()
        coroutineScope.launch {
            dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = onDismiss)
        }
    }

    NuvioModalBottomSheet(
        onDismissRequest = {
            coroutineScope.launch {
                dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = onDismiss)
            }
        },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = nuvioSafeBottomPadding(tokens.spacing.screenHorizontal)),
        ) {
            DownloadSheetHeader(item = item, watchStatus = watchStatus)
            NuvioBottomSheetDivider()
            when (item.status) {
                DownloadStatus.Completed -> NuvioBottomSheetActionRow(
                    icon = Icons.Rounded.PlayArrow,
                    title = stringResource(
                        if (watchStatus.progress > 0f) Res.string.action_resume else Res.string.action_play,
                    ),
                    onClick = { dismissAfter(onPlay) },
                )
                DownloadStatus.Downloading, DownloadStatus.Queued -> NuvioBottomSheetActionRow(
                    icon = if (item.isRecording) Icons.Rounded.Stop else Icons.Rounded.Pause,
                    title = stringResource(
                        if (item.isRecording) {
                            Res.string.player_live_record_stop
                        } else {
                            Res.string.compose_action_pause
                        },
                    ),
                    onClick = { dismissAfter(onToggleTransfer) },
                )
                DownloadStatus.Paused -> if (!item.isRecording) {
                    NuvioBottomSheetActionRow(
                        icon = Icons.Rounded.Download,
                        title = stringResource(Res.string.action_resume),
                        onClick = { dismissAfter(onToggleTransfer) },
                    )
                }
                DownloadStatus.Failed -> if (!item.isRecording) {
                    NuvioBottomSheetActionRow(
                        icon = Icons.Rounded.Refresh,
                        title = stringResource(Res.string.action_retry),
                        onClick = { dismissAfter(onToggleTransfer) },
                    )
                }
            }
            // Export/share stay visible while the item is still
            // downloading or recording; the screen warns instead of
            // handing out a partial file.
            NuvioBottomSheetActionRow(
                icon = Icons.Rounded.SaveAlt,
                title = stringResource(Res.string.downloads_export),
                onClick = { dismissAfter(onExport) },
            )
            NuvioBottomSheetActionRow(
                icon = Icons.Rounded.Share,
                title = stringResource(Res.string.downloads_share),
                onClick = { dismissAfter(onShare) },
            )
            if (!item.isRecording) NuvioBottomSheetActionRow(
                icon = Icons.Rounded.Info,
                title = stringResource(Res.string.cw_action_go_to_details),
                onClick = { dismissAfter(onOpenDetails) },
            )
            NuvioBottomSheetActionRow(
                icon = Icons.Rounded.DeleteOutline,
                title = stringResource(Res.string.action_delete),
                onClick = { dismissAfter(onDelete) },
            )
        }
    }
}

@Composable
private fun DownloadSheetHeader(
    item: DownloadItem,
    watchStatus: DownloadWatchStatus,
) {
    val tokens = MaterialTheme.nuvio
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.spacing.screenHorizontal, vertical = NuvioTokens.Space.s14),
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s14),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DownloadPoster(item = item)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleLarge,
                color = tokens.colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            (item.recordingLabel() ?: item.episodeLabel())?.let { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = listOfNotNull(
                    formatBytes(item.sizeOnDiskBytes).takeIf { item.sizeOnDiskBytes > 0L },
                    item.providerName.takeIf { it.isNotBlank() },
                ).joinToString(DownloadTextSeparator),
                style = MaterialTheme.nuvioTypeScale.bodySm,
                color = tokens.colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
