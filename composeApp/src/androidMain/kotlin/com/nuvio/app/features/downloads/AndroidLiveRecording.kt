package com.nuvio.app.features.downloads

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_live_record_failed_empty
import nuvio.composeapp.generated.resources.player_live_record_failed_encrypted
import nuvio.composeapp.generated.resources.player_live_record_failed_separate_audio
import nuvio.composeapp.generated.resources.player_live_record_failed_unsupported
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

// Frente 2: transferencia da gravacao de canal no Android. Nunca
// re-encoda e nunca expoe URL/token em log: so contagens, bytes e o
// motivo de parar vao pro log.
//
// HLS ao vivo: poll da playlist media, baixa os segmentos novos (com
// os headers da fonte em playlist e segmentos, init EXT-X-MAP quando
// muda) e concatena no .part. Stream direto (TS/progressivo): copia
// os bytes da resposta. Quem decide e o corpo da resposta, nao a
// URL/Content-Type: canal de lista sem guia com URL .m3u8 servindo
// TS direto grava como stream direto — ler esse corpo inteiro como
// "playlist" nunca termina, fica 0 B e o parar nunca e lido (teste
// 10009). Playlist de verdade e lida com teto
// (RECORDING_PLAYLIST_MAX_BYTES) e um vigia cancela a chamada em
// andamento quando parar/fim do programa/teto chega, porque a
// leitura bloqueante nao consulta shouldStop sozinha. Parar, fim
// do programa (EPG), teto de duracao/tamanho e espaco livre baixo
// finalizam o parcial como arquivo tocavel. Copia que falha troca
// pra proxima copia reserva do
// mesmo canal no mesmo arquivo, com aviso (RecordingNotice); sem
// copia, o parcial e finalizado com aviso em vez de descartado.
// Fonte cifrada (EXT-X-KEY), audio em faixa separada e protocolo sem
// suporte falham com aviso claro e sem arquivo quebrado silencioso:
// nada gravado = item Failed, algo gravado = Completed com aviso.

internal data class RecordingTransferResult(
    val endedAtEpochMs: Long,
    val notice: String?,
)

private const val RECORDING_TAG = "NuvioLiveRecording"

/** No new segment for this long means the copy is dead, not buffering. */
private const val RECORDING_STALL_MS = 90_000L

private fun recordingFailure(resource: StringResource): IOException =
    IOException(runBlocking { getString(resource) })

private enum class RecordingEnd {
    Stopped,
    PlannedEnd,
    CapDuration,
    CapSize,
    StorageLow,
    SourceEnded,
}

private data class RecordingSource(
    val url: String,
    val headers: Map<String, String>,
)

