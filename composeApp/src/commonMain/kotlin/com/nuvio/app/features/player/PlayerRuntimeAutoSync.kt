package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.autosync.AutoSyncOverride
import com.nuvio.app.features.autosync.AutoSyncPlayerController
import com.nuvio.app.features.autosync.AutoSyncPreferencesRepository
import com.nuvio.app.features.autosync.AutoSyncState
import com.nuvio.app.features.autosync.AutoSyncSubtitleCandidate
import com.nuvio.app.features.autosync.AutoSyncSyncedSubtitle
import kotlinx.coroutines.flow.collect
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.subtitle_autosync_toast_failed
import nuvio.composeapp.generated.resources.subtitle_autosync_toast_not_needed
import nuvio.composeapp.generated.resources.subtitle_autosync_toast_partial
import nuvio.composeapp.generated.resources.subtitle_autosync_toast_synced
import org.jetbrains.compose.resources.getString

private fun List<AddonSubtitle>.toAutoSyncCandidates(
    headersByUrl: Map<String, Map<String, String>> = emptyMap(),
): List<AutoSyncSubtitleCandidate> =
    map { subtitle ->
        AutoSyncSubtitleCandidate(
            url = subtitle.url,
            language = subtitle.language,
            name = subtitle.addonName?.takeIf { it.isNotBlank() } ?: subtitle.display,
            headers = headersByUrl[subtitle.url].orEmpty(),
        )
    }

private fun PlayerScreenRuntime.externalSubtitleHeadersByUrl(): Map<String, Map<String, String>> =
    externalSubtitles.associate { it.url to it.headers.orEmpty() }

private fun PlayerScreenRuntime.currentAutoSyncCandidates(): List<AutoSyncSubtitleCandidate> =
    addonSubtitles.toAutoSyncCandidates(externalSubtitleHeadersByUrl())

internal fun PlayerScreenRuntime.configureAutoSyncController(
    controller: PlayerEngineController,
) {
    controller.setAutoSyncContent(
        contentType = activeAddonSubtitleType.takeIf { it.isNotBlank() },
        videoId = activeVideoId?.takeIf { it.isNotBlank() },
        filename = (activeSourceFilename ?: activeTorrentFilename)?.takeIf { it.isNotBlank() },
    )
    controller.setAutoSyncSubtitleCandidates(currentAutoSyncCandidates())
    controller.setAutoSyncOverrides(autoSyncOverrides.toMap())
    controller.setAutoSyncAppliedListener { subtitleUrl, delayMs ->
        val appliedSubtitle = addonSubtitles.firstOrNull { it.url == subtitleUrl }
        selectedAddonSubtitleId = appliedSubtitle?.selectionKey ?: subtitleUrl
        selectedSubtitleIndex = -1
        useCustomSubtitles = true
        preferredSubtitleSelectionApplied = true
        if (appliedSubtitle != null && isUserExplicitSubtitleSelection) {
            persistAddonSubtitlePreference(appliedSubtitle)
        }

        val appliedDelayMs = delayMs.coerceIn(
            SUBTITLE_DELAY_MIN_MS,
            SUBTITLE_DELAY_MAX_MS,
        )
        subtitleDelayMs = appliedDelayMs
        PlayerTrackPreferenceStorage.saveSubtitleDelayMs(
            playbackSession.videoId,
            appliedDelayMs,
        )
    }
}

/**
 * The user just picked this subtitle, so its AutoSync result gets a toast. Startup picks stay
 * silent: the chip in the subtitle panel already tells that story. Result feedback adapted from
 * Lucid's subtitle autosync (GPL-3.0, docs/subtitle-autosync.md).
 */
internal fun PlayerScreenRuntime.armSubtitleAutoSyncToast(url: String) {
    AutoSyncPreferencesRepository.ensureLoaded()
    subtitleAutoSyncToastUrl = url.takeIf {
        playerController is AutoSyncPlayerController &&
            AutoSyncPreferencesRepository.preferredSubtitleAutoSyncOnStart.value &&
            autoSyncOverrides[url] != AutoSyncOverride.DISABLED
    }
}

