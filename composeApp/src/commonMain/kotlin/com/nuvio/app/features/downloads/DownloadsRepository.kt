package com.nuvio.app.features.downloads

import co.touchlab.kermit.Logger

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.core.sync.AppForegroundMonitor
import com.nuvio.app.core.sync.AppVisibility
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.buildP2pMagnetUri
import com.nuvio.app.features.player.SubtitleRequestExtras
import com.nuvio.app.features.player.addonSubtitleRequests
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

object DownloadsRepository {
    private val log = Logger.withTag("DownloadsRepository")
    private val _uiState = MutableStateFlow(DownloadsUiState())
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    private val _hasUnseenCompleted = MutableStateFlow(false)
    val hasUnseenCompleted: StateFlow<Boolean> = _hasUnseenCompleted.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val activeHandles = mutableMapOf<String, DownloadsTaskHandle>()
    private var hasLoaded = false
    private var isObservingInputs = false
    private var nextDownloadOrdinal = 0L
    private val lastProgressPersistAt = mutableMapOf<String, Long>()

    fun ensureLoaded() {
        if (hasLoaded) return
        loadFromDisk()
        observeInputs()
    }

    /** Restarts queued downloads when limits or network transport allow them again. */
    private fun observeInputs() {
        if (isObservingInputs) return
        isObservingInputs = true
        var lastAllowMobile: Boolean? = null
        combine(DownloadsSettingsRepository.concurrencyLimits, DownloadsSettingsRepository.allowMobileDataDownloads, DownloadNetworkGuard.transportState) { limits, allowMobile, _ ->
            Triple(limits, allowMobile, isDownloadNetworkAllowed())
        }
            .distinctUntilChanged()
            .onEach { (_, allowMobile, networkAllowed) ->
                if (!hasLoaded) return@onEach
                // Running transfers keep the network rule they started with, so restart them when it
                // changes. Where a restart loses progress (iOS), only do so when the rule gets stricter.
                val ruleChanged = lastAllowMobile != null && lastAllowMobile != allowMobile
                val becameWifiOnly = lastAllowMobile == true && !allowMobile
                lastAllowMobile = allowMobile
                if (!networkAllowed || becameWifiOnly || (ruleChanged && DownloadsPlatformDownloader.restartKeepsProgress)) {
                    val runningIds = _uiState.value.items
                        // A recording keeps the connection it started on:
                        // restarting it would lose the live moment.
                        .filter { it.status == DownloadStatus.Downloading && !it.isRecording }
                        .mapTo(mutableSetOf()) { it.id }
                    setStatus(runningIds, DownloadStatus.Queued)
                }
                advanceDownloadQueue()
            }
            .launchIn(scope)
        AppForegroundMonitor.events()
            .onEach { visibility -> if (visibility == AppVisibility.Foreground && hasLoaded) advanceDownloadQueue() }
            .launchIn(scope)
    }

    fun onProfileChanged() {
        SmartSeriesDownloads.onProfileChanged()
        loadFromDisk()
    }

    fun markCompletedSeen() {
        _hasUnseenCompleted.value = false
    }

    /**
     * Resets in-memory state on sign-out. Must not write storage: by the time this runs the
     * active profile has already been reset, so a write would land on another profile's key.
     * Unfinished records for every profile are removed by the platform storage wipe.
     */
    fun clearLocalState() {
        activeHandles.values.forEach(DownloadsTaskHandle::cancel)
        activeHandles.clear()
        lastProgressPersistAt.clear()
        hasLoaded = false
        _hasUnseenCompleted.value = false
        OfflineMetadataRepository.clear()
        SmartSeriesDownloads.clearLocalState()
        _uiState.value = DownloadsUiState()
        notifyLiveStatusPlatform()
    }

    fun getOfflineMetadata(showId: String): StoredOfflineMeta? {
        ensureLoaded()
        return OfflineMetadataRepository[showId]
    }

    fun findPlayableDownloadByVideoId(videoId: String?): DownloadItem? {
        ensureLoaded()
        val normalizedVideoId = videoId?.trim().orEmpty()
        if (normalizedVideoId.isBlank()) return null
        return _uiState.value.items.firstOrNull { item ->
            !item.isClip && !item.isRecording && item.videoId == normalizedVideoId && item.hasPlayableLocalFile()
        }
    }

    fun findPlayableDownload(
        parentMetaId: String,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        videoId: String? = null,
    ): DownloadItem? {
        ensureLoaded()
        val items = _uiState.value.items
        val normalizedParentMetaId = parentMetaId.trim()

        findPlayableDownloadByVideoId(videoId)?.let { return it }

        return if (seasonNumber != null && episodeNumber != null) {
            items.firstOrNull { item ->
                !item.isClip && !item.isRecording &&
                    item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == seasonNumber &&
                    item.episodeNumber == episodeNumber &&
                    item.hasPlayableLocalFile()
            }
        } else {
            items.firstOrNull { item ->
                !item.isClip && !item.isRecording &&
                    item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == null &&
                    item.episodeNumber == null &&
                    item.hasPlayableLocalFile()
            }
        }
    }

