package com.nuvio.app.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.downloads.ClipSourceKind
import com.nuvio.app.features.downloads.DownloadEnqueueResult
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.clipSourceKind
import com.nuvio.app.features.downloads.formatClipTime
import com.nuvio.app.features.downloads.isValidClipRange
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_clip_download
import nuvio.composeapp.generated.resources.player_clip_download_action
import nuvio.composeapp.generated.resources.player_clip_download_blocked_drm
import nuvio.composeapp.generated.resources.player_clip_download_blocked_external_audio
import nuvio.composeapp.generated.resources.player_clip_download_blocked_range
import nuvio.composeapp.generated.resources.player_clip_download_blocked_torrent
import nuvio.composeapp.generated.resources.player_clip_download_blocked_unsupported
import nuvio.composeapp.generated.resources.player_clip_download_clear
import nuvio.composeapp.generated.resources.player_clip_download_end_marked
import nuvio.composeapp.generated.resources.player_clip_download_last_1min
import nuvio.composeapp.generated.resources.player_clip_download_last_30s
import nuvio.composeapp.generated.resources.player_clip_download_mark_end
import nuvio.composeapp.generated.resources.player_clip_download_mark_start
import nuvio.composeapp.generated.resources.player_clip_download_not_marked
import nuvio.composeapp.generated.resources.player_clip_download_note
import nuvio.composeapp.generated.resources.player_clip_download_position
import nuvio.composeapp.generated.resources.player_clip_download_position_unknown_duration
import nuvio.composeapp.generated.resources.player_clip_download_queued
import nuvio.composeapp.generated.resources.player_clip_download_selected
import nuvio.composeapp.generated.resources.player_clip_download_start_marked
import nuvio.composeapp.generated.resources.player_clip_download_started
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

// Frente 1 (2026-12-26): baixar trecho no player VOD. Marcar inicio/fim
// (atalho ultimos 30s/1min ou marcacao manual na posicao atual) e salvar
// so o trecho na lista de downloads, sem parar a reproducao.
//
// Bloqueios com aviso claro, sem enfileirar nada: torrent/P2P, DRM
// (ClearKey declarado pela fonte), audio de outra fonte (o trecho sairia
// com o som errado) e formato nao cortavel (DASH etc.). TV ao vivo nao
// mostra o botao (gravacao de canal e frente separada).

/** Why a clip cannot be taken from the current source, or null when it can. */
internal fun PlayerScreenRuntime.clipBlockedReason(): StringResource? = when {
    activeTorrentInfoHash != null -> Res.string.player_clip_download_blocked_torrent
    activeStream?.behaviorHints?.clearKeys != null -> Res.string.player_clip_download_blocked_drm
    activeSourceAudioUrl != null -> Res.string.player_clip_download_blocked_external_audio
    clipSourceKind(clipSourceUrl()) == ClipSourceKind.Unsupported ->
        Res.string.player_clip_download_blocked_unsupported
    else -> null
}

/**
 * The URL the clip cuts from: the HLS variant actually playing when quality
 * resolution picked one (same quality the person is watching), otherwise
 * the source URL itself. Headers travel with the download item.
 */
internal fun PlayerScreenRuntime.clipSourceUrl(): String =
    activePlaybackSourceUrl?.takeIf { it.isNotBlank() } ?: activeSourceUrl

internal fun PlayerScreenRuntime.openClipDownloadPanel() {
    val itemKey = currentSleepTimerItemKey()
    if (clipItemKey != itemKey) {
        // Marks belong to the title/episode they were made on.
        clipItemKey = itemKey
        clipStartMs = null
        clipEndMs = null
    }
    showClipDownloadPanel = true
    controlsActivityTick += 1
}

internal fun PlayerScreenRuntime.markClipStart() {
    clipStartMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
    controlsActivityTick += 1
}

internal fun PlayerScreenRuntime.markClipEnd() {
    clipEndMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
    controlsActivityTick += 1
}

/** Quick clip ending now: the last [seconds] of what just played. */
internal fun PlayerScreenRuntime.markClipLastSeconds(seconds: Long) {
    val endMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
    clipEndMs = endMs
    clipStartMs = (endMs - seconds * 1_000L).coerceAtLeast(0L)
    controlsActivityTick += 1
}

internal fun PlayerScreenRuntime.clearClipMarks() {
    clipStartMs = null
    clipEndMs = null
    controlsActivityTick += 1
}

