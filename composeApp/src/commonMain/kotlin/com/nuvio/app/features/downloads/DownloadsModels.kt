package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamAutoPlaySource
import com.nuvio.app.features.player.SubtitleAddonRequest
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.serialization.Serializable
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_enqueue_missing_url
import nuvio.composeapp.generated.resources.downloads_enqueue_p2p_disabled
import nuvio.composeapp.generated.resources.downloads_enqueue_replaced
import nuvio.composeapp.generated.resources.downloads_enqueue_queued
import nuvio.composeapp.generated.resources.downloads_enqueue_started
import nuvio.composeapp.generated.resources.downloads_enqueue_unsupported_format
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.StringResource
import nuvio.composeapp.generated.resources.downloads_resolution_720p
import nuvio.composeapp.generated.resources.downloads_resolution_1080p
import nuvio.composeapp.generated.resources.downloads_resolution_2160p

@Serializable
enum class DownloadStatus {
    Queued,
    Downloading,
    Paused,
    Completed,
    Failed,
}

enum class DownloadPreferredResolution(
    val resolution: Int,
    val label: StringResource,
) {
    P720(720, Res.string.downloads_resolution_720p),
    P1080(1080, Res.string.downloads_resolution_1080p),
    P2160(2160, Res.string.downloads_resolution_2160p);

    companion object {
        val DEFAULT = P1080

        fun fromStorage(value: String?): DownloadPreferredResolution =
            entries.firstOrNull { it.name == value?.trim() } ?: DEFAULT
    }
}

/** A user-adjustable cap on how many downloads may run at once. */
enum class DownloadConcurrencyLimit(
    val storageKey: String,
    val defaultValue: Int,
) {
    TotalDownloads("max_download_concurrency", 3),
    EpisodesPerShow("max_series_episode_concurrency", 1),
    ConcurrentShows("max_concurrent_shows", 1);

    fun clamp(value: Int): Int = value.coerceIn(1, MAX_VALUE)

    companion object {
        const val MAX_VALUE = 5
    }
}

@Serializable
data class SmartDownloadsSettings(
    val enabled: Boolean = false,
    val autoDeleteWatched: Boolean = false,
    val autoDownloadNext: Boolean = false,
    val autoDownloadTriggerPercent: Int = DEFAULT_TRIGGER_PERCENT,
    /** How many upcoming episodes Smart Downloads keeps downloaded/queued per opted-in show. */
    val keepNextCount: Int = DEFAULT_KEEP_NEXT_COUNT,
    val sourceScope: StreamAutoPlaySource = StreamAutoPlaySource.ALL_SOURCES,
    val selectedAddons: Set<String> = emptySet(),
    val selectedPlugins: Set<String> = emptySet(),
) {
    val searchesAllSources: Boolean
        get() = sourceScope == StreamAutoPlaySource.ALL_SOURCES && selectedAddons.isEmpty() && selectedPlugins.isEmpty()

    val isEnabled: Boolean
        get() = autoDeleteWatched || autoDownloadNext

    companion object {
        const val START_TRIGGER_PERCENT = 5
        const val DEFAULT_TRIGGER_PERCENT = 25
        val TRIGGER_PERCENT_OPTIONS: List<Int> = listOf(5, 10, 25, 50, 75, 90)
        const val DEFAULT_KEEP_NEXT_COUNT = 2
        val KEEP_NEXT_COUNT_OPTIONS: List<Int> = listOf(1, 2, 3, 5)

        fun normalizeTriggerPercent(percent: Int): Int {
            if (percent in TRIGGER_PERCENT_OPTIONS) return percent
            return TRIGGER_PERCENT_OPTIONS.minByOrNull { kotlin.math.abs(it - percent) } ?: DEFAULT_TRIGGER_PERCENT
        }

        fun normalizeKeepNextCount(count: Int): Int {
            if (count in KEEP_NEXT_COUNT_OPTIONS) return count
            return KEEP_NEXT_COUNT_OPTIONS.minByOrNull { kotlin.math.abs(it - count) } ?: DEFAULT_KEEP_NEXT_COUNT
        }
    }
}

