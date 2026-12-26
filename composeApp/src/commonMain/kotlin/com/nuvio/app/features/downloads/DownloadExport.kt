package com.nuvio.app.features.downloads

import androidx.compose.runtime.Composable
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

// Frente 3 (2026-12-26): exportar/compartilhar trechos e gravacoes.
//
// O arquivo interno ja nasce com nome titulo+tempos (buildClipFileName /
// buildRecordingFileName), mas com sufixo "_<downloadId>" e sem acentos.
// A exportacao usa um nome limpo derivado do item — titulo + SxxExx +
// tempos no trecho, canal + programa + horario na gravacao — nunca
// qualquer pedaco da URL de origem (token nao viaja no nome nem no
// assunto do compartilhamento). A extensao vem do arquivo real salvo
// (fileName/localFileUri), entao o mime acompanha o que esta no disco
// (.ts do HLS concatenado, .mp4 do corte direto), nao a fonte.

/** Export/share handles for one download item; platform actuals do the work. */
internal class DownloadExportLauncher internal constructor(
    private val launchExport: (item: DownloadItem) -> Unit,
    private val launchShare: (item: DownloadItem) -> Unit,
) {
    /** Save a copy where the person picks (SAF CreateDocument on Android). */
    fun export(item: DownloadItem) = launchExport(item)

    /** Hand the file to another app through the system share sheet. */
    fun share(item: DownloadItem) = launchShare(item)
}

/**
 * [onExported] fires after the copy lands; [onFailed] when the file is
 * missing/unreadable or the copy/share could not start. Cancelling the
 * picker or the share sheet is silent. Callers gate on [isExportable]
 * first and warn themselves when the item is still downloading/recording.
 */
@Composable
internal expect fun rememberDownloadExportLauncher(
    onExported: () -> Unit,
    onFailed: () -> Unit,
): DownloadExportLauncher

/** Only a finished item with its file in place can leave the app. */
internal val DownloadItem.isExportable: Boolean
    get() = status == DownloadStatus.Completed && !localFileUri.isNullOrBlank()

/**
 * Clean export name: "Title S01E02 clip 12-34_13-04.ts" for a clip
 * (actual cut times when completion recorded them, else the marked
 * range), "Channel - Program 2026-12-26 21-30.ts" for a recording,
 * "Title S01E02 Episode name.mkv" / "Title.mp4" for a full download.
 */
internal fun DownloadItem.exportFileName(): String {
    val base = when {
        isRecording -> buildString {
            append(recordingChannelName?.trim()?.takeIf { it.isNotBlank() } ?: title.ifBlank { "Live TV" })
            val program = recordingProgramTitle?.trim()?.takeIf { it.isNotBlank() }
            if (program != null && program != recordingChannelName?.trim()) {
                append(" - ")
                append(program)
            }
            recordingStartedAtEpochMs?.let { startedAt ->
                append(' ')
                append(exportStamp(startedAt))
            }
        }
        isClip -> buildString {
            append(title.ifBlank { "clip" })
            appendEpisodeCode()
            append(" clip ")
            append(clipTimeForFileName(clipActualStartMs ?: clipStartMs ?: 0L))
            append('_')
            append(clipTimeForFileName(clipActualEndMs ?: clipEndMs ?: 0L))
        }
        else -> buildString {
            append(title.ifBlank { streamTitle.ifBlank { "download" } })
            appendEpisodeCode()
            episodeTitle?.trim()?.takeIf { it.isNotBlank() }?.let { episode ->
                append(' ')
                append(episode)
            }
        }
    }
    val cleanBase = base.sanitizeExportFileName().ifBlank { "download" }.take(120).trim()
    return "$cleanBase.${exportExtension()}"
}

private fun StringBuilder.appendEpisodeCode() {
    val season = seasonNumber
    val episode = episodeNumber
    if (season != null && episode != null) {
        append(" S")
        append(season.toString().padStart(2, '0'))
        append('E')
        append(episode.toString().padStart(2, '0'))
    }
}

/** "2026-12-26 21-30" in the device time zone, same stamp recordings are saved with. */
private fun exportStamp(epochMs: Long): String {
    val started = Instant.fromEpochMilliseconds(epochMs)
        .toLocalDateTime(TimeZone.currentSystemDefault())
    return buildString {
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
}

/**
 * Extension of the file actually on disk: the saved [DownloadItem.fileName]
 * first, then the local URI path. Never the source URL, whose extension
 * (or token query) says nothing about the saved container.
 */
internal fun DownloadItem.exportExtension(): String {
    val fromFileName = fileName.substringAfterLast('.', "").lowercase()
    if (fromFileName.isPlausibleExtension()) return fromFileName
    val fromUri = localFileUri.orEmpty()
        .substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('/', "")
        .substringAfterLast('.', "")
        .lowercase()
    if (fromUri.isPlausibleExtension()) return fromUri
    return "mp4"
}

private fun String.isPlausibleExtension(): Boolean =
    length in 2..5 && all { it.isLetterOrDigit() }

/** Mime matching the saved container, for the SAF type and the share intent. */
internal fun DownloadItem.exportMimeType(): String = when (exportExtension()) {
    "ts", "m2ts", "mts" -> "video/mp2t"
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "avi" -> "video/x-msvideo"
    "mpg", "mpeg" -> "video/mpeg"
    "3gp" -> "video/3gpp"
    else -> "video/*"
}

/**
 * Keeps the person's title readable (accents stay) and drops only what a
 * file name cannot carry. The internal save name strips accents; an
 * exported copy does not have to.
 */
private fun String.sanitizeExportFileName(): String =
    trim()
        .map { char ->
            if (char in "\\/:*?\"<>|" || char.code < 32 || char.code == 127) ' ' else char
        }
        .joinToString("")
        .replace(Regex("\\s+"), " ")
        .trim(' ', '.')