    fun playableLocalFileUri(item: DownloadItem): String? {
        ensureLoaded()
        if (item.status != DownloadStatus.Completed) return null
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return null

        if (resolvedUri != item.localFileUri) {
            mutateItem(item.id) { current ->
                if (current.fileName == item.fileName) {
                    current.copy(
                        localFileUri = resolvedUri,
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                    )
                } else {
                    current
                }
            }
        }

        return resolvedUri
    }

    fun enqueueFromStream(
        contentType: String,
        videoId: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        episodeThumbnail: String?,
        stream: StreamItem,
        episodeOverview: String? = null,
        showMeta: MetaDetails? = null,
    ): DownloadEnqueueResult {
        ensureLoaded()

        val directUrl = stream.playableDirectUrl
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        val torrentSource = if (directUrl == null) {
            val infoHash = stream.p2pInfoHash ?: return DownloadEnqueueResult.MissingUrl
            if (!P2pSettingsRepository.isVisible) {
                return DownloadEnqueueResult.UnsupportedFormat
            }
            P2pSettingsRepository.ensureLoaded()
            if (!P2pSettingsRepository.uiState.value.p2pEnabled) {
                return DownloadEnqueueResult.P2pDisabled
            }
            DownloadTorrentSource(
                infoHash = infoHash,
                fileIdx = stream.p2pFileIdx,
                filename = stream.behaviorHints.filename,
                trackers = stream.p2pTrackers,
            )
        } else {
            null
        }
        val sourceUrl = directUrl
            ?: torrentSource?.let { buildP2pMagnetUri(it.infoHash, it.trackers) }
            ?: return DownloadEnqueueResult.MissingUrl

        // A ClearKey file would be stored encrypted, with no keys to play it back.
        if ((torrentSource == null && !sourceUrl.isSupportedDownloadUrl()) || stream.behaviorHints.clearKeys != null) {
            return DownloadEnqueueResult.UnsupportedFormat
        }

        val now = DownloadsClock.nowEpochMs()
        val logicalKey = buildLogicalKey(
            parentMetaId = parentMetaId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
        )

        updateOfflineMetadata(
            meta = showMeta,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            videoId = videoId,
            episodeTitle = episodeTitle,
            episodeThumbnail = episodeThumbnail,
            episodeOverview = episodeOverview,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
        )
        val resolvedEpisodeThumbnail = episodeThumbnail ?: showMeta?.videos
            ?.firstOrNull { it.season == seasonNumber && it.episode == episodeNumber }
            ?.thumbnail

        val replacement = replaceExistingDownload(logicalKey)
        val replacedExisting = replacement != null
        val currentItems = _uiState.value.items.toMutableList()
        replacement?.let { currentItems.removeAll { item -> item.id == it.id } }
        val downloadId = nextDownloadId(now)
        val fileName = buildFileName(
            title = title,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            fallbackTitle = stream.streamLabel,
            sourceUrl = sourceUrl,
            sourceFileName = stream.behaviorHints.filename,
            downloadId = downloadId,
        )

        val queuedItem = DownloadItem(
            id = downloadId,
            contentType = contentType,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            videoId = videoId,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            episodeThumbnail = resolvedEpisodeThumbnail,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            bingeGroup = stream.behaviorHints.bingeGroup?.trim()?.takeIf { it.isNotEmpty() },
            sourceUrl = sourceUrl,
            sourceHeaders = sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizeResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
            torrentSource = torrentSource,
            subtitleRequests = addonSubtitleRequests(
                type = contentType,
                videoId = videoId,
                extras = SubtitleRequestExtras.from(stream.behaviorHints, sourceUrl),
            ),
            sourceSubtitles = stream.externalSubtitles,
            localFileUri = null,
            fileName = fileName,
            status = DownloadStatus.Queued,
            downloadedBytes = 0L,
            totalBytes = null,
            errorMessage = null,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        currentItems.add(0, queuedItem)
        publish(currentItems)
        persist()
        advanceDownloadQueue()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: queuedItem

        return if (item.status == DownloadStatus.Queued) {
            DownloadEnqueueResult.Queued
        } else if (replacedExisting) {
            DownloadEnqueueResult.Replaced
        } else {
            DownloadEnqueueResult.Started
        }
    }

    /**
     * Queues a trecho (clip) of the title playing now. Same queue, list and
     * gates as a full download (network policy, concurrency, 500 MB free
     * space in [DownloadQueuePolicy]); only the transfer cuts instead of
     * copying the whole file. The caller (player panel) has already refused
     * torrent/DRM/external-audio sources with a clear message; this still
     * re-checks the range and the URL kind so nothing uncuttable is queued.
     */
    fun enqueueClip(
        contentType: String,
        videoId: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        episodeThumbnail: String?,
        streamTitle: String,
        streamSubtitle: String?,
        providerName: String,
        providerAddonId: String?,
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
        clipStartMs: Long,
        clipEndMs: Long,
    ): DownloadEnqueueResult {
        ensureLoaded()
        if (!isValidClipRange(clipStartMs, clipEndMs)) {
            return DownloadEnqueueResult.UnsupportedFormat
        }
        val url = sourceUrl.trim()
        if (clipSourceKind(url) == ClipSourceKind.Unsupported) {
            return DownloadEnqueueResult.UnsupportedFormat
        }

        val now = DownloadsClock.nowEpochMs()
        val logicalKey = buildClipLogicalKey(
            parentMetaId = parentMetaId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            clipStartMs = clipStartMs,
            clipEndMs = clipEndMs,
        )
        val replacement = replaceExistingDownload(logicalKey)
        val replacedExisting = replacement != null
        val currentItems = _uiState.value.items.toMutableList()
        replacement?.let { currentItems.removeAll { item -> item.id == it.id } }
        val downloadId = nextDownloadId(now)
        val fileName = buildClipFileName(
            title = title,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            clipStartMs = clipStartMs,
            clipEndMs = clipEndMs,
            sourceUrl = url,
            downloadId = downloadId,
        )

        val queuedItem = DownloadItem(
            id = downloadId,
            contentType = contentType,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            videoId = videoId,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            episodeThumbnail = episodeThumbnail,
            streamTitle = streamTitle,
            streamSubtitle = streamSubtitle,
            providerName = providerName,
            providerAddonId = providerAddonId,
            bingeGroup = null,
            sourceUrl = url,
            sourceHeaders = sanitizeRequestHeaders(sourceHeaders),
            sourceResponseHeaders = emptyMap(),
            torrentSource = null,
            subtitleRequests = emptyList(),
            sourceSubtitles = emptyList(),
            localFileUri = null,
            fileName = fileName,
            status = DownloadStatus.Queued,
            downloadedBytes = 0L,
            totalBytes = null,
            errorMessage = null,
            clipStartMs = clipStartMs,
            clipEndMs = clipEndMs,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        currentItems.add(0, queuedItem)
        publish(currentItems)
        persist()
        advanceDownloadQueue()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: queuedItem

        return if (item.status == DownloadStatus.Queued) {
            DownloadEnqueueResult.Queued
        } else if (replacedExisting) {
            DownloadEnqueueResult.Replaced
        } else {
            DownloadEnqueueResult.Started
        }
    }

    /** The active recording of [channelId], if this channel is recording now. */
    fun activeRecordingForChannel(channelId: String): DownloadItem? {
        ensureLoaded()
        return _uiState.value.items.firstOrNull { item ->
            item.isRecording && item.isActive && item.videoId == channelId
        }
    }

    fun activeRecordings(): List<DownloadItem> {
        ensureLoaded()
        return _uiState.value.items.filter { it.isRecording && it.isActive }
    }

    /**
     * Starts recording a live channel now. Same list, notification and
     * storage gate as downloads, but it starts immediately: queueing a
     * live recording behind other downloads (or the Wi-Fi-only rule)
     * would silently miss the moment the person asked to record. The
     * panel says recording uses the current connection. Refusals are
     * explicit results, never a silent queue: storage under the 500 MB
     * gate, this channel already recording, or the concurrent cap.
     */
    fun enqueueRecording(
        channelId: String,
        channelName: String,
        programTitle: String?,
        plannedEndEpochMs: Long?,
        logo: String?,
        group: String?,
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
        alternates: List<RecordingAlternateSource>,
    ): RecordingStartResult {
        ensureLoaded()
        val url = sourceUrl.trim()
        if (liveRecordingSourceKind(url) == LiveRecordingSourceKind.Unsupported) {
            return RecordingStartResult.Unsupported
        }
        if (activeRecordingForChannel(channelId) != null) {
            return RecordingStartResult.AlreadyRecording
        }
        if (activeRecordings().size >= RECORDING_MAX_CONCURRENT) {
            return RecordingStartResult.LimitReached
        }
        if (!hasEnoughFreeSpaceForDownload()) {
            return RecordingStartResult.StorageLow
        }

        val now = DownloadsClock.nowEpochMs()
        val downloadId = nextDownloadId(now)
        val cleanChannel = channelName.trim().ifBlank { "Live TV" }
        val cleanProgram = programTitle?.trim()?.takeIf { it.isNotBlank() }
        val fileName = buildRecordingFileName(
            channelName = cleanChannel,
            programTitle = cleanProgram,
            startedAtEpochMs = now,
            downloadId = downloadId,
        )
        val item = DownloadItem(
            id = downloadId,
            contentType = "recording",
            parentMetaId = "live-recording:$downloadId",
            parentMetaType = "recording",
            videoId = channelId,
            title = cleanProgram ?: cleanChannel,
            logo = logo,
            poster = logo,
            background = null,
            seasonNumber = null,
            episodeNumber = null,
            episodeTitle = null,
            episodeThumbnail = logo,
            streamTitle = cleanChannel,
            streamSubtitle = group,
            providerName = "Live TV",
            providerAddonId = null,
            bingeGroup = null,
            sourceUrl = url,
            sourceHeaders = sanitizeRequestHeaders(sourceHeaders),
            sourceResponseHeaders = emptyMap(),
            torrentSource = null,
            subtitleRequests = emptyList(),
            sourceSubtitles = emptyList(),
            localFileUri = null,
            fileName = fileName,
            status = DownloadStatus.Downloading,
            downloadedBytes = 0L,
            totalBytes = null,
            errorMessage = null,
            recordingChannelName = cleanChannel,
            recordingProgramTitle = cleanProgram,
            recordingStartedAtEpochMs = now,
            recordingPlannedEndEpochMs = plannedEndEpochMs?.takeIf { it > now },
            recordingAlternates = alternates
                .filter { alternate ->
                    liveRecordingSourceKind(alternate.url) != LiveRecordingSourceKind.Unsupported &&
                        alternate.url.trim() != url
                }
                .distinctBy { it.url.trim() }
                .map { alternate ->
                    alternate.copy(
                        url = alternate.url.trim(),
                        headers = sanitizeRequestHeaders(alternate.headers),
                    )
                },
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        publish(listOf(item) + _uiState.value.items)
        persist()
        startDownload(item)
        return RecordingStartResult.Started
    }

    /**
     * Stops a recording and finalizes what was saved as a playable
     * Completed item. The item stays Downloading until the transfer
     * confirms the file is closed; cancelling/deleting stays the way
     * to throw a recording away.
     */
    fun stopRecording(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (!item.isRecording || !item.isActive) return
        if (!DownloadsPlatformDownloader.requestStopRecording(item)) {
            // No live transfer owns it (e.g. restored as Queued): nothing
            // was recorded in this session, so fail clearly instead of
            // leaving a recording that never ends.
            mutateItem(downloadId) { current ->
                current.copy(
                    status = DownloadStatus.Failed,
                    errorMessage = runBlocking {
                        getString(Res.string.player_live_record_failed_empty)
                    },
                    recordingEndedAtEpochMs = DownloadsClock.nowEpochMs(),
                    updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                )
            }
            advanceDownloadQueue()
        }
    }

    /**
     * Platform notice for a recording already in the list (backup copy
     * took over, cap hit, stream ended). Only applies while the
     * repository is loaded; a background job finishing without the UI
     * leaves the notice on the transfer record, which restore reads.
     */
    internal fun applyRecordingNoticeIfLoaded(downloadId: String, notice: String) {
        if (!hasLoaded) return
        mutateItem(downloadId) { current ->
            if (current.isRecording && current.recordingNotice != notice) {
                current.copy(recordingNotice = notice)
            } else {
                current
            }
        }
        persist()
    }

    internal fun applyRecordingOutcomeIfLoaded(
        downloadId: String,
        endedAtEpochMs: Long,
        notice: String?,
        mediaDurationMs: Long? = null,
    ) {
        if (!hasLoaded) return
        mutateItem(downloadId) { current ->
            if (current.isRecording) {
                current.copy(
                    recordingEndedAtEpochMs = endedAtEpochMs,
                    recordingNotice = notice ?: current.recordingNotice,
                    mediaDurationMs = mediaDurationMs ?: current.mediaDurationMs,
                )
            } else {
                current
            }
        }
        persist()
    }

    private fun updateOfflineMetadata(
        meta: MetaDetails?, parentMetaId: String, parentMetaType: String, title: String,
        logo: String?, poster: String?, background: String?, videoId: String, episodeTitle: String?,
        episodeThumbnail: String?, episodeOverview: String?, seasonNumber: Int?, episodeNumber: Int?,
    ) {
        if (meta != null) {
            OfflineMetadataRepository.merge(meta)
        } else {
            OfflineMetadataRepository.recordBasic(
                showId = parentMetaId, type = parentMetaType, title = title, logo = logo,
                poster = poster, background = background,
                episode = if (seasonNumber != null && episodeNumber != null) StoredDownloadedVideoMeta(
                    id = videoId, title = episodeTitle.orEmpty(), thumbnail = episodeThumbnail,
                    season = seasonNumber, episode = episodeNumber, overview = episodeOverview,
                ) else null,
            )
        }
    }

    private fun replaceExistingDownload(logicalKey: String): DownloadItem? {
        val existing = _uiState.value.items.firstOrNull { it.logicalContentKey == logicalKey } ?: return null
        dropHandle(existing.id)?.cancel()
        DownloadsPlatformDownloader.removeFile(playableLocalFileUri(existing) ?: existing.localFileUri)
        DownloadsPlatformDownloader.removePartialFile(existing.fileName)
        return existing
    }

    /** Starts queued downloads until the concurrency limits or network policy stop it. */
    fun advanceDownloadQueue() {
        ensureLoaded()
        val policy = DownloadQueuePolicy.current()
        val items = _uiState.value.items.toMutableList()
        val started = mutableListOf<DownloadItem>()
        while (true) {
            val next = policy.nextToStart(items) ?: break
            val replacement = next.copy(status = DownloadStatus.Downloading, updatedAtEpochMs = DownloadsClock.nowEpochMs(), errorMessage = null)
            val index = items.indexOfFirst { it.id == next.id }
            if (index < 0) break
            items[index] = replacement
            started += replacement
        }
        if (started.isNotEmpty()) {
            publish(items)
            persist()
            started.forEach(::startDownload)
        }
    }

    fun pauseDownload(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId }
        if (item?.isRecording == true) {
            stopRecording(downloadId)
            return
        }
        pauseDownloads(listOf(downloadId))
    }

    fun pauseActiveDownloads() {
        pauseActiveDownloadsMatching { true }
    }

    /** Pauses the download if it is running or queued; otherwise resumes or retries it. */
    fun togglePause(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.isRecording) {
            if (item.isActive) stopRecording(downloadId)
            return
        }
        if (item.isActive) pauseDownload(downloadId) else resumeDownload(downloadId)
    }

    /** Pauses every active episode of [showId], or resumes them all when none is active. */
    fun toggleShowPause(showId: String) {
        val isAnyActive = _uiState.value.items.any { it.parentMetaId == showId && it.isActive }
        if (isAnyActive) pauseActiveDownloadsMatching { it.parentMetaId == showId } else resumeOrRetrySeriesDownloads(showId)
    }

    /** Pauses every matching active item in one update before advancing the queue. */
    private fun pauseActiveDownloadsMatching(predicate: (DownloadItem) -> Boolean) {
        ensureLoaded()
        val current = _uiState.value.items
        val targets = current.filter { it.isActive && !it.isRecording && predicate(it) }
        if (targets.isEmpty()) return
        val ids = targets.mapTo(mutableSetOf()) { it.id }
        setStatus(ids, DownloadStatus.Paused)
        advanceDownloadQueue()
    }

    private fun setStatus(ids: Set<String>, status: DownloadStatus) {
        if (ids.isEmpty()) return
        val current = _uiState.value.items
        ids.forEach { dropHandle(it)?.cancel() }
        val now = DownloadsClock.nowEpochMs()
        publish(current.map { item ->
            if (item.id in ids) item.copy(status = status, updatedAtEpochMs = now, errorMessage = null) else item
        })
        persist()
    }

    /** Resumes paused episodes of [seriesId] and retries its failed ones. */
    private fun resumeOrRetrySeriesDownloads(seriesId: String) {
        ensureLoaded()
        _uiState.value.items
            .filter { it.parentMetaId == seriesId && it.isResumable }
            .map { it.id }
            .let(::resumeDownloads)
    }

    /** Resumes every paused download and retries every failed one. */
    fun resumeOrRetryAllDownloads() {
        ensureLoaded()
        _uiState.value.items
            .filter { it.isResumable }
            .map { it.id }
            .let(::resumeDownloads)
    }

    fun resumePausedDownloads() {
        ensureLoaded()
        _uiState.value.items
            .filter { it.status == DownloadStatus.Paused }
            .map { it.id }
            .forEach(::resumeDownload)
    }

    fun resumeDownload(downloadId: String) {
        resumeDownloads(listOf(downloadId))
    }

    /** Requeues paused and failed downloads; the queue starts items in persisted creation order. */
    fun resumeDownloads(ids: Collection<String>) {
        ensureLoaded()
        val current = _uiState.value.items
        val itemsById = current.associateBy { it.id }
        val toResume = ids.distinct().mapNotNull { itemsById[it] }.filter { it.isResumable }
        if (toResume.isEmpty()) return

        val now = DownloadsClock.nowEpochMs()
        val resetById = toResume.associate { item ->
            val reset = item.copy(
                status = DownloadStatus.Queued,
                errorMessage = null,
                localFileUri = null,
                updatedAtEpochMs = now,
            )
            item.id to reset
        }

        publish(current.map { resetById[it.id] ?: it })
        persist()
        advanceDownloadQueue()
    }

    fun pauseDownloads(downloadIds: Collection<String>) {
        pauseActiveDownloadsMatching { it.id in downloadIds }
    }

    internal fun reattachBackgroundDownload(downloadId: String) {
        if (!hasLoaded) return
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        dropHandle(downloadId)?.cancel()
        val restored = DownloadsPlatformDownloader.restoreItem(item)
        replaceItem(restored)
        persist()
        if (restored.status == DownloadStatus.Downloading) startDownload(restored)
    }

    fun cancelDownload(downloadId: String) {
        cancelDownloads(listOf(downloadId))
    }

    fun cancelDownloads(downloadIds: Collection<String>) {
        ensureLoaded()
        val ids = downloadIds.toSet()
        val current = _uiState.value.items
        val targets = current.filter { it.id in ids }
        if (targets.isEmpty()) return
        targets.forEach { item ->
            dropHandle(item.id)?.cancel()
            val uri = DownloadsPlatformDownloader.resolveLocalFileUri(item.localFileUri, item.fileName) ?: item.localFileUri
            DownloadsPlatformDownloader.removeFile(uri)
            DownloadsPlatformDownloader.removePartialFile(item.fileName)
        }
        val remainingItems = current.filterNot { it.id in ids }
        targets.map { it.parentMetaId }.distinct().forEach { parentId ->
            if (remainingItems.none { it.parentMetaId == parentId }) OfflineMetadataRepository.remove(parentId)
        }
        val wasDownloading = targets.any { it.status == DownloadStatus.Downloading }
        publish(remainingItems)
        persist()
        if (wasDownloading) {
            advanceDownloadQueue()
        }
    }

    private fun loadFromDisk() {
        OfflineMetadataRepository.reload()
        _hasUnseenCompleted.value = false
        hasLoaded = true
        val payload = DownloadsStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) {
            OfflineMetadataRepository.ensureLoaded()
            _uiState.value = DownloadsUiState()
            OfflineMetadataRepository.setDownloads(emptyList())
            notifyLiveStatusPlatform()
            return
        }

        val decoded = DownloadsCodec.decodePayload(payload)
        OfflineMetadataRepository.migrateLegacy(decoded.showMetadata)

        var shouldPersistNormalized = false
        val normalized = decoded.items
            .map { item ->
                // Restore de plataforma que falha num item nao derruba a
                // entrada no perfil nem os outros itens.
                val statusNormalized = runCatching {
                    DownloadsPlatformDownloader.restoreItem(item)
                }.onFailure { error ->
                    log.e(error) { "Download restore failed for item" }
                }.getOrDefault(item)

                val localUriNormalized = normalizeCompletedLocalFileUri(statusNormalized)
                if (localUriNormalized != item) {
                    shouldPersistNormalized = true
                }
                localUriNormalized
            }

        val restorePolicy = DownloadQueuePolicy.current()
        val keptDownloading = mutableListOf<DownloadItem>()

        val queuedNormalized = normalized.map { item ->
            if (item.status == DownloadStatus.Downloading) {
                if (item.isRecording || restorePolicy.canStart(item.showKey, keptDownloading)) {
                    keptDownloading += item
                    item
                } else {
                    shouldPersistNormalized = true
                    runCatching { DownloadsPlatformDownloader.pauseRestoredItem(item) }
                        .onFailure { error -> log.e(error) { "Download pause-restore failed for item" } }
                    item.copy(status = DownloadStatus.Queued)
                }
            } else {
                item
            }
        }

        _uiState.value = DownloadsUiState(queuedNormalized)
        OfflineMetadataRepository.setDownloads(queuedNormalized)
        notifyLiveStatusPlatform()
        if (shouldPersistNormalized) {
            persist()
        }
        queuedNormalized
            .filter { it.status == DownloadStatus.Downloading && it.id !in activeHandles }
            .forEach(::startDownload)
        advanceDownloadQueue()
    }