@Serializable
data class DownloadItem(
    val id: String,
    val contentType: String,
    val parentMetaId: String,
    val parentMetaType: String,
    val videoId: String,
    val title: String,
    val logo: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val episodeThumbnail: String? = null,
    val streamTitle: String,
    val streamSubtitle: String? = null,
    val providerName: String,
    val providerAddonId: String? = null,
    val bingeGroup: String? = null,
    val sourceUrl: String,
    val sourceHeaders: Map<String, String> = emptyMap(),
    val sourceResponseHeaders: Map<String, String> = emptyMap(),
    val torrentSource: DownloadTorrentSource? = null,
    val subtitleRequests: List<SubtitleAddonRequest> = emptyList(),
    val sourceSubtitles: List<StreamSubtitle> = emptyList(),
    val localFileUri: String? = null,
    val fileName: String,
    val status: DownloadStatus,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val errorMessage: String? = null,
    /** Clip download (baixar trecho): marked range in the title, null for a full download. */
    val clipStartMs: Long? = null,
    val clipEndMs: Long? = null,
    /** Where the cut really landed (segment/keyframe), filled when the clip completes. */
    val clipActualStartMs: Long? = null,
    val clipActualEndMs: Long? = null,
    /** Live TV recording (gravar canal): set on recordings, null elsewhere. */
    val recordingChannelName: String? = null,
    val recordingProgramTitle: String? = null,
    val recordingStartedAtEpochMs: Long? = null,
    /** EPG program end the person asked to record until; null = manual stop. */
    val recordingPlannedEndEpochMs: Long? = null,
    val recordingEndedAtEpochMs: Long? = null,
    /** Backup copies of the same channel, for failover mid-recording. */
    val recordingAlternates: List<RecordingAlternateSource> = emptyList(),
    /** RecordingNotice code when the recording changed course or ended early. */
    val recordingNotice: String? = null,
    /**
     * Real media duration of a clip/recording file, probed when it
     * completed. The concatenated TS/fMP4 these transfers write carries
     * no duration the player can read (the bar sat at 00:00), so the
     * item itself remembers how long it is. Null elsewhere and on items
     * recorded before this field existed; [knownDurationMs] derives a
     * fallback for those.
     */
    val mediaDurationMs: Long? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val contentId: String
        get() = parentMetaId.trim().ifBlank { id }

    val isEpisode: Boolean
        get() = seasonNumber != null && episodeNumber != null

    /** A saved trecho, not the whole title: never counts as the episode/movie download. */
    val isClip: Boolean
        get() = clipStartMs != null && clipEndMs != null

    /** A recorded live channel: never counts as a title/episode download. */
    val isRecording: Boolean
        get() = recordingStartedAtEpochMs != null

    val isActive: Boolean
        get() = status == DownloadStatus.Downloading || status == DownloadStatus.Queued

    /** Paused or failed: resuming continues a paused download and retries a failed one. */
    val isResumable: Boolean
        // A recording never resumes: the live moment is gone. Stopping
        // finalizes the partial file instead of pausing it.
        get() = !isRecording && (status == DownloadStatus.Paused || status == DownloadStatus.Failed)

    val isPlayable: Boolean
        get() = status == DownloadStatus.Completed && !localFileUri.isNullOrBlank()

    /**
     * How long a clip/recording file plays, for the player bar and seek:
     * the probed duration when completion stored one, else what the item
     * already knows (a recording's wall clock, a clip's actual or marked
     * range) so recordings made before [mediaDurationMs] existed still
     * show a total instead of 00:00. Null for a full download, whose
     * container carries its own duration.
     */
    val knownDurationMs: Long?
        get() {
            if (!isClip && !isRecording) return null
            mediaDurationMs?.takeIf { it > 0L }?.let { return it }
            if (isRecording) {
                val startedAt = recordingStartedAtEpochMs ?: return null
                val endedAt = recordingEndedAtEpochMs ?: return null
                return (endedAt - startedAt).takeIf { it > 0L }
            }
            val actualStart = clipActualStartMs
            val actualEnd = clipActualEndMs
            if (actualStart != null && actualEnd != null && actualEnd > actualStart) {
                return actualEnd - actualStart
            }
            val markedStart = clipStartMs ?: return null
            val markedEnd = clipEndMs ?: return null
            return (markedEnd - markedStart).takeIf { it > 0L }
        }

    val displaySubtitle: String
        get() = episodeTitle.orEmpty()

    val progressFraction: Float
        get() {
            val total = totalBytes?.takeIf { it > 0L } ?: return 0f
            return (downloadedBytes.toDouble() / total.toDouble())
                .toFloat()
                .coerceIn(0f, 1f)
        }

    val logicalContentKey: String
        get() = if (isRecording) {
            // Each recording is its own item: recording the same channel
            // again never replaces an earlier recording.
            "recording|$id"
        } else if (isClip) {
            // Distinct from the full download of the same title, so a clip
            // never replaces it (or is replaced by it); the same marked
            // range re-downloaded replaces only itself.
            "${parentMetaId.trim()}|clip|${seasonNumber ?: -1}|${episodeNumber ?: -1}|$clipStartMs|$clipEndMs"
        } else if (isEpisode) {
            "${parentMetaId.trim()}|${seasonNumber ?: -1}|${episodeNumber ?: -1}"
        } else {
            "${parentMetaId.trim()}|movie"
        }
}