internal suspend fun transferLiveRecording(
    item: DownloadItem,
    partialFile: File,
    client: OkHttpClient = downloadHttpClient,
    shouldStop: () -> Boolean,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    onNotice: (notice: String) -> Unit,
): RecordingTransferResult = coroutineScope {
    val startedAt = item.recordingStartedAtEpochMs ?: System.currentTimeMillis()
    val stopAt = recordingStopAtEpochMs(startedAt, item.recordingPlannedEndEpochMs)
    val plannedEnd = item.recordingPlannedEndEpochMs
    require(File(item.fileName).name == item.fileName && item.fileName.isNotBlank())
    partialFile.parentFile?.mkdirs()

    val sources = buildList {
        add(RecordingSource(item.sourceUrl.trim(), item.sourceHeaders))
        item.recordingAlternates.forEach { alternate ->
            add(RecordingSource(alternate.url.trim(), alternate.headers))
        }
    }.filter { it.url.isNotBlank() }.distinctBy { it.url }
    if (sources.isEmpty()) {
        throw recordingFailure(Res.string.player_live_record_failed_unsupported)
    }

    // A shorter read timeout than downloads: a stalled live copy must
    // fail over (or finalize) instead of hanging the recording.
    val recordingClient = client.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    val activeCall = AtomicReference<Call?>()
    val transfer = async(Dispatchers.IO) {
        var writtenBytes = if (partialFile.isFile) partialFile.length() else 0L
        var notice: String? = null
        if (writtenBytes > 0L) {
            // The job/process restarted mid-recording: append and say
            // there may be a gap instead of pretending it is seamless.
            notice = RecordingNotice.RESUMED_AFTER_RESTART
            onNotice(RecordingNotice.RESUMED_AFTER_RESTART)
        }
        Log.i(
            RECORDING_TAG,
            "recording start copies=${sources.size} resumedBytes=$writtenBytes " +
                "plannedEnd=${plannedEnd != null}",
        )
        FileOutputStream(partialFile, true).use { output ->
            var end: RecordingEnd? = null
            var lastFailure: Exception? = null
            for ((index, source) in sources.withIndex()) {
                currentCoroutineContext().ensureActive()
                val state = RecordingState(
                    output = output,
                    writtenBytes = writtenBytes,
                    startedAtEpochMs = startedAt,
                    stopAtEpochMs = stopAt,
                    plannedEndEpochMs = plannedEnd,
                    shouldStop = shouldStop,
                    onProgress = onProgress,
                )
                try {
                    end = recordFromSource(
                        source = source,
                        client = recordingClient,
                        activeCall = activeCall,
                        state = state,
                    )
                    writtenBytes = state.writtenBytes
                    lastFailure = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    writtenBytes = state.writtenBytes
                    // The watchdog cancels the in-flight call when a
                    // stop/program-end/cap lands during a blocking
                    // read; that IOException is the requested end,
                    // not a copy failure, so it never fails over.
                    val stopEnd = state.endReason()
                    if (stopEnd != null) {
                        end = stopEnd
                        lastFailure = null
                    } else {
                        lastFailure = error
                        end = null
                        Log.w(
                            RECORDING_TAG,
                            "recording copy ${index + 1}/${sources.size} failed " +
                                "bytes=$writtenBytes error=${error.javaClass.simpleName}",
                        )
                    }
                }
                val hasNextCopy = index < sources.lastIndex
                when {
                    end == RecordingEnd.SourceEnded && hasNextCopy -> {
                        notice = RecordingNotice.SWITCHED_COPY
                        onNotice(RecordingNotice.SWITCHED_COPY)
                        continue
                    }
                    end == null && hasNextCopy -> {
                        // Failover is never silent: the list and the
                        // notification carry the notice from here on.
                        notice = RecordingNotice.SWITCHED_COPY
                        onNotice(RecordingNotice.SWITCHED_COPY)
                        continue
                    }
                    else -> {
                        notice = when (end) {
                            RecordingEnd.CapDuration -> RecordingNotice.CAP_DURATION
                            RecordingEnd.CapSize -> RecordingNotice.CAP_SIZE
                            RecordingEnd.StorageLow -> RecordingNotice.STORAGE_LOW
                            RecordingEnd.SourceEnded -> RecordingNotice.SOURCE_ENDED
                            RecordingEnd.Stopped, RecordingEnd.PlannedEnd -> notice
                            null -> if (writtenBytes > 0L) {
                                RecordingNotice.COPIES_EXHAUSTED
                            } else {
                                notice
                            }
                        }
                        break
                    }
                }
            }
            output.fd.sync()
            if (writtenBytes <= 0L) {
                throw lastFailure
                    ?: recordingFailure(Res.string.player_live_record_failed_empty)
            }
            onProgress(writtenBytes, null)
            Log.i(
                RECORDING_TAG,
                "recording done bytes=$writtenBytes notice=${notice ?: "none"}",
            )
            RecordingTransferResult(
                endedAtEpochMs = System.currentTimeMillis(),
                notice = notice,
            )
        }
    }
    // Blocking reads (execute/read) never poll shouldStop, so a stop
    // or program-end landing mid-read would wait for the read
    // timeout — or forever on a stream that keeps trickling. The
    // watchdog cancels the in-flight call; the transfer turns that
    // IOException back into the requested end via endReason().
    val watchdog = launch {
        while (isActive) {
            if (shouldStop() || System.currentTimeMillis() >= stopAt) {
                activeCall.get()?.cancel()
            }
            delay(250L)
        }
    }
    try {
        transfer.await()
    } finally {
        watchdog.cancel()
        activeCall.get()?.cancel()
    }
}