    private fun startDownload(item: DownloadItem) {
        val request = DownloadPlatformRequest(item)

        // Falha sincrona da plataforma (scheduler/store) vira item Failed,
        // nunca crash de quem chamou (entrada no perfil, fila).
        val handle = runCatching {
            DownloadsPlatformDownloader.start(
            request = request,
            onProgress = { downloadedBytes, totalBytes ->
                scope.launch {
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) {
                            current
                        } else {
                            current.copy(
                                downloadedBytes = downloadedBytes.coerceAtLeast(0L),
                                totalBytes = totalBytes?.takeIf { it > 0L },
                                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                                errorMessage = null,
                            )
                        }
                    }
                }
            },
            onSuccess = { localFileUri, totalBytes ->
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) return@mutateItem current
                        // O registro da plataforma guarda o desfecho do
                        // trecho/gravacao (faixa real, fim, duracao
                        // sondada); sem trazer p/ ca, a lista/player so
                        // viam isso no proximo restore.
                        val completed = runCatching {
                            DownloadsPlatformDownloader.restoreItem(current)
                        }.getOrNull()
                        current.copy(
                            status = DownloadStatus.Completed,
                            localFileUri = localFileUri,
                            clipActualStartMs = completed?.clipActualStartMs
                                ?: current.clipActualStartMs,
                            clipActualEndMs = completed?.clipActualEndMs
                                ?: current.clipActualEndMs,
                            recordingEndedAtEpochMs = completed?.recordingEndedAtEpochMs
                                ?: current.recordingEndedAtEpochMs,
                            recordingNotice = completed?.recordingNotice
                                ?: current.recordingNotice,
                            mediaDurationMs = completed?.mediaDurationMs
                                ?: current.mediaDurationMs,
                            downloadedBytes = if (totalBytes != null && totalBytes > 0L) {
                                totalBytes
                            } else {
                                current.downloadedBytes
                            },
                            totalBytes = totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                            errorMessage = null,
                            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                        )
                    }
                    advanceDownloadQueue()
                }
            },
            onFailure = { message ->
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) {
                            current
                        } else {
                            current.copy(
                                status = DownloadStatus.Failed,
                                errorMessage = if (downloadAccessDeniedHttpCode(message) != null) {
                                    runBlocking { getString(Res.string.downloads_failed_access_denied) }
                                } else {
                                    message.ifBlank { runBlocking { getString(Res.string.download_failed) } }
                                },
                                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                            )
                        }
                    }
                    advanceDownloadQueue()
                }
            },
            onPaused = {
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) return@mutateItem current
                        current.copy(status = DownloadStatus.Paused, errorMessage = null)
                    }
                    advanceDownloadQueue()
                }
            },
            onQueued = {
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status == DownloadStatus.Downloading) current.copy(status = DownloadStatus.Queued, errorMessage = null) else current
                    }
                }
            },
            )
        }.getOrElse { error ->
            log.e(error) { "Download start failed for item" }
            mutateItem(item.id) { current ->
                current.copy(
                    status = DownloadStatus.Failed,
                    errorMessage = runBlocking { getString(Res.string.download_failed) },
                    updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                )
            }
            return
        }

        activeHandles[item.id] = handle
    }

    private fun mutateItem(downloadId: String, transform: (DownloadItem) -> DownloadItem) {
        var changed = false
        val updated = _uiState.value.items.map { item ->
            if (item.id == downloadId) {
                changed = true
                transform(item)
            } else {
                item
            }
        }

        if (changed) {
            publish(updated)
            val item = updated.firstOrNull { it.id == downloadId }
            if (item == null || item.status != DownloadStatus.Downloading || shouldPersistProgress(item)) persist()
        }
    }

    /** Forgets a transfer's handle and its progress-save timestamp. */
    private fun dropHandle(downloadId: String): DownloadsTaskHandle? {
        lastProgressPersistAt.remove(downloadId)
        return activeHandles.remove(downloadId)
    }

    private fun shouldPersistProgress(item: DownloadItem): Boolean {
        val now = DownloadsClock.nowEpochMs()
        val previous = lastProgressPersistAt[item.id] ?: 0L
        if (now - previous < PROGRESS_PERSIST_INTERVAL_MS) return false
        lastProgressPersistAt[item.id] = now
        return true
    }

    private fun replaceItem(item: DownloadItem) {
        val updated = _uiState.value.items.map { existing ->
            if (existing.id == item.id) item else existing
        }
        publish(updated)
    }

    private fun publish(items: List<DownloadItem>) {
        val previousStatuses = _uiState.value.items.associate { it.id to it.status }
        if (items.any { it.status == DownloadStatus.Completed && previousStatuses[it.id].let { status -> status != null && status != DownloadStatus.Completed } }) {
            _hasUnseenCompleted.value = true
        }
        _uiState.value = DownloadsUiState(
            items = items,
        )
        OfflineMetadataRepository.setDownloads(items)
        notifyLiveStatusPlatform()
    }

    private fun notifyLiveStatusPlatform() {
        runCatching {
            DownloadsLiveStatusPlatform.onItemsChanged(_uiState.value.items)
        }
    }

    private fun persist() {
        DownloadsStorage.savePayload(DownloadsCodec.encodePayload(_uiState.value.items))
    }

    private fun nextDownloadId(nowEpochMs: Long): String {
        nextDownloadOrdinal += 1L
        return buildString {
            append(nowEpochMs.toString(36))
            append('_')
            append(nextDownloadOrdinal.toString(36))
        }
    }

    private fun normalizeCompletedLocalFileUri(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.Completed) return item
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return item
        return if (resolvedUri != item.localFileUri) {
            item.copy(localFileUri = resolvedUri)
        } else {
            item
        }
    }
}