data class DownloadsUiState(
    val items: List<DownloadItem> = emptyList(),
) {
    val activeItems: List<DownloadItem>
        get() = items.filter { it.status != DownloadStatus.Completed }

    val completedItems: List<DownloadItem>
        get() = items.filter { it.status == DownloadStatus.Completed }
}

@Serializable
data class DownloadTorrentSource(
    val infoHash: String,
    val fileIdx: Int? = null,
    val filename: String? = null,
    val trackers: List<String> = emptyList(),
)

enum class DownloadEnqueueResult {
    Started,
    Replaced,
    Queued,
    MissingUrl,
    UnsupportedFormat,
    P2pDisabled;

    val isSuccess: Boolean
        get() = this == Started || this == Replaced || this == Queued

    fun toastMessage(): String = runBlocking {
        when (this@DownloadEnqueueResult) {
            Started -> getString(Res.string.downloads_enqueue_started)
            Replaced -> getString(Res.string.downloads_enqueue_replaced)
            Queued -> getString(Res.string.downloads_enqueue_queued)
            MissingUrl -> getString(Res.string.downloads_enqueue_missing_url)
            UnsupportedFormat -> getString(Res.string.downloads_enqueue_unsupported_format)
            P2pDisabled -> getString(Res.string.downloads_enqueue_p2p_disabled)
        }
    }
}

/** How many downloads are in each unfinished state. */
internal data class DownloadStatusCounts(
    val downloading: Int = 0,
    val queued: Int = 0,
    val paused: Int = 0,
    val failed: Int = 0,
) {
    val hasActive: Boolean get() = downloading > 0 || queued > 0
}

internal fun List<DownloadItem>.statusCounts(): DownloadStatusCounts {
    val byStatus = groupingBy { it.status }.eachCount()
    return DownloadStatusCounts(
        downloading = byStatus[DownloadStatus.Downloading] ?: 0,
        queued = byStatus[DownloadStatus.Queued] ?: 0,
        paused = byStatus[DownloadStatus.Paused] ?: 0,
        failed = byStatus[DownloadStatus.Failed] ?: 0,
    )
}

internal fun List<DownloadItem>.sortedForSeriesDownloads(): List<DownloadItem> =
    sortedWith(downloadSeriesEpisodeComparator)

internal val downloadSeriesEpisodeComparator: Comparator<DownloadItem> =
    compareBy<DownloadItem> { it.seasonNumber ?: Int.MAX_VALUE }
        .thenBy { it.episodeNumber ?: Int.MAX_VALUE }
        .thenBy { it.episodeTitle?.trim().orEmpty().lowercase() }
        .thenBy { it.title.trim().lowercase() }
        .thenBy { it.id }

internal fun DownloadItem.displayTitle(): String =
    if (isEpisode) {
        episodeTitle?.trim()?.takeIf { it.isNotBlank() } ?: title
    } else {
        title
    }

internal fun isDownloadableDirectUrl(url: String?): Boolean =
    url?.trim()?.takeIf { it.isNotBlank() }?.isSupportedDownloadUrl() == true

private val downloadHttpStatusPattern = Regex("""HTTP\s*(401|403)\b""", RegexOption.IGNORE_CASE)

/**
 * The 401/403 in a raw platform failure message ("Download failed: HTTP 403" on Android,
 * the localized "… (HTTP 403)" on iOS), or null for any other failure. Lets the caller
 * swap the raw message for the clear access-denied string (expired link / missing
 * headers) instead of showing a bare status code.
 */
internal fun downloadAccessDeniedHttpCode(message: String?): Int? =
    message?.let { downloadHttpStatusPattern.find(it)?.groupValues?.get(1)?.toIntOrNull() }