private class RecordingState(
    val output: FileOutputStream,
    var writtenBytes: Long,
    val startedAtEpochMs: Long,
    val stopAtEpochMs: Long,
    val plannedEndEpochMs: Long?,
    val shouldStop: () -> Boolean,
    val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
) {
    /** Why recording must stop now, or null to keep going. */
    fun endReason(): RecordingEnd? {
        if (shouldStop()) return RecordingEnd.Stopped
        val now = System.currentTimeMillis()
        if (now >= stopAtEpochMs) {
            val planned = plannedEndEpochMs
            return if (planned != null && planned <= startedAtEpochMs + RECORDING_MAX_DURATION_MS) {
                RecordingEnd.PlannedEnd
            } else {
                RecordingEnd.CapDuration
            }
        }
        if (writtenBytes >= RECORDING_MAX_BYTES) return RecordingEnd.CapSize
        if (!hasEnoughFreeSpaceForDownload()) return RecordingEnd.StorageLow
        return null
    }

    fun write(buffer: ByteArray, offset: Int, count: Int) {
        output.write(buffer, offset, count)
        writtenBytes += count
    }

    fun reportProgress() {
        onProgress(writtenBytes, null)
    }
}

private fun recordingRequestBuilder(source: RecordingSource, url: String): Request.Builder =
    Request.Builder().url(url).apply {
        source.headers.forEach { (key, value) ->
            if (!key.equals("Range", true) && !key.equals("If-Range", true) &&
                !key.equals("Accept-Encoding", true)
            ) {
                header(key, value)
            }
        }
        header("Accept-Encoding", "identity")
    }

private suspend fun recordFromSource(
    source: RecordingSource,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    state: RecordingState,
): RecordingEnd {
    state.endReason()?.let { return it }
    val call = client.newCall(recordingRequestBuilder(source, source.url).build())
    activeCall.set(call)
    val response = call.execute()
    if (!response.isSuccessful) {
        response.close()
        throw DownloadHttpException(response.code)
    }
    val body = response.body ?: run {
        response.close()
        throw recordingFailure(Res.string.player_live_record_failed_empty)
    }
    // The body decides, never the URL or Content-Type: playlist
    // channels without a guide often carry a .m3u8 URL (or an
    // mpegurl Content-Type) serving a direct TS stream. Reading
    // that body whole as a "playlist" never ends — 0 B written and
    // the stop request never read. Sniff the first bytes of this
    // very response: a real playlist is read whole under a cap and
    // recorded as HLS; anything else is a direct stream copied
    // byte for byte, whatever the URL claimed.
    val input = body.byteStream()
    try {
        val firstChunk = ByteArray(64 * 1024)
        val firstRead = input.read(firstChunk)
        if (firstRead <= 0) {
            throw recordingFailure(Res.string.player_live_record_failed_empty)
        }
        val head = String(firstChunk, 0, minOf(firstRead, 1024), Charsets.UTF_8)
        if (looksLikeHlsPlaylist(head)) {
            val text = readRecordingPlaylistText(input, firstChunk, firstRead, state)
            val finalUrl = response.request.url.toString()
            return recordHls(source, client, activeCall, state, text, finalUrl)
        }
        return recordDirectStream(input, firstChunk, firstRead, state)
    } finally {
        runCatching { input.close() }
        response.close()
    }
}

/**
 * Reads a playlist body whole, bounded: [firstChunk] already holds
 * [firstRead] bytes of it. Past [RECORDING_PLAYLIST_MAX_BYTES] this
 * is not a playlist, and a stop/program-end/cap landing mid-read
 * ends it instead of buffering a stream that never finishes.
 */
private fun readRecordingPlaylistText(
    input: InputStream,
    firstChunk: ByteArray,
    firstRead: Int,
    state: RecordingState,
): String {
    val collected = ByteArrayOutputStream()
    collected.write(firstChunk, 0, firstRead)
    val buffer = ByteArray(64 * 1024)
    while (true) {
        if (state.endReason() != null) {
            throw IOException("Recording end requested while reading playlist")
        }
        val read = input.read(buffer)
        if (read == -1) break
        if (read > 0) {
            collected.write(buffer, 0, read)
            if (collected.size() > RECORDING_PLAYLIST_MAX_BYTES) {
                throw recordingFailure(
                    Res.string.player_live_record_failed_unsupported,
                )
            }
        }
    }
    return String(collected.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
}

private suspend fun recordDirectStream(
    input: InputStream,
    firstChunk: ByteArray,
    firstRead: Int,
    state: RecordingState,
): RecordingEnd {
    state.write(firstChunk, 0, firstRead)
    state.reportProgress()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        state.endReason()?.let { return it }
        val read = input.read(buffer)
        if (read == -1) return RecordingEnd.SourceEnded
        if (read > 0) {
            state.write(buffer, 0, read)
            state.reportProgress()
        }
    }
}

