package com.nuvio.app.features.player

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.LiveRecordingSourceKind
import com.nuvio.app.features.downloads.RecordingAlternateSource
import com.nuvio.app.features.downloads.RecordingStartResult
import com.nuvio.app.features.downloads.formatBytes
import com.nuvio.app.features.downloads.formatClipTime
import com.nuvio.app.features.downloads.liveRecordingSourceKind
import com.nuvio.app.features.livetv.LiveTvEpgProgram
import com.nuvio.app.features.livetv.LiveTvRepository
import com.nuvio.app.features.livetv.currentProgram
import com.nuvio.app.features.livetv.formatLiveTvEpgTime
import kotlin.time.Clock
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_live_record
import nuvio.composeapp.generated.resources.player_live_record_already
import nuvio.composeapp.generated.resources.player_live_record_blocked_drm
import nuvio.composeapp.generated.resources.player_live_record_blocked_storage
import nuvio.composeapp.generated.resources.player_live_record_blocked_unsupported
import nuvio.composeapp.generated.resources.player_live_record_limit
import nuvio.composeapp.generated.resources.player_live_record_manual
import nuvio.composeapp.generated.resources.player_live_record_no_epg
import nuvio.composeapp.generated.resources.player_live_record_now
import nuvio.composeapp.generated.resources.player_live_record_note
import nuvio.composeapp.generated.resources.player_live_record_started
import nuvio.composeapp.generated.resources.player_live_record_started_until
import nuvio.composeapp.generated.resources.player_live_record_status
import nuvio.composeapp.generated.resources.player_live_record_stop
import nuvio.composeapp.generated.resources.player_live_record_stopping
import nuvio.composeapp.generated.resources.player_live_record_until_program_end
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

// Frente 2 (2026-12-26): gravar canal de TV no player ao vivo.
// Comecar/parar na mao e, quando ha EPG, gravar ate o fim do programa
// atual. A gravacao e um item de downloads: sobrevive a sair do player
// (job foreground + notificacao com parar), tetos e failover de copia
// ficam registrados no item. Bloqueios com aviso claro, sem enfileirar:
// DRM declarado e protocolo/formato nao gravavel (DASH, rtsp/rtmp/udp).

/** Why this channel cannot be recorded, or null when it can. */
internal fun PlayerScreenRuntime.liveRecordingBlockedReason(): StringResource? = when {
    activeStream?.behaviorHints?.clearKeys != null ->
        Res.string.player_live_record_blocked_drm
    PlaybackDrmRegistry.forUrl(activeSourceUrl) != null ->
        Res.string.player_live_record_blocked_drm
    liveRecordingSourceKind(activeSourceUrl) == LiveRecordingSourceKind.Unsupported ->
        Res.string.player_live_record_blocked_unsupported
    else -> null
}

/**
 * EPG program airing on this channel now. After a failover the playing
 * copy id is an alternate, so the representative channel (whose id keys
 * the guide) is found through its alternates too.
 */
internal fun PlayerScreenRuntime.currentLiveProgram(nowMillis: Long): LiveTvEpgProgram? {
    val state = LiveTvRepository.uiState.value
    val channelId = activeVideoId ?: return null
    state.epgPrograms[channelId]?.currentProgram(nowMillis)?.let { return it }
    val representative = state.channels.firstOrNull { channel ->
        channel.alternates.any { alternate -> alternate.id == channelId }
    } ?: return null
    return state.epgPrograms[representative.id]?.currentProgram(nowMillis)
}

internal fun PlayerScreenRuntime.openLiveRecordingPanel() {
    showLiveRecordingPanel = true
    controlsActivityTick += 1
}