internal fun DownloadItem.hasPlayableLocalFile(): Boolean =
    status == DownloadStatus.Completed &&
        DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = localFileUri,
            destinationFileName = fileName,
        ) != null

@Serializable
internal data class StoredDownloadsPayload(
    val items: List<DownloadItem> = emptyList(),
    val showMetadata: Map<String, StoredOfflineMeta> = emptyMap(),
)

@Serializable
private data class StoredDownloadItemsPayload(val items: List<DownloadItem> = emptyList())

internal object DownloadsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodePayload(payload: String): StoredDownloadsPayload = runCatching {
        val root = json.parseToJsonElement(payload) as? kotlinx.serialization.json.JsonObject
            ?: return StoredDownloadsPayload()
        val items = (root["items"] as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { element -> runCatching { json.decodeFromJsonElement<DownloadItem>(element) }.getOrNull() }
        val metadata = runCatching {
            root["showMetadata"]?.let { json.decodeFromJsonElement<Map<String, StoredOfflineMeta>>(it) }.orEmpty()
        }.getOrDefault(emptyMap())
        StoredDownloadsPayload(items = items, showMetadata = metadata)
    }.getOrDefault(StoredDownloadsPayload())

    fun encodePayload(items: Collection<DownloadItem>): String =
        json.encodeToString(StoredDownloadItemsPayload(items = items.toList()))
}