internal fun PlayerScreenRuntime.enqueueClipDownload() {
    val startMs = clipStartMs
    val endMs = clipEndMs
    val blocked = clipBlockedReason()
    if (blocked != null) {
        scope.launch { NuvioToastController.show(getString(blocked)) }
        return
    }
    if (!isValidClipRange(startMs, endMs) || startMs == null || endMs == null) {
        scope.launch {
            NuvioToastController.show(getString(Res.string.player_clip_download_blocked_range))
        }
        return
    }
    val result = DownloadsRepository.enqueueClip(
        // contentType is nullable in the player args; the parent meta
        // type (movie/series) is the same classification for the list.
        contentType = contentType ?: parentMetaType,
        videoId = activeVideoId.orEmpty(),
        parentMetaId = parentMetaId,
        parentMetaType = parentMetaType,
        title = title,
        logo = logo,
        poster = poster,
        background = background,
        seasonNumber = activeSeasonNumber,
        episodeNumber = activeEpisodeNumber,
        episodeTitle = activeEpisodeTitle,
        episodeThumbnail = activeEpisodeThumbnail,
        streamTitle = activeStreamTitle,
        streamSubtitle = activeStreamSubtitle,
        providerName = activeProviderName,
        providerAddonId = activeProviderAddonId,
        sourceUrl = clipSourceUrl(),
        sourceHeaders = activeSourceHeaders,
        clipStartMs = startMs,
        clipEndMs = endMs,
    )
    // Times and result only: the source URL (token) never goes to the log.
    InAppLogger.info(
        "Player/ClipDownload",
        "enqueue result=${result.name} marked=${startMs}..${endMs} " +
            "kind=${clipSourceKind(clipSourceUrl()).name}",
    )
    showClipDownloadPanel = false
    controlsActivityTick += 1
    scope.launch {
        val message = when (result) {
            DownloadEnqueueResult.Started, DownloadEnqueueResult.Replaced ->
                getString(Res.string.player_clip_download_started)
            DownloadEnqueueResult.Queued ->
                getString(Res.string.player_clip_download_queued)
            else -> getString(Res.string.player_clip_download_blocked_unsupported)
        }
        NuvioToastController.show(message)
    }
}

@Composable
internal fun PlayerClipDownloadPanel(
    visible: Boolean,
    positionMs: Long,
    durationMs: Long,
    clipStartMs: Long?,
    clipEndMs: Long?,
    blockedReason: StringResource?,
    onMarkLast30s: () -> Unit,
    onMarkLast1Min: () -> Unit,
    onMarkStart: () -> Unit,
    onMarkEnd: () -> Unit,
    onClearMarks: () -> Unit,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    val rangeValid = isValidClipRange(clipStartMs, clipEndMs)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 280.dp, max = 380.dp)
                .padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black.copy(alpha = 0.88f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_clip_download),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (durationMs > 0L) {
                    stringResource(
                        Res.string.player_clip_download_position,
                        formatClipTime(positionMs),
                        formatClipTime(durationMs),
                    )
                } else {
                    stringResource(
                        Res.string.player_clip_download_position_unknown_duration,
                        formatClipTime(positionMs),
                    )
                },
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (blockedReason != null) {
                Text(
                    text = stringResource(blockedReason),
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(onClick = onMarkLast30s) {
                        Text(stringResource(Res.string.player_clip_download_last_30s))
                    }
                    TextButton(onClick = onMarkLast1Min) {
                        Text(stringResource(Res.string.player_clip_download_last_1min))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = clipStartMs?.let { start ->
                            stringResource(
                                Res.string.player_clip_download_start_marked,
                                formatClipTime(start),
                            )
                        } ?: stringResource(Res.string.player_clip_download_not_marked),
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = onMarkStart) {
                        Text(stringResource(Res.string.player_clip_download_mark_start))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = clipEndMs?.let { end ->
                            stringResource(
                                Res.string.player_clip_download_end_marked,
                                formatClipTime(end),
                            )
                        } ?: stringResource(Res.string.player_clip_download_not_marked),
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = onMarkEnd) {
                        Text(stringResource(Res.string.player_clip_download_mark_end))
                    }
                }
                if (rangeValid && clipStartMs != null && clipEndMs != null) {
                    Text(
                        text = stringResource(
                            Res.string.player_clip_download_selected,
                            formatClipTime(clipEndMs - clipStartMs),
                            formatClipTime(clipStartMs),
                            formatClipTime(clipEndMs),
                        ),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = stringResource(Res.string.player_clip_download_note),
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onClearMarks,
                        enabled = clipStartMs != null || clipEndMs != null,
                    ) {
                        Text(stringResource(Res.string.player_clip_download_clear))
                    }
                    Button(onClick = onDownload, enabled = rangeValid) {
                        Text(stringResource(Res.string.player_clip_download_action))
                    }
                }
            }
        }
    }
}