internal fun PlayerScreenRuntime.startLiveRecording(untilProgramEnd: Boolean) {
    val blocked = liveRecordingBlockedReason()
    if (blocked != null) {
        scope.launch { NuvioToastController.show(getString(blocked)) }
        return
    }
    val channelId = activeVideoId?.takeIf { it.isNotBlank() } ?: return
    val nowMillis = Clock.System.now().toEpochMilliseconds()
    val program = currentLiveProgram(nowMillis)
    val plannedEnd = if (untilProgramEnd) program?.endMillis else null
    val channelName = activeStreamTitle
    val sourceUrl = activeSourceUrl
    val sourceHeaders = activeSourceHeaders
    val logo = activeLogo
    val group = activeStreamSubtitle
    val alternates = liveAlternateChannels
    showLiveRecordingPanel = false
    controlsActivityTick += 1
    scope.launch {
        // Backup copies resolve the same way playback failover resolves
        // them (addon/Stalker); DRM or unrecordable copies stay out.
        val resolvedAlternates = alternates.mapNotNull { alternate ->
            val prepared = runCatching {
                LiveTvRepository.prepareForPlayback(alternate)
            }.getOrDefault(alternate)
            if (prepared.drm != null ||
                liveRecordingSourceKind(prepared.streamUrl) == LiveRecordingSourceKind.Unsupported
            ) {
                null
            } else {
                RecordingAlternateSource(
                    url = prepared.streamUrl,
                    headers = prepared.headers,
                    channelName = prepared.name,
                )
            }
        }
        val result = DownloadsRepository.enqueueRecording(
            channelId = channelId,
            channelName = channelName,
            programTitle = program?.title,
            plannedEndEpochMs = plannedEnd,
            logo = logo,
            group = group,
            sourceUrl = sourceUrl,
            sourceHeaders = sourceHeaders,
            alternates = resolvedAlternates,
        )
        // Result and copy count only: source URLs (tokens) never log.
        InAppLogger.info(
            "Player/LiveRecording",
            "start result=${result.name} untilProgramEnd=$untilProgramEnd " +
                "copies=${resolvedAlternates.size + 1} hasEpg=${program != null}",
        )
        val message = when (result) {
            RecordingStartResult.Started -> if (plannedEnd != null) {
                getString(
                    Res.string.player_live_record_started_until,
                    formatLiveTvEpgTime(plannedEnd),
                )
            } else {
                getString(Res.string.player_live_record_started)
            }
            RecordingStartResult.AlreadyRecording ->
                getString(Res.string.player_live_record_already)
            RecordingStartResult.LimitReached ->
                getString(Res.string.player_live_record_limit)
            RecordingStartResult.StorageLow ->
                getString(Res.string.player_live_record_blocked_storage)
            RecordingStartResult.Unsupported ->
                getString(Res.string.player_live_record_blocked_unsupported)
        }
        NuvioToastController.show(message)
    }
}

internal fun PlayerScreenRuntime.stopLiveRecording() {
    val channelId = activeVideoId ?: return
    val active = DownloadsRepository.activeRecordingForChannel(channelId) ?: return
    DownloadsRepository.stopRecording(active.id)
    showLiveRecordingPanel = false
    controlsActivityTick += 1
    InAppLogger.info("Player/LiveRecording", "stop requested from player")
    scope.launch {
        NuvioToastController.show(getString(Res.string.player_live_record_stopping))
    }
}

@Composable
internal fun PlayerLiveRecordingPanel(
    visible: Boolean,
    channelName: String,
    program: LiveTvEpgProgram?,
    blockedReason: StringResource?,
    activeRecording: DownloadItem?,
    nowMillis: Long,
    onRecordUntilProgramEnd: () -> Unit,
    onRecordManual: () -> Unit,
    onStopRecording: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    PlayerGlassPanel(
        visible = visible,
        title = stringResource(Res.string.player_live_record),
        onDismiss = onDismiss,
        modifier = modifier,
    ) {
        Text(
            text = channelName,
            color = tokens.colors.textPrimary,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
        )
        if (activeRecording != null) {
            val startedAt = activeRecording.recordingStartedAtEpochMs
                ?: activeRecording.createdAtEpochMs
            Text(
                text = stringResource(
                    Res.string.player_live_record_status,
                    formatClipTime((nowMillis - startedAt).coerceAtLeast(0L)),
                    formatBytes(activeRecording.downloadedBytes),
                ),
                color = tokens.colors.textPrimary,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(Res.string.player_live_record_note),
                color = tokens.colors.textMuted,
                style = MaterialTheme.typography.bodyMedium,
            )
            PlayerGlassPrimaryButton(
                label = stringResource(Res.string.player_live_record_stop),
                onClick = onStopRecording,
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (blockedReason != null) {
            Text(
                text = stringResource(blockedReason),
                color = tokens.colors.textPrimary,
                style = MaterialTheme.typography.bodyLarge,
            )
        } else {
            if (program != null) {
                Text(
                    text = stringResource(
                        Res.string.player_live_record_now,
                        program.title,
                        formatLiveTvEpgTime(program.endMillis),
                    ),
                    color = tokens.colors.textSecondary,
                    style = MaterialTheme.typography.bodyLarge,
                )
            } else {
                Text(
                    text = stringResource(Res.string.player_live_record_no_epg),
                    color = tokens.colors.textSecondary,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            Text(
                text = stringResource(Res.string.player_live_record_note),
                color = tokens.colors.textMuted,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (program != null) {
                PlayerGlassPrimaryButton(
                    label = stringResource(
                        Res.string.player_live_record_until_program_end,
                        formatLiveTvEpgTime(program.endMillis),
                    ),
                    onClick = onRecordUntilProgramEnd,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            PlayerGlassTextButton(
                label = stringResource(Res.string.player_live_record_manual),
                onClick = onRecordManual,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Active recording of [channelId] from the downloads list, live-updated. */
@Composable
internal fun rememberActiveLiveRecording(channelId: String?): DownloadItem? {
    val downloadsState by DownloadsRepository.uiState.collectAsStateWithLifecycle()
    if (channelId.isNullOrBlank()) return null
    return downloadsState.items.firstOrNull { item ->
        item.isRecording && item.isActive && item.videoId == channelId
    }
}