@Composable
internal fun PlayerScreenRuntime.BindAutoSyncRuntimeEffects() {
    LaunchedEffect(Unit) {
        AutoSyncSyncedSubtitle.status.collect { status ->
            val pendingUrl = subtitleAutoSyncToastUrl ?: return@collect
            if (status == null || status.url != pendingUrl) return@collect
            val message = when (status.state) {
                AutoSyncState.IN_PROGRESS -> return@collect
                AutoSyncState.SYNCED -> Res.string.subtitle_autosync_toast_synced
                AutoSyncState.PARTIAL -> Res.string.subtitle_autosync_toast_partial
                AutoSyncState.NOT_NEEDED -> Res.string.subtitle_autosync_toast_not_needed
                AutoSyncState.NO_FIT,
                AutoSyncState.NO_REFERENCE,
                AutoSyncState.FAILED,
                -> Res.string.subtitle_autosync_toast_failed
                AutoSyncState.DISABLED -> null
            }
            subtitleAutoSyncToastUrl = null
            if (message != null) NuvioToastController.show(getString(message))
        }
    }
    val activeController = playerController
    DisposableEffect(activeController) {
        // Runs once playerController is set, which Nuvio only does for the live playback key.
        activeController?.let { configureAutoSyncController(it) }
        onDispose { activeController?.setAutoSyncAppliedListener(null) }
    }
    LaunchedEffect(playerController, playbackSnapshot.isLoading, isLoadingAddonSubtitles, addonSubtitles) {
        // Add-ons can finish after Nuvio has completed its first track scan with no subtitle.
        // Retry that automatic pick only for AutoSync, while the user still has no selection.
        if (playerController !is AutoSyncPlayerController || playbackSnapshot.isLoading) return@LaunchedEffect
        if (!AutoSyncPreferencesRepository.preferredSubtitleAutoSyncOnStart.value) return@LaunchedEffect
        if (isLoadingAddonSubtitles || addonSubtitles.isEmpty()) return@LaunchedEffect
        if (!preferredSubtitleSelectionApplied || isUserExplicitSubtitleSelection) return@LaunchedEffect
        if (selectedSubtitleIndex >= 0 || selectedAddonSubtitleId != null) return@LaunchedEffect
        preferredSubtitleSelectionApplied = false
        refreshTracks()
    }
    LaunchedEffect(playerController, activeAddonSubtitleType, activeVideoId, activeSourceFilename, activeTorrentFilename) {
        playerController?.setAutoSyncContent(
            contentType = activeAddonSubtitleType.takeIf { it.isNotBlank() },
            videoId = activeVideoId?.takeIf { it.isNotBlank() },
            filename = (activeSourceFilename ?: activeTorrentFilename)?.takeIf { it.isNotBlank() },
        )
    }
    LaunchedEffect(playerController, externalSubtitles) {
        val controller = playerController ?: return@LaunchedEffect
        val headersByUrl = externalSubtitleHeadersByUrl()
        SubtitleRepository.addonSubtitles.collect { repositorySubtitles ->
            controller.setAutoSyncSubtitleCandidates(
                mergeStreamAndAddonSubtitles(
                    repositorySubtitles,
                    externalSubtitles,
                ).toAutoSyncCandidates(headersByUrl),
            )
        }
    }
}

/** The user picked an addon subtitle: let AutoSync check it without replacing their choice. */
internal fun PlayerScreenRuntime.attachSelectedAddonSubtitleWithAutoSync(url: String) {
    subtitleAutoSyncState = SubtitleAutoSyncUiState()
    playerController?.setSubtitleUriWithSelectedAutoSync(url)
}

/**
 * The user's own pick for this content: try it first and keep it if it fits; only when it does
 * not, look for another same-language subtitle that does.
 */
internal fun PlayerScreenRuntime.maybeAutoSyncRestoredSubtitleAtStart(url: String): Boolean {
    val controller = playerController ?: return false
    if (controller !is AutoSyncPlayerController) return false
    if (!AutoSyncPreferencesRepository.claimStartupRun(hashCode(), activePlaybackIdentity)) {
        return false
    }
    controller.setSubtitleUriWithRestoredAutoSync(url)
    return true
}

internal fun PlayerScreenRuntime.maybeAutoSyncPreferredSubtitleAtStart(
    subtitle: AddonSubtitle,
): Boolean {
    if (isUserExplicitSubtitleSelection) return false
    val preferredLanguage =
        normalizeLanguageCode(playerSettingsUiState.preferredSubtitleLanguage) ?: return false
    if (
        preferredLanguage.isBlank() ||
        preferredLanguage == SubtitleLanguageOption.NONE ||
        preferredLanguage == SubtitleLanguageOption.FORCED
    ) {
        return false
    }

    val controller = playerController ?: return false
    if (controller !is AutoSyncPlayerController) return false
    if (!AutoSyncPreferencesRepository.claimStartupRun(hashCode(), activePlaybackIdentity)) {
        return false
    }
    controller.setSubtitleUriWithAutoSync(subtitle.url)
    return true
}
