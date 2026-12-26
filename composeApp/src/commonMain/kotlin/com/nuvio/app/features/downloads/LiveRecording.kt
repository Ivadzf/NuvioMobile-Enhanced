package com.nuvio.app.features.downloads

import kotlinx.serialization.Serializable

// Frente 2 (2026-12-26): gravar canal de TV ao vivo.
//
// Uma gravacao e um DownloadItem comum (mesma fila, lista, notificacao,
// apagar e gate de armazenamento dos downloads), com os campos
// recording* preenchidos. A transferencia (Android) grava sem
// re-encodar: HLS ao vivo baixa os segmentos novos conforme a playlist
// anda e concatena; stream direto (TS/progressivo) copia os bytes.
// Parar finaliza o arquivo parcial como Completed tocavel — nunca
// "pausa" uma gravacao, porque o ao vivo nao volta.
//
// Tetos com aviso (o arquivo parcial e finalizado, nunca descartado
// em silencio): duracao, tamanho e espaco livre caindo abaixo do gate
// de 500 MB dos downloads. Failover pra copia reserva do mesmo canal
// (duplicados agrupados) continua no mesmo arquivo e fica registrado
// em recordingNotice, visivel na lista e na notificacao.

/** Hard cap on one recording, even when the EPG program runs longer. */
internal const val RECORDING_MAX_DURATION_MS = 6L * 60L * 60L * 1_000L

/** Hard cap on one recording file; hitting it finalizes what was saved. */
internal const val RECORDING_MAX_BYTES = 8L * 1024L * 1024L * 1024L

/** At most this many channels record at once (explicit user action each). */
internal const val RECORDING_MAX_CONCURRENT = 2

/**
 * Largest playlist body a recording reads whole. Real master/media
 * playlists are far smaller; past this the "playlist" is a media
 * stream wearing a .m3u8 URL (common on playlist/Xtream channels
 * without a guide) and must never be buffered without a bound —
 * that read never ends, writes 0 B and never sees the stop request.
 */
internal const val RECORDING_PLAYLIST_MAX_BYTES = 4 * 1024 * 1024

/**
 * True when the first bytes of a response are an HLS playlist. The
 * body decides, not the URL or Content-Type: channels whose .m3u8
 * URL serves a direct TS stream record as a direct stream instead
 * of being read whole as a playlist that never ends.
 */
internal fun looksLikeHlsPlaylist(head: String): Boolean =
    head.trimStart { it.isWhitespace() || it == '\uFEFF' }.startsWith("#EXTM3U")

/** Why a recording ended early or changed course; stored as a code so the
 *  label follows the app language instead of the language at record time. */
internal object RecordingNotice {
    const val SWITCHED_COPY = "switched_copy"
    const val CAP_DURATION = "cap_duration"
    const val CAP_SIZE = "cap_size"
    const val STORAGE_LOW = "storage_low"
    const val SOURCE_ENDED = "source_ended"
    const val COPIES_EXHAUSTED = "copies_exhausted"
    const val RESUMED_AFTER_RESTART = "resumed_after_restart"
}

/** A backup copy of the same channel (grouped duplicates), resolved for
 *  playback before the recording starts. Headers travel with it; the URL
 *  (token) never goes to a file name or log. */
@Serializable
data class RecordingAlternateSource(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val channelName: String = "",
)

enum class RecordingStartResult {
    Started,
    AlreadyRecording,
    LimitReached,
    StorageLow,
    Unsupported,
}

enum class LiveRecordingSourceKind {
    Hls,
    DirectStream,
    Unsupported,
}

/**
 * What recording can do with [sourceUrl], by scheme/extension. This
 * only gates recording before it starts; the transfer always sniffs
 * the first bytes (token URLs hide .m3u8, and .m3u8 URLs serve
 * direct TS) and lets the body decide HLS vs direct stream.
 * Protocols
 * the player reaches through other engines (rtsp/rtmp/udp/mms) and
 * DASH cannot be recorded without re-encoding or a proxy.
 */
internal fun liveRecordingSourceKind(sourceUrl: String?): LiveRecordingSourceKind {
    val url = sourceUrl?.trim().orEmpty()
    if (url.isBlank()) return LiveRecordingSourceKind.Unsupported
    val lower = url.lowercase()
    if (lower.endsWith(".mpd") || lower.contains(".mpd?") || lower.contains(".mpd#")) {
        return LiveRecordingSourceKind.Unsupported
    }
    if (lower.endsWith(".m3u8") || lower.contains(".m3u8?") || lower.contains(".m3u8#")) {
        return LiveRecordingSourceKind.Hls
    }
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
        return LiveRecordingSourceKind.DirectStream
    }
    return LiveRecordingSourceKind.Unsupported
}

/**
 * When this recording must stop on its own: the EPG program end when
 * the person asked for it, never past the duration cap. Null program
 * end (manual recording) still caps at [RECORDING_MAX_DURATION_MS].
 */
internal fun recordingStopAtEpochMs(startedAtEpochMs: Long, plannedEndEpochMs: Long?): Long {
    val capAt = startedAtEpochMs + RECORDING_MAX_DURATION_MS
    val planned = plannedEndEpochMs?.takeIf { it > startedAtEpochMs }
    return if (planned != null) minOf(planned, capAt) else capAt
}

/** True when the planned end had to be shortened by the duration cap. */
internal fun recordingPlannedEndWasCapped(startedAtEpochMs: Long, plannedEndEpochMs: Long?): Boolean =
    plannedEndEpochMs != null && plannedEndEpochMs > startedAtEpochMs + RECORDING_MAX_DURATION_MS

/**
 * Identity of one live segment for de-duplication across playlist
 * polls: the URI plus its byte range. The same URI can carry several
 * byte-range segments, and a sliding window repeats URIs every poll.
 */
internal fun liveSegmentKey(uri: String, byteRange: HlsByteRange?): String =
    if (byteRange == null) uri else "$uri@${byteRange.offset}+${byteRange.length}"

/** Segments from a fresh poll that have not been recorded yet, in order. */
internal fun newLiveSegments(
    segments: List<HlsSegment>,
    alreadyRecordedKeys: Set<String>,
): List<HlsSegment> = segments.filter { segment ->
    liveSegmentKey(segment.uri, segment.byteRange) !in alreadyRecordedKeys
}