private suspend fun recordHls(
    source: RecordingSource,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    state: RecordingState,
    firstPlaylistText: String,
    firstPlaylistUrl: String,
): RecordingEnd {
    var playlistText = firstPlaylistText
    var playlistUrl = firstPlaylistUrl
    // Master -> variant, once. A second master is not recordable here.
    when (val parsed = parseHlsPlaylist(playlistText)) {
        is HlsPlaylist.Master -> {
            val variant = pickHlsVariantForClip(parsed.variants)
                ?: throw recordingFailure(Res.string.player_live_record_failed_separate_audio)
            playlistUrl = resolveRecordingUri(playlistUrl, variant.uri)
            val (text, finalUrl) = fetchRecordingText(source, client, activeCall, playlistUrl, state)
            playlistText = text
            playlistUrl = finalUrl
        }
        is HlsPlaylist.Media -> Unit
        null -> throw recordingFailure(Res.string.player_live_record_failed_unsupported)
    }

    val recordedKeys = mutableSetOf<String>()
    var writtenInitUri: String? = null
    var lastNewSegmentAtMs = System.currentTimeMillis()
    var segmentsRecorded = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        state.endReason()?.let { return it }
        val media = when (val parsed = parseHlsPlaylist(playlistText)) {
            is HlsPlaylist.Media -> parsed
            is HlsPlaylist.Master ->
                throw recordingFailure(Res.string.player_live_record_failed_unsupported)
            null -> throw recordingFailure(Res.string.player_live_record_failed_unsupported)
        }
        if (media.isEncrypted) {
            throw recordingFailure(Res.string.player_live_record_failed_encrypted)
        }
        val fresh = newLiveSegments(media.segments, recordedKeys)
        for (segment in fresh) {
            currentCoroutineContext().ensureActive()
            state.endReason()?.let { return it }
            val initUri = segment.initUri
            if (initUri != null && initUri != writtenInitUri) {
                downloadRecordingPiece(
                    source = source,
                    client = client,
                    activeCall = activeCall,
                    url = resolveRecordingUri(playlistUrl, initUri),
                    byteRange = segment.initByteRange,
                    state = state,
                )
                writtenInitUri = initUri
            }
            downloadRecordingPiece(
                source = source,
                client = client,
                activeCall = activeCall,
                url = resolveRecordingUri(playlistUrl, segment.uri),
                byteRange = segment.byteRange,
                state = state,
            )
            recordedKeys += liveSegmentKey(segment.uri, segment.byteRange)
            segmentsRecorded += 1
            lastNewSegmentAtMs = System.currentTimeMillis()
            state.reportProgress()
        }
        if (!media.isLive) {
            // EXT-X-ENDLIST: the channel (or this copy) ended. What was
            // listed is recorded; the caller decides about a next copy.
            Log.i(RECORDING_TAG, "hls recording endlist segments=$segmentsRecorded")
            return RecordingEnd.SourceEnded
        }
        if (System.currentTimeMillis() - lastNewSegmentAtMs > RECORDING_STALL_MS) {
            throw IOException("Live playlist stopped producing segments")
        }
        val pollMs = (media.targetDurationMs / 2L).coerceIn(1_000L, 5_000L)
        // Sleep in slices so stop/program-end reacts within a second.
        var sleptMs = 0L
        while (sleptMs < pollMs) {
            state.endReason()?.let { return it }
            delay(250L)
            sleptMs += 250L
        }
        val (text, finalUrl) = fetchRecordingTextWithRetry(source, client, activeCall, playlistUrl, state)
        playlistText = text
        playlistUrl = finalUrl
    }
}