private const val PROGRESS_PERSIST_INTERVAL_MS = 5_000L

private fun sanitizeRequestHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (
                normalizedKey.isBlank() ||
                normalizedValue.isBlank() ||
                normalizedKey.equals("Accept-Encoding", ignoreCase = true) ||
                normalizedKey.equals("Range", ignoreCase = true)
            ) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

private fun sanitizeResponseHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (normalizedKey.isBlank() || normalizedValue.isBlank()) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

internal fun buildLogicalKey(
    parentMetaId: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
): String = if (seasonNumber != null && episodeNumber != null) {
    "${parentMetaId.trim()}|$seasonNumber|$episodeNumber"
} else {
    "${parentMetaId.trim()}|movie"
}

internal fun buildClipLogicalKey(
    parentMetaId: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    clipStartMs: Long,
    clipEndMs: Long,
): String =
    "${parentMetaId.trim()}|clip|${seasonNumber ?: -1}|${episodeNumber ?: -1}|$clipStartMs|$clipEndMs"

/**
 * "Title S01E02 clip 12-34_13-04_<id>.ts" — title and marked times in the
 * name, never anything from the source URL (tokens stay out of file names).
 */
private fun buildClipFileName(
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    clipStartMs: Long,
    clipEndMs: Long,
    sourceUrl: String,
    downloadId: String,
): String {
    val baseTitle = buildString {
        append(title.ifBlank { "clip" })
        if (seasonNumber != null && episodeNumber != null) {
            append(" S")
            append(seasonNumber.toString().padStart(2, '0'))
            append('E')
            append(episodeNumber.toString().padStart(2, '0'))
        }
        append(" clip ")
        append(clipTimeForFileName(clipStartMs))
        append('_')
        append(clipTimeForFileName(clipEndMs))
    }
    return buildString {
        append(baseTitle.sanitizeFileName().ifBlank { "clip" }.take(92))
        append('_')
        append(downloadId)
        append('.')
        append(clipFileExtension(sourceUrl))
    }
}