private suspend fun fetchRecordingTextWithRetry(
    source: RecordingSource,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    url: String,
    state: RecordingState,
): Pair<String, String> {
    var lastError: Exception? = null
    repeat(3) { attempt ->
        currentCoroutineContext().ensureActive()
        try {
            return fetchRecordingText(source, client, activeCall, url, state)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            // A requested end is not a fetch failure: never retry it.
            if (state.endReason() != null) throw error
            lastError = error
            if (attempt < 2) delay(1_000L * (attempt + 1))
        }
    }
    throw lastError ?: IOException("Live playlist fetch failed")
}

private suspend fun fetchRecordingText(
    source: RecordingSource,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    url: String,
    state: RecordingState,
): Pair<String, String> {
    currentCoroutineContext().ensureActive()
    if (state.endReason() != null) {
        throw IOException("Recording end requested before playlist fetch")
    }
    val call = client.newCall(recordingRequestBuilder(source, url).build())
    activeCall.set(call)
    return call.execute().use { response ->
        if (!response.isSuccessful) throw DownloadHttpException(response.code)
        val body = response.body
            ?: throw recordingFailure(Res.string.player_live_record_failed_empty)
        // Bounded read, same as the first playlist: a variant or
        // poll URL serving a media stream must not buffer forever.
        val text = body.byteStream().use { input ->
            readRecordingPlaylistText(input, ByteArray(0), 0, state)
        }
        text to response.request.url.toString()
    }
}

private suspend fun downloadRecordingPiece(
    source: RecordingSource,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    url: String,
    byteRange: HlsByteRange?,
    state: RecordingState,
) {
    var lastError: Exception? = null
    repeat(3) { attempt ->
        currentCoroutineContext().ensureActive()
        // A failed attempt may have written part of the segment; the
        // retry would duplicate bytes. Only retry when nothing of this
        // piece landed, otherwise fail over to the next copy.
        val bytesBefore = state.writtenBytes
        try {
            downloadRecordingPieceOnce(source, client, activeCall, url, byteRange, state)
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            // A requested end is not a segment failure: never retry it.
            if (state.endReason() != null) throw error
            lastError = error
            if (state.writtenBytes != bytesBefore || attempt == 2) throw error
            delay(500L * (attempt + 1))
        }
    }
    throw lastError ?: IOException("Live segment download failed")
}

private suspend fun downloadRecordingPieceOnce(
    source: RecordingSource,
    client: OkHttpClient,
    activeCall: AtomicReference<Call?>,
    url: String,
    byteRange: HlsByteRange?,
    state: RecordingState,
) {
    currentCoroutineContext().ensureActive()
    val builder = recordingRequestBuilder(source, url)
    if (byteRange != null) {
        builder.header(
            "Range",
            "bytes=${byteRange.offset}-${byteRange.offset + byteRange.length - 1}",
        )
    }
    val call = client.newCall(builder.build())
    activeCall.set(call)
    call.execute().use { response ->
        if (!response.isSuccessful) throw DownloadHttpException(response.code)
        val body = response.body ?: throw IOException("Live segment response is empty")
        var toSkip = if (byteRange != null && response.code == 200) byteRange.offset else 0L
        var remaining = byteRange?.length ?: Long.MAX_VALUE
        var written = 0L
        body.byteStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0L) {
                currentCoroutineContext().ensureActive()
                val size = input.read(buffer)
                if (size == -1) break
                var offsetInBuffer = 0
                var count = size
                if (toSkip > 0L) {
                    val skipped = minOf(toSkip, size.toLong()).toInt()
                    toSkip -= skipped
                    offsetInBuffer += skipped
                    count -= skipped
                }
                if (count > remaining) count = remaining.toInt()
                if (count > 0) {
                    state.write(buffer, offsetInBuffer, count)
                    written += count
                    remaining -= count
                    // Bytes rise in the list during the segment, not
                    // only after it (the scheduler throttles to 1 s).
                    state.reportProgress()
                }
            }
        }
        if (byteRange != null && written != byteRange.length) {
            throw IOException("Live segment ended before all bytes were received")
        }
        if (written <= 0L) throw IOException("Live segment was empty")
    }
}

private fun resolveRecordingUri(baseUrl: String, uri: String): String =
    runCatching { URI(baseUrl).resolve(uri).toString() }.getOrDefault(uri)