/**
 * "Channel - Program 2026-12-26 21-30_<id>.ts" — channel, program and
 * start time in the name, never anything from the source URL.
 */
private fun buildRecordingFileName(
    channelName: String,
    programTitle: String?,
    startedAtEpochMs: Long,
    downloadId: String,
): String {
    val started = kotlin.time.Instant.fromEpochMilliseconds(startedAtEpochMs)
        .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
    val stamp = buildString {
        append(started.year.toString().padStart(4, '0'))
        append('-')
        append(started.monthNumber.toString().padStart(2, '0'))
        append('-')
        append(started.dayOfMonth.toString().padStart(2, '0'))
        append(' ')
        append(started.hour.toString().padStart(2, '0'))
        append('-')
        append(started.minute.toString().padStart(2, '0'))
    }
    val baseTitle = buildString {
        append(channelName.ifBlank { "Live TV" })
        if (!programTitle.isNullOrBlank() && programTitle != channelName) {
            append(" - ")
            append(programTitle)
        }
        append(' ')
        append(stamp)
    }
    return buildString {
        append(baseTitle.sanitizeFileName().ifBlank { "recording" }.take(92))
        append('_')
        append(downloadId)
        append(".ts")
    }
}

private fun buildFileName(
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    episodeTitle: String?,
    fallbackTitle: String,
    sourceUrl: String,
    sourceFileName: String?,
    downloadId: String,
): String {
    val baseTitle = if (seasonNumber != null && episodeNumber != null) {
        buildString {
            append(title)
            append(" S")
            append(seasonNumber.toString().padStart(2, '0'))
            append('E')
            append(episodeNumber.toString().padStart(2, '0'))
            if (!episodeTitle.isNullOrBlank()) {
                append(' ')
                append(episodeTitle)
            }
        }
    } else {
        title.ifBlank { fallbackTitle }
    }

    val extension = sourceUrl.fileExtensionFromUrl()
        ?: sourceFileName?.fileExtensionFromUrl()
        ?: "mp4"
    return buildString {
        append(baseTitle.sanitizeFileName().ifBlank { "download" }.take(92))
        append('_')
        append(downloadId)
        append('.')
        append(extension)
    }
}

private fun String.sanitizeFileName(): String =
    trim().replace(Regex("[^A-Za-z0-9._ -]"), "_")

private fun String.fileExtensionFromUrl(): String? {
    val withoutQuery = substringBefore('?').substringBefore('#')
    val suffix = withoutQuery.substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
        .trim()

    return suffix.takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
}

internal fun String.isSupportedDownloadUrl(): Boolean {
    val normalized = trim().lowercase()
    if (normalized.startsWith("magnet:")) return false
    if (normalized.endsWith(".m3u8") || normalized.contains(".m3u8?")) return false
    if (normalized.endsWith(".mpd") || normalized.contains(".mpd?")) return false
    if (normalized.endsWith(".torrent") || normalized.contains(".torrent?")) return false
    return normalized.startsWith("http://") || normalized.startsWith("https://")
}
